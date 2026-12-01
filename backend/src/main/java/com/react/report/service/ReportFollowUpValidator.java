package com.react.report.service;

import com.fasterxml.jackson.databind.JsonNode;
import com.react.report.dto.ReportFollowUp;
import com.react.report.dto.ReportFollowUp.Group;
import com.react.report.dto.ReportFollowUp.Kind;
import com.react.report.dto.ReportFollowUp.Question;
import com.react.report.dto.ReportFollowUp.Request;
import com.react.report.dto.ReportFollowUp.Status;
import com.react.report.dto.ReportInput;
import com.react.report.dto.ReportReview.RepeatedQuestion;
import com.react.report.dto.ReportTimeline;

import java.time.Instant;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.HashMap;
import java.util.HashSet;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;

import static com.react.report.service.ReportDraftFields.*;
import static com.react.report.service.ReportGenerationException.invalidEvidence;
import static com.react.report.service.ReportGenerationException.invalidFormat;

/** 질문과 인용 구절은 반드시 현재 보고서의 기록으로 확인한다. 답변으로 지목된 발언은 마지막 요청보다 늦게 시작해야 한다. */
final class ReportFollowUpValidator {
    record Result(ReportFollowUp followUp, List<RepeatedQuestion> repeatedQuestions) {}

    private final Map<Long, String> participants = new HashMap<>();
    private final List<RepeatedQuestion> repeated = new ArrayList<>();
    private final Map<Long, ReportTimeline.Chat> chats = new HashMap<>();
    private final Map<Long, ReportTimeline.Segment> speech = new HashMap<>();
    private final Set<Set<Quote>> seenQuestions = new HashSet<>();
    private final Set<Quote> initialQuotes = new HashSet<>();

    private ReportFollowUpValidator(ReportEvidenceCatalog catalog, List<ReportInput.Chat> inputChats) {
        for (var chat : inputChats) participants.put(chat.messageId(), chat.participantId());
        for (var source : catalog.sources()) {
            if (source.data() instanceof ReportTimeline.Chat chat) chats.put(chat.messageId(), chat);
            if (source.data() instanceof ReportTimeline.Segment segment) speech.put(segment.segmentId(), segment);
        }
    }

    static Result validate(JsonNode draft, ReportEvidenceCatalog catalog, List<ReportInput.Chat> inputs, boolean review) {
        var validator = new ReportFollowUpValidator(catalog, inputs);
        if (validator.chats.isEmpty()) return new Result(ReportFollowUp.empty(Status.NO_QUESTIONS), List.of());
        try {
            var followUp = validator.validate(draft, review);
            validator.repeated.sort(Comparator.comparingInt(RepeatedQuestion::participantCount).reversed()
                    .thenComparing(Comparator.comparingInt((RepeatedQuestion q) -> q.requestIds().size()).reversed())
                    .thenComparing(q -> validator.chats.get(q.requestIds().getFirst()).createdAt())
                    .thenComparing(RepeatedQuestion::title));
            return new Result(followUp, List.copyOf(validator.repeated));
        } catch (ReportGenerationException e) {
            return new Result(ReportFollowUp.empty(Status.UNAVAILABLE), List.of());
        }
    }

    private ReportFollowUp validate(JsonNode draft, boolean includeRepeated) {
        requireFields(draft, "reviewedChatIds", "groups");
        var reviewed = new HashSet<Long>();
        for (var id : array(draft, "reviewedChatIds")) {
            if (!reviewed.add(positiveId(id))) throw invalidEvidence();
        }
        if (!reviewed.equals(chats.keySet())) throw invalidEvidence();
        var groups = new ArrayList<Group>();
        for (var group : array(draft, "groups")) collectGroup(group, groups, includeRepeated);
        if (groups.isEmpty()) {
            return ReportFollowUp.empty(seenQuestions.isEmpty() ? Status.NO_QUESTIONS : Status.ALL_ANSWERED);
        }
        groups.sort(Comparator.comparing((Group g) -> !hasReexplanation(g)).thenComparing(this::firstRequest, requestOrder()));
        return new ReportFollowUp(Status.CANDIDATES, List.copyOf(groups));
    }

    private void collectGroup(JsonNode group, List<Group> output, boolean includeRepeated) {
        if (includeRepeated) requireFields(group, "title", "questions", "kind", "text", "segmentIds", "suggestion");
        else requireFields(group, "title", "questions", "kind", "text", "segmentIds");
        var questions = array(group, "questions");
        if (questions.isEmpty()) throw invalidFormat();
        var pending = new ArrayList<Question>();
        var reviews = new ArrayList<Review>();
        boolean rebuild = false;
        for (var question : questions) {
            var review = review(question);
            reviews.add(review);
            if (review.answer() != Answer.CONFIRMED) pending.add(review.question());
            if (review.answer() != Answer.OPEN) rebuild = true;
        }
        if (includeRepeated) collectRepeated(group, reviews);
        if (pending.isEmpty()) return;
        if (rebuild) {
            // 그룹의 일부가 제외되었거나 답변 근거가 기각되면 그 그룹용 초안은 재사용할 수 없다.
            for (var question : pending) {
                output.add(new Group(question.requests().getFirst().quote(), List.of(question), Kind.PREPARATION,
                        "질문 원문을 확인하고 답변에 필요한 설명이나 예시를 준비해 주세요.", List.of()));
            }
            return;
        }
        var kind = switch (string(group.get("kind"))) {
            case "DRAFT" -> Kind.DRAFT;
            case "PREPARATION" -> Kind.PREPARATION;
            default -> throw invalidFormat();
        };
        var ids = new ArrayList<Long>();
        var seen = new HashSet<Long>();
        for (var entry : array(group, "segmentIds")) {
            long id = positiveId(entry);
            if (!speech.containsKey(id) || !seen.add(id)) throw invalidEvidence();
            ids.add(id);
        }
        if (kind == Kind.DRAFT && ids.isEmpty()) throw invalidEvidence();
        if (kind == Kind.PREPARATION && !ids.isEmpty()) throw invalidEvidence();
        output.add(new Group(string(group.get("title")), List.copyOf(pending), kind, string(group.get("text")),
                List.copyOf(ids)));
    }

    private void collectRepeated(JsonNode group, List<Review> reviews) {
        var requests = reviews.stream().flatMap(review -> review.question().requests().stream())
                .sorted(requestOrder()).map(Request::messageId).distinct().toList();
        if (requests.size() < 2) return;
        var people = new HashSet<String>();
        for (long id : requests) {
            String alias = participants.get(id);
            if (alias == null || alias.isBlank()) throw invalidEvidence();
            people.add(alias);
        }
        Instant lastRequest = chats.get(requests.getLast()).createdAt();
        var answers = new LinkedHashSet<Long>();
        if (reviews.stream().allMatch(review -> review.answer() == Answer.CONFIRMED)) {
            for (var review : reviews) {
                if (review.answerIds().stream().allMatch(id -> speech.get(id).startAt().isAfter(lastRequest))) {
                    answers.addAll(review.answerIds());
                }
            }
        }
        repeated.add(new RepeatedQuestion(string(group.get("title")), requests, people.size(),
                List.copyOf(answers), string(group.get("suggestion"))));
    }

    private Review review(JsonNode node) {
        requireFields(node, "requests", "answerSegmentIds");
        var requests = new ArrayList<Request>();
        var seen = new HashSet<Quote>();
        for (var entry : array(node, "requests")) {
            requireFields(entry, "messageId", "quote", "reexplanation");
            long id = positiveId(entry.get("messageId"));
            String quote = string(entry.get("quote"));
            if (!entry.get("reexplanation").isBoolean()) throw invalidFormat();
            boolean repeat = entry.get("reexplanation").booleanValue();
            var chat = chats.get(id);
            var source = new Quote(id, quote);
            if (chat == null || !chat.text().contains(quote) || !seen.add(source)) throw invalidEvidence();
            // 서로 다른 질문이 같은 후속 요청(예: "둘 다 다시요")을 함께 가리킬 수 있다.
            if (!repeat && !initialQuotes.add(source)) throw invalidEvidence();
            requests.add(new Request(id, quote, repeat));
        }
        if (requests.isEmpty() || !seenQuestions.add(Set.copyOf(seen))) throw invalidEvidence();
        requests.sort(requestOrder());
        var question = new Question(List.copyOf(requests));
        var answerIds = array(node, "answerSegmentIds");
        if (answerIds.isEmpty()) return new Review(question, Answer.OPEN, List.of());
        Instant lastRequest = timeOf(requests.getLast());
        var confirmed = new LinkedHashSet<Long>();
        for (var ref : answerIds) {
            var segment = ref.isIntegralNumber() && ref.canConvertToLong() ? speech.get(ref.longValue()) : null;
            if (segment == null || !segment.startAt().isAfter(lastRequest)) {
                return new Review(question, Answer.UNVERIFIED, List.of());
            }
            confirmed.add(segment.segmentId());
        }
        return new Review(question, Answer.CONFIRMED, List.copyOf(confirmed));
    }

    private Instant timeOf(Request request) {
        return chats.get(request.messageId()).createdAt();
    }

    private Comparator<Request> requestOrder() {
        return Comparator.comparing(this::timeOf).thenComparingLong(Request::messageId).thenComparing(Request::quote);
    }

    private Request firstRequest(Group group) {
        return group.questions().stream().map(question -> question.requests().getFirst()).min(requestOrder()).orElseThrow();
    }

    private boolean hasReexplanation(Group group) {
        return group.questions().stream().flatMap(q -> q.requests().stream()).anyMatch(Request::reexplanation);
    }

    private enum Answer { OPEN, CONFIRMED, UNVERIFIED }
    private record Review(Question question, Answer answer, List<Long> answerIds) {}
    private record Quote(long messageId, String quote) {}
}

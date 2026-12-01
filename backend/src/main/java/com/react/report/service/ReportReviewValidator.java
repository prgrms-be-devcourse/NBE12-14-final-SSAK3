package com.react.report.service;

import com.fasterxml.jackson.databind.JsonNode;
import com.react.poll.entity.PollType;
import com.react.poll.entity.UnderstandingStatus;
import com.react.report.dto.ReportReview;
import com.react.report.dto.ReportReview.Evaluation;
import com.react.report.dto.ReportReview.Evidence;
import com.react.report.dto.ReportReview.Note;
import com.react.report.dto.ReportReview.RepeatedQuestion;
import com.react.report.dto.ReportReview.SummaryItem;
import com.react.report.dto.ReportTimeline;

import java.util.ArrayList;
import java.util.Comparator;
import java.util.HashSet;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Set;
import java.util.function.Function;

import static com.react.report.service.ReportDraftFields.*;
import static com.react.report.service.ReportGenerationException.invalidEvidence;
import static com.react.report.service.ReportGenerationException.invalidFormat;

/** 모델의 문구와 인용을 분리해 확인한다. 잘못된 항목 하나 때문에 다른 근거나 집계를 잃지 않는다. */
final class ReportReviewValidator {
    private final ReportEvidenceCatalog catalog;
    private final List<String> limitations;

    ReportReviewValidator(ReportEvidenceCatalog catalog, List<String> limitations) {
        this.catalog = catalog;
        this.limitations = limitations;
    }

    ReportReview validate(JsonNode draft, List<RepeatedQuestion> questions) {
        // 이미 제출된 비동기 작업은 수강생 반응 문단이 없는 이전 스키마로 응답할 수 있다.
        if (draft != null && draft.has("audienceResponse")) {
            requireFields(draft, "summary", "evaluation", "plans", "audienceResponse");
        } else {
            requireFields(draft, "summary", "evaluation", "plans");
        }
        var summaries = items(array(draft, "summary"), "강연 내용 요약", this::summary);
        summaries.sort(Comparator.comparing(item -> segment(item.segmentIds().getFirst()).startAt()));
        if (array(draft, "summary").isEmpty()
                && catalog.sources().stream().anyMatch(source -> source.data() instanceof ReportTimeline.Segment)) {
            limitations.add("강사 발언은 기록되었지만 그 발언에서 수업 내용을 요약할 수 없었습니다.");
        }
        JsonNode evaluation = draft.get("evaluation");
        requireFields(evaluation, "understood", "difficult");
        var understood = items(array(evaluation, "understood"), "이해했다는 반응",
                item -> evaluation(item, true));
        var difficult = items(array(evaluation, "difficult"), "어려움을 표현한 부분",
                item -> evaluation(item, false));
        var planSources = new HashSet<Evidence>();
        for (var question : questions) {
            for (long id : question.requestIds()) planSources.add(new Evidence("CHAT_MESSAGE", id));
        }
        for (var note : understood) planSources.addAll(note.evidence());
        for (var note : difficult) planSources.addAll(note.evidence());
        var plans = items(array(draft, "plans"), "향후 지도 계획", item -> {
            var note = note(item);
            if (note.evidence().stream().noneMatch(source -> !source.type().equals("STT_SEGMENT")
                    && planSources.contains(source))) throw invalidEvidence();
            return note;
        });
        return new ReportReview(List.copyOf(summaries), questions,
                new Evaluation(List.copyOf(understood), List.copyOf(difficult)), plans.stream().limit(3).toList(),
                audienceResponse(draft.path("audienceResponse")));
    }

    private Note audienceResponse(JsonNode item) {
        if (item.isMissingNode() || item.isNull()) return null;
        try {
            var response = note(item);
            for (var ref : response.evidence()) {
                if (!ref.type().equals("CHAT_MESSAGE") && !ref.type().equals("POLL_RESULT")) throw invalidEvidence();
            }
            return response;
        } catch (ReportGenerationException failure) {
            limitations.add("수강생 반응 문단의 근거를 확인할 수 없어 제외했습니다.");
            return null;
        }
    }

    private <T> List<T> items(JsonNode entries, String label, Function<JsonNode, T> parse) {
        var result = new ArrayList<T>();
        boolean rejected = false;
        for (var item : entries) {
            try {
                result.add(parse.apply(item));
            } catch (ReportGenerationException failure) {
                rejected = true;
            }
        }
        if (rejected) limitations.add(label + " 중 원문 근거를 확인할 수 없는 항목은 제외했습니다.");
        return result;
    }

    private SummaryItem summary(JsonNode item) {
        requireFields(item, "text", "segmentIds");
        var ids = new LinkedHashSet<Long>();
        for (var id : array(item, "segmentIds")) {
            long value = positiveId(id);
            segment(value);
            ids.add(value);
        }
        if (ids.isEmpty()) throw invalidEvidence();
        var ordered = ids.stream().sorted(Comparator.comparing(id -> segment(id).startAt())).toList();
        return new SummaryItem(string(item.get("text")), ordered);
    }

    private ReportTimeline.Segment segment(long id) {
        var source = catalog.find("STT_SEGMENT", id);
        if (source == null) throw invalidEvidence();
        return (ReportTimeline.Segment) source.data();
    }

    private Note evaluation(JsonNode item, boolean understood) {
        var note = note(item);
        boolean chat = false;
        boolean speech = false;
        boolean check = false;
        for (var evidence : note.evidence()) {
            Object data = catalog.find(evidence.type(), evidence.id()).data();
            if (data instanceof ReportTimeline.Chat) chat = true;
            if (data instanceof ReportTimeline.Segment) speech = true;
            if (data instanceof ReportTimeline.Poll poll && poll.type() == PollType.UNDERSTANDING) {
                boolean hasMatchingResponse = poll.options().stream().anyMatch(option -> option.count() > 0
                        && (option.understandingStatus() == UnderstandingStatus.UNDERSTOOD) == understood);
                if (!hasMatchingResponse) throw invalidEvidence();
                check = true;
            }
        }
        // 주제가 명시된 청중 발언, 또는 해당 주제를 설명한 강사 발언과 실제 이해도 응답이 필요하다.
        if (!chat && !(speech && check)) throw invalidEvidence();
        return note;
    }

    private Note note(JsonNode item) {
        requireFields(item, "text", "evidence");
        Set<Evidence> evidence = new LinkedHashSet<>();
        for (var node : array(item, "evidence")) {
            requireFields(node, "type", "id");
            var ref = new Evidence(string(node.get("type")), positiveId(node.get("id")));
            if (catalog.find(ref.type(), ref.id()) == null) throw invalidEvidence();
            evidence.add(ref);
        }
        if (evidence.isEmpty()) throw invalidFormat();
        return new Note(string(item.get("text")), List.copyOf(evidence));
    }
}

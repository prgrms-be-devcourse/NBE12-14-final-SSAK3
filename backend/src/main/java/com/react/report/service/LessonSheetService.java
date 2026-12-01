package com.react.report.service;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.react.report.dto.LessonInfo;
import com.react.report.dto.LessonSheet;
import com.react.report.dto.LessonSheet.Section;
import com.react.report.dto.ReportReview;
import com.react.report.print.ReportPrintFont;
import lombok.RequiredArgsConstructor;
import org.springframework.stereotype.Service;

import java.time.Duration;
import java.time.format.DateTimeFormatter;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.List;
import java.util.stream.Stream;

@Service
@RequiredArgsConstructor
public class LessonSheetService {
    private static final DateTimeFormatter DATE_TIME = DateTimeFormatter.ofPattern("uuuu.MM.dd HH:mm");
    private static final String NO_AUDIENCE_SUMMARY = "기록에서 수강생의 주요 반응을 특정하기 어려웠음.";
    private final ObjectMapper mapper;
    private final ReportPrintFont printFont;

    /** 완료 시 저장한 내용만 사용한다. 예전 형식에는 기존 회고 보고서 출력 경로를 사용한다. */
    public LessonSheet forReport(JsonNode content) {
        if (content == null || !content.path("review").isObject()) return null;
        var storedReview = content.get("review");
        ReportReview review = mapper.convertValue(storedReview, ReportReview.class);
        var summary = review.summary().stream().map(ReportReview.SummaryItem::text).toList();
        var evaluation = new ArrayList<String>();
        for (var item : review.evaluation().understood()) evaluation.add(item.text());
        for (var item : review.evaluation().difficult()) evaluation.add(item.text());
        var plans = review.plans().stream().map(ReportReview.Note::text).toList();
        var timeline = content.path("timeline");
        boolean partialSummary = !summary.isEmpty()
                && timeline.valueStream().anyMatch(window -> !window.path("sttGaps").isEmpty());
        return printFont.formatSections(List.of(
                new Section("기본 정보", basicInfo(content.path("lessonInfo"))),
                paragraph("수업 내용", summary, "기록된 강사 발언으로 수업 내용을 요약하기 어려웠음."),
                new Section("수강생 반응", List.of(audienceResponse(review, storedReview, timeline))),
                paragraph("수업 평가", evaluation, "수업을 평가할 수 있는 근거가 충분하지 않았음."),
                paragraph("향후 지도 계획", plans, "후속 지도 계획을 제안할 근거가 충분하지 않았음.")),
                partialSummary ? "수업 내용은 음성 기록이 남아 있는 구간을 바탕으로 작성했음." : null);
    }

    private List<String> basicInfo(JsonNode record) {
        if (!record.isObject()) return List.of("생성 당시의 기본 정보를 확인할 수 없습니다.");
        LessonInfo info = mapper.convertValue(record, LessonInfo.class);
        long seconds = Duration.between(info.startedAt(), info.endedAt()).toSeconds();
        return List.of("수업명 · " + info.title(), "강사명 · " + info.hostName(),
                "시작 · " + DATE_TIME.format(info.startedAt()) + " (한국 시간)",
                "종료 · " + DATE_TIME.format(info.endedAt()) + " (한국 시간)",
                "소요 시간 · %d분 %d초".formatted(seconds / 60, seconds % 60),
                "장소 · 미등록", "수강 대상 인원(예정) · 미등록", "실제 입장 인원 · " + info.participantCount() + "명");
    }

    private static Section paragraph(String title, List<String> sentences, String fallback) {
        return new Section(title, List.of(sentences.isEmpty() ? fallback : String.join(" ", sentences)));
    }

    private static String audienceResponse(ReportReview review, JsonNode storedReview, JsonNode timeline) {
        if (review.audienceResponse() != null) return review.audienceResponse().text();
        if (storedReview.has("audienceResponse")) return NO_AUDIENCE_SUMMARY;

        // 이전 보고서에도 저장된 관찰이나 집계 하나를 사용해 주요 반응을 설명할 수 있다.
        var question = review.repeatedQuestions().stream()
                .max(Comparator.comparingInt(ReportReview.RepeatedQuestion::participantCount));
        if (question.isPresent()) return "수업 중 ‘" + question.get().title() + "’라는 질문이 반복되었음.";
        var observed = Stream.concat(review.evaluation().understood().stream(), review.evaluation().difficult().stream())
                .map(ReportReview.Note::text).findFirst();
        if (observed.isPresent()) return observed.get();
        return timeline.valueStream()
                .flatMap(window -> Stream.concat(window.path("polls").valueStream(), window.path("understandingChecks").valueStream()))
                .filter(poll -> poll.path("respondedParticipants").asLong() > 0)
                .max(Comparator.comparingLong(poll -> poll.path("respondedParticipants").asLong()))
                .map(LessonSheetService::pollObservation)
                .orElse(NO_AUDIENCE_SUMMARY);
    }

    private static String pollObservation(JsonNode poll) {
        var options = poll.path("options");
        long most = options.valueStream().mapToLong(option -> option.path("count").asLong()).max().orElse(0);
        var top = options.valueStream().filter(option -> option.path("count").asLong() == most).toList();
        String question = poll.path("question").asText();
        if (most == 0) return "‘" + question + "’ 문항에 수강생이 응답했음.";
        if (top.size() > 1) return "‘" + question + "’ 문항에서는 가장 많이 선택한 응답이 둘 이상으로 나뉘었음.";
        return "‘" + question + "’ 문항에서는 ‘" + top.getFirst().path("content").asText() + "’ 응답이 가장 많았음.";
    }
}

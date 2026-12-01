package com.react.report.service;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.react.poll.service.PollResultMath;
import com.react.report.dto.LessonInfo;
import com.react.report.dto.LessonSheet;
import com.react.report.dto.LessonSheet.Section;
import com.react.report.dto.ReportReview;
import com.react.report.print.ReportPrintFont;
import lombok.RequiredArgsConstructor;
import org.springframework.stereotype.Service;

import java.math.BigDecimal;
import java.time.Duration;
import java.time.Instant;
import java.time.ZoneId;
import java.time.format.DateTimeFormatter;
import java.util.ArrayList;
import java.util.List;
import java.util.StringJoiner;

@Service
@RequiredArgsConstructor
public class LessonSheetService {
    private static final DateTimeFormatter DATE_TIME = DateTimeFormatter.ofPattern("uuuu.MM.dd HH:mm");
    private static final DateTimeFormatter CLOCK = DateTimeFormatter.ofPattern("HH:mm").withZone(ZoneId.of("Asia/Seoul"));
    private final ObjectMapper mapper;
    private final ReportPrintFont printFont;

    /** 완료 시 저장한 내용만 사용한다. 예전 형식에는 기존 회고 보고서 출력 경로를 사용한다. */
    public LessonSheet forReport(JsonNode content) {
        if (content == null || !content.path("review").isObject()) return null;
        ReportReview review = mapper.convertValue(content.get("review"), ReportReview.class);
        var summary = new ArrayList<String>();
        for (var item : review.summary()) summary.add("AI 요약 · " + item.text());
        if (summary.isEmpty()) summary.add("강연자 발언에서 요약할 내용을 확인할 수 없습니다.");
        for (JsonNode limit : content.path("dataLimitations")) summary.add("기록 안내 · " + limit.asText());

        var evaluation = new ArrayList<String>();
        for (var item : review.evaluation().understood()) evaluation.add("AI 평가 · 이해했다는 반응 — " + item.text());
        for (var item : review.evaluation().difficult()) evaluation.add("AI 평가 · 어려움을 표현한 부분 — " + item.text());
        for (var item : review.repeatedQuestions()) evaluation.add("AI 보완 제안 · " + item.suggestion());
        var plans = review.plans().stream().map(item -> "AI 제안 · " + item.text()).toList();
        return printFont.formatSections(List.of(
                new Section("기본 정보", basicInfo(content.path("lessonInfo"))),
                new Section("수업 내용", summary),
                new Section("수강생 반응", responses(content, review)),
                new Section("수업 평가", withFallback(evaluation, "수업 평가의 근거가 되는 수강생 반응을 확인할 수 없습니다.")),
                new Section("향후 지도 계획", withFallback(plans, "다음 수업의 보충 계획을 제안할 근거가 충분하지 않습니다."))));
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

    private static List<String> responses(JsonNode content, ReportReview review) {
        var lines = new ArrayList<String>();
        for (var group : review.repeatedQuestions()) {
            lines.add("반복 질문 · %s (질문한 수강생 %d명 · 채팅 %d건)".formatted(
                    group.title(), group.participantCount(), group.requestIds().size()));
        }
        if (lines.isEmpty()) {
            boolean unavailable = "UNAVAILABLE".equals(content.path("followUp").path("status").asText());
            lines.add(unavailable ? "반복 질문을 확인할 수 없습니다." : "두 번 이상 나온 질문이 없습니다.");
        }

        int general = 0;
        int checks = 0;
        int chats = 0;
        for (JsonNode window : content.path("timeline")) {
            chats += window.path("chatMessages").size();
            for (JsonNode poll : window.path("polls")) {
                lines.add(pollLine("일반 투표", poll));
                general++;
            }
            for (JsonNode check : window.path("understandingChecks")) {
                lines.add(pollLine("이해도 체크", check));
                checks++;
            }
        }
        lines.addFirst("청중 채팅 · " + chats + "건");
        if (general == 0) lines.add("일반 투표 · 미실시");
        if (checks == 0) lines.add("이해도 체크 · 미실시");
        return lines;
    }

    private static String pollLine(String label, JsonNode poll) {
        long total = poll.path("totalParticipants").asLong();
        long voters = poll.path("respondedParticipants").asLong();
        String time = CLOCK.format(Instant.parse(poll.required("openedAt").asText()));
        String heading = "%s %s · %s".formatted(label, time, poll.path("question").asText());
        String counts = "%d/%d명 응답(%s) · 미응답 %d명".formatted(voters, total, percentage(voters, total), total - voters);
        if (voters == 0) return heading + " · 응답 없음 · " + counts;
        var distribution = new StringJoiner(", ");
        for (JsonNode option : poll.path("options")) {
            long count = option.path("count").asLong();
            distribution.add("%s %d명(%s)".formatted(option.path("content").asText(), count, percentage(count, voters)));
        }
        return heading + " · " + counts + " · 응답자 중 " + distribution;
    }

    private static String percentage(long part, long total) {
        if (total == 0) return "—";
        return BigDecimal.valueOf(PollResultMath.percentage(part, total)).stripTrailingZeros().toPlainString() + "%";
    }

    private static List<String> withFallback(List<String> lines, String fallback) {
        return lines.isEmpty() ? List.of(fallback) : lines;
    }
}

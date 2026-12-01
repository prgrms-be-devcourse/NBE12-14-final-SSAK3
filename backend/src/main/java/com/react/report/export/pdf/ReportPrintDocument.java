package com.react.report.export.pdf;

import com.fasterxml.jackson.databind.JsonNode;
import com.react.report.dto.LessonSheet;
import com.react.report.print.ReportPrintFont;
import org.w3c.dom.Document;
import org.w3c.dom.Element;

import javax.xml.parsers.DocumentBuilderFactory;
import javax.xml.parsers.ParserConfigurationException;
import java.time.Duration;
import java.time.Instant;
import java.time.ZoneId;
import java.time.format.DateTimeFormatter;
import java.time.format.DateTimeParseException;
import java.util.HashMap;
import java.util.Locale;
import java.util.Map;
import java.util.StringJoiner;

/** 수업 보고서와 이전 형식의 회고 보고서를 각각 저장된 내용으로 인쇄한다. */
final class ReportPrintDocument {
    private static final DateTimeFormatter KOREAN_TIME = DateTimeFormatter.ofPattern("yyyy.MM.dd HH:mm")
            .withZone(ZoneId.of("Asia/Seoul"));
    private static final DateTimeFormatter CLOCK = DateTimeFormatter.ofPattern("HH:mm:ss").withZone(ZoneId.of("Asia/Seoul"));
    private static final DateTimeFormatter CLOCK_MILLIS = DateTimeFormatter.ofPattern("HH:mm:ss.SSS").withZone(ZoneId.of("Asia/Seoul"));
    private static final Map<String, String> UNDERSTANDING = Map.of(
            "UNDERSTOOD", "이해됨", "CONFUSED", "헷갈림", "NOT_UNDERSTOOD", "모르겠음");

    private final Document doc;
    private final Instant startedAt;
    private final ReportPrintFont font;
    private final Map<String, JsonNode> sources = new HashMap<>();
    private boolean escapedGlyph;

    ReportPrintDocument(Instant startedAt, ReportPrintFont font) {
        this.startedAt = startedAt;
        this.font = font;
        try {
            doc = DocumentBuilderFactory.newDefaultInstance().newDocumentBuilder().newDocument();
        } catch (ParserConfigurationException e) {
            throw new IllegalStateException(e);
        }
    }

    Document build(String title, Instant generatedAt, JsonNode content, LessonSheet sheet, String stylesheet) {
        Element html = doc.createElement("html");
        doc.appendChild(html);
        html.setAttribute("lang", "ko");
        Element head = el(html, "head");
        write(head, "title", "", sheet == null ? title : "수업 보고서");
        el(head, "style").setTextContent(stylesheet);
        Element body = el(html, "body");
        if (sheet == null) {
            legacyReport(body, title, generatedAt, content);
        } else {
            body.setAttribute("class", "lesson-sheet");
            write(body, "p", "kicker", "RE:ACT");
            write(body, "h1", "", "수업 보고서");
            write(body, "p", "meta", "수업 기록을 바탕으로 AI가 작성한 초안");
            for (var section : sheet.sections()) {
                write(body, "h2", "", section.title());
                for (String line : section.lines()) write(body, "p", "", line);
            }
            if (sheet.recordNote() != null) write(body, "p", "note", "기록 참고 · " + sheet.recordNote());
        }
        if (escapedGlyph) write(body, "p", "note", ReportPrintFont.SUBSTITUTION_NOTE);
        return doc;
    }

    private void legacyReport(Element body, String title, Instant generatedAt, JsonNode content) {
        write(body, "p", "kicker", "RE:ACT  /  회고 보고서");
        write(body, "h1", "", title);
        write(body, "p", "meta", "강연 시작  " + date(startedAt) + "    ·    보고서 생성  " + date(generatedAt) + "    (한국 시간)");

        JsonNode timeline = content.path("timeline");
        for (JsonNode window : timeline) {
            index(window, "sttSegments", "STT_SEGMENT", "segmentId");
            index(window, "chatMessages", "CHAT_MESSAGE", "messageId");
            index(window, "polls", "POLL_RESULT", "pollId");
            index(window, "understandingChecks", "POLL_RESULT", "pollId");
        }
        write(body, "h2", "", "AI 회고 요약");
        write(body, "p", "meta", content.path("evidencePolicy").asText(""));
        var overview = content.path("overview");
        overview(body, "주요 관심사", overview.path("mainInterests"));
        overview(body, "보충 설명 검토 지점", overview.path("reviewPoints"));
        overview(body, "다음 강연을 위한 제안", overview.path("suggestions"));
        if (!content.path("dataLimitations").isEmpty()) {
            write(body, "h3", "", "데이터 한계");
            for (JsonNode limit : content.path("dataLimitations")) write(body, "p", "note", limit.asText());
        }
        if (content.hasNonNull("followUp")) followUp(body, content.get("followUp"));
        write(body, "h2", "", "시간대별 상세 기록");
        if (!sources.isEmpty()) write(body, "p", "meta", "구간은 강연 시작 후 분·초, 원문의 시각은 한국 시간입니다.");
        int populated = 0;
        for (JsonNode window : timeline) {
            if (hasRecords(window)) {
                window(body, window);
                populated++;
            }
        }
        if (populated == 0) write(body, "p", "meta", "표시할 시간대별 기록이 없습니다.");
    }

    private void overview(Element parent, String title, JsonNode items) {
        write(parent, "h3", "", title);
        if (items.isEmpty()) write(parent, "p", "meta", "이 항목에 표시할 요약이 없습니다.");
        for (JsonNode item : items) {
            summaryItem(parent, item);
            int number = 0;
            for (JsonNode perspective : item.path("perspectives")) {
                write(parent, "h4", "", "의견 " + ++number);
                summaryItem(parent, perspective);
            }
        }
    }

    private void summaryItem(Element parent, JsonNode item) {
        write(parent, "p", "", item.path("text").asText(""));
        for (JsonNode limit : item.path("limitations")) write(parent, "p", "note", limit.asText());
        StringJoiner ranges = new StringJoiner(", ");
        for (JsonNode window : item.path("relatedWindows")) ranges.add(range(window, "startAt", "endAt"));
        if (ranges.length() > 0) write(parent, "p", "ref", "근거 시간대  " + ranges);
        for (JsonNode ref : item.path("evidence")) {
            String key = key(ref.path("type").asText(), ref.path("id"));
            var source = sources.get(key);
            if (source == null) {
                write(parent, "p", "ref", "연결된 근거 기록을 확인할 수 없습니다.");
                continue;
            }
            String label = switch (ref.path("type").asText()) {
                case "CHAT_MESSAGE" -> "청중 질문·의견  " + elapsed(source.path("createdAt"));
                case "STT_SEGMENT" -> "강사 발언  " + elapsed(source.path("startAt"));
                default -> "투표 결과  " + elapsed(source.path("openedAt"));
            };
            sourceLink(parent, key, label);
            for (JsonNode option : source.path("options")) {
                for (JsonNode id : ref.path("optionIds")) {
                    if (id.equals(option.path("optionId"))) {
                        write(parent, "p", "ref", "이 의견의 근거 선택지  " + option.path("content").asText()
                                + " · " + option.path("count").asText() + "명");
                    }
                }
            }
        }
    }

    private void followUp(Element parent, JsonNode followUp) {
        write(parent, "h2", "", "후속 답변 후보");
        if (followUp.path("groups").isEmpty()) {
            String message = switch (followUp.path("status").asText()) {
                case "NO_QUESTIONS" -> "청중 기록에서 후속 검토할 질문을 찾지 못했습니다.";
                case "ALL_ANSWERED" -> "청중 질문에 대한 답변이 강사 발언에서 확인되었습니다.";
                default -> "후속 답변 후보의 근거 기록을 확인할 수 없습니다.";
            };
            write(parent, "p", "meta", message);
        }
        for (JsonNode group : followUp.path("groups")) {
            write(parent, "h3", "", group.path("title").asText(""));
            boolean draft = group.path("kind").asText().equals("DRAFT");
            write(parent, "h4", "", draft ? "보충 설명 초안 · AI 제안" : "준비 방향 · AI 제안");
            write(parent, "p", "", group.path("text").asText(""));
            for (JsonNode question : group.path("questions")) {
                for (JsonNode request : question.path("requests")) {
                    String label = request.path("reexplanation").asBoolean() ? "재설명 요청" : "청중 질문";
                    sourceLink(parent, key("CHAT_MESSAGE", request.path("messageId")), label + " · " + request.path("quote").asText(""));
                }
            }
            for (JsonNode id : group.path("segmentIds")) {
                String key = key("STT_SEGMENT", id);
                JsonNode source = sources.get(key);
                sourceLink(parent, key, "참고한 강사 발언 " + (source == null ? "" : elapsed(source.path("startAt"))));
            }
        }
    }

    private void window(Element parent, JsonNode window) {
        write(parent, "h3", "", range(window, "startAt", "endAt"));
        for (JsonNode gap : window.path("sttGaps")) {
            JsonNode from = gap.hasNonNull("startedAt") ? gap.path("startedAt") : gap.path("startAt");
            JsonNode to = gap.hasNonNull("endedAt") ? gap.path("endedAt") : gap.path("endAt");
            write(parent, "p", "note", "전사 누락 구간  " + clock(from) + " ~ "
                    + (to.isTextual() ? clock(to) : "복구 시각 미확인"));
        }
        for (JsonNode row : window.path("sttSegments")) {
            recordTitle(parent, row, "STT_SEGMENT", "segmentId", "강사 발언 · 실제 기록  "
                    + clock(row.path("startAt")) + " ~ " + clock(row.path("endAt")));
            write(parent, "p", "source", row.path("transcript").asText(""));
        }
        for (JsonNode row : window.path("chatMessages")) {
            recordTitle(parent, row, "CHAT_MESSAGE", "messageId", "청중 질문·의견 · 실제 기록  " + clock(row.path("createdAt")));
            write(parent, "p", "source", row.path("text").asText(""));
        }
        for (JsonNode row : window.path("understandingChecks")) poll(parent, row, "이해도 체크");
        for (JsonNode row : window.path("polls")) poll(parent, row, "투표");
        for (JsonNode opinion : window.path("audienceOpinions")) {
            if (opinion.path("status").asText().equals("FAILED")) {
                write(parent, "p", "note", "청중 의견 AI 분석 실패  " + range(opinion, "startAt", "endAt"));
            } else {
                write(parent, "h4", "", "청중 의견 · AI 요약  " + opinion.path("topic").asText(""));
                write(parent, "p", "", opinion.path("summary").asText(""));
            }
        }
    }

    private void poll(Element window, JsonNode poll, String kind) {
        Element parent = el(window, "div");
        parent.setAttribute("class", "poll");
        recordTitle(parent, poll, "POLL_RESULT", "pollId", kind + " · 최종 집계  "
                + clock(poll.path("openedAt")) + " ~ " + clock(poll.path("closedAt")));
        write(parent, "p", "", poll.path("question").asText(""));
        if (poll.path("options").isArray()) {
            for (JsonNode option : poll.path("options")) {
                write(parent, "p", "source", option.path("content").asText() + "  ·  " + option.path("count").asText() + "명");
            }
        } else {
            // 이전 보고서에서는 선택지 이름별 응답 수만 저장했다.
            poll.path("counts").properties().forEach(entry -> write(parent, "p", "source",
                    UNDERSTANDING.getOrDefault(entry.getKey(), entry.getKey()) + "  ·  " + entry.getValue().asText() + "명"));
        }
        write(parent, "p", "meta", "전체 " + people(poll, "totalParticipants") + "  ·  응답 "
                + people(poll, "respondedParticipants") + "  ·  미응답 " + people(poll, "unrespondedParticipants"));
    }

    private String people(JsonNode poll, String field) {
        return poll.hasNonNull(field) ? poll.path(field).asText() + "명" : "확인 필요";
    }

    private void index(JsonNode window, String field, String type, String idField) {
        for (JsonNode row : window.path(field)) {
            if (row.hasNonNull(idField)) sources.putIfAbsent(key(type, row.get(idField)), row);
        }
    }

    private void recordTitle(Element parent, JsonNode row, String type, String idField, String label) {
        Element heading = write(parent, "h4", "", label);
        String key = key(type, row.path(idField));
        // 시간대를 걸치는 발언은 첫 번째 원문에만 링크의 목적지를 둔다.
        if (sources.get(key) == row) heading.setAttribute("id", key);
    }

    private void sourceLink(Element parent, String key, String label) {
        if (sources.containsKey(key)) {
            Element paragraph = el(parent, "p");
            paragraph.setAttribute("class", "ref");
            write(paragraph, "a", "", label).setAttribute("href", "#" + key);
        } else {
            write(parent, "p", "ref", label + " · 연결된 원문 확인 불가");
        }
    }

    private static String key(String type, JsonNode id) {
        return type + "-" + id.asLong();
    }

    private static boolean hasRecords(JsonNode window) {
        return !(window.path("sttSegments").isEmpty() && window.path("chatMessages").isEmpty()
                && window.path("polls").isEmpty() && window.path("understandingChecks").isEmpty()
                && window.path("sttGaps").isEmpty() && window.path("audienceOpinions").isEmpty());
    }

    private String range(JsonNode row, String from, String to) {
        return elapsed(row.path(from)) + " ~ " + elapsed(row.path(to));
    }

    private String elapsed(JsonNode time) {
        if (!time.isTextual()) return "시각 확인 필요";
        try {
            Instant at = Instant.parse(time.asText());
            if (startedAt == null || at.isBefore(startedAt)) return date(at);
            long seconds = Duration.between(startedAt, at).toSeconds();
            return String.format(Locale.ROOT, "%02d:%02d", seconds / 60, seconds % 60);
        } catch (DateTimeParseException e) {
            return "시각 확인 필요";
        }
    }

    private static String date(Instant instant) {
        return instant == null ? "시각 확인 필요" : KOREAN_TIME.format(instant);
    }

    private static String clock(JsonNode value) {
        if (!value.isTextual()) return "시각 확인 필요";
        try {
            Instant at = Instant.parse(value.asText());
            return (at.getNano() == 0 ? CLOCK : CLOCK_MILLIS).format(at);
        } catch (DateTimeParseException e) {
            return "시각 확인 필요";
        }
    }

    private Element el(Element parent, String tag) {
        Element child = doc.createElement(tag);
        parent.appendChild(child);
        return child;
    }

    private Element write(Element parent, String tag, String css, String value) {
        Element child = el(parent, tag);
        if (!css.isEmpty()) child.setAttribute("class", css);
        String text = font.format(value);
        escapedGlyph |= !value.equals(text);
        child.setTextContent(text);
        return child;
    }
}

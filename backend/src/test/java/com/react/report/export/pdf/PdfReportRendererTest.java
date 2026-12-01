package com.react.report.export.pdf;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.react.report.dto.LessonSheet;
import com.react.report.print.ReportPrintFont;
import com.react.report.service.LessonSheetService;
import org.apache.pdfbox.Loader;
import org.apache.pdfbox.text.PDFTextStripper;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.nio.file.Path;
import java.time.Instant;
import java.util.List;
import java.util.stream.IntStream;

import static org.assertj.core.api.Assertions.assertThat;

class PdfReportRendererTest {
    @TempDir Path directory;
    private final ObjectMapper mapper = new ObjectMapper();
    private final ReportPrintFont font;
    private final PdfReportRenderer renderer;

    PdfReportRendererTest() throws Exception {
        font = new ReportPrintFont();
        renderer = new PdfReportRenderer(font);
    }

    @Test
    void usesThePreviewSubstitutionAndSingleNoticeForUnsupportedPdfCharacters() throws Exception {
        var content = mapper.readTree("""
                {"review":{"summary":[{"text":"한자 漢, 표정 🤔","segmentIds":[1]}],
                  "repeatedQuestions":[],"evaluation":{"understood":[],"difficult":[]},"plans":[]},"timeline":[]}
                """);
        var sheet = new LessonSheetService(mapper, font).forReport(content);
        var note = ReportPrintFont.SUBSTITUTION_NOTE;
        assertThat(sheet.sections().getFirst().lines().getLast()).isEqualTo(note);
        assertThat(content.required("review").required("summary").get(0).required("text").asText()).contains("漢", "🤔");
        String line = sheet.sections().get(1).lines().getFirst();
        assertThat(line).contains("한자 [U+6F22], 표정 [U+1F914]");

        Path output = directory.resolve("대체글자.pdf");
        renderer.render("수업", null, null, content, sheet, output);
        try (var document = Loader.loadPDF(output.toFile())) {
            String text = new PDFTextStripper().getText(document).replaceAll("\\s+", " ");
            assertThat(text).containsSubsequence("기본 정보", note, "수업 내용", line);
            assertThat(text.indexOf(note)).isEqualTo(text.lastIndexOf(note));
        }
    }

    @Test
    void printsAllFivePreviewSectionsAcrossPagesWithoutIncludingThePrivateTimeline() throws Exception {
        var lessonLines = IntStream.rangeClosed(1, 90).mapToObj(n -> "설명 " + n + "번째 문장").toList();
        var sheet = new LessonSheet(List.of(
                new LessonSheet.Section("기본 정보", List.of("수업명 · 트랜잭션 <A&B>", "장소 · 미등록")),
                new LessonSheet.Section("수업 내용", lessonLines),
                new LessonSheet.Section("수강생 반응", List.of("예외가 전달되는 지점에 대한 질문이 반복되었음.")),
                new LessonSheet.Section("수업 평가", List.of("응답자 일부가 두 경로를 구별하는 데 어려움을 표현했음.")),
                new LessonSheet.Section("향후 지도 계획", List.of("두 호출 경로를 비교하는 예시를 제안함."))),
                "수업 내용은 음성 기록이 남아 있는 구간을 바탕으로 작성했음.");
        var content = mapper.readTree("""
                {"overview":{},"timeline":[{"chatMessages":[{"messageId":1,"text":"상세 기록 원문"}]}]}
                """);
        Path output = directory.resolve("수업.pdf");
        renderer.render("기존 제목", null, null, content, sheet, output);

        try (var document = Loader.loadPDF(output.toFile())) {
            String text = new PDFTextStripper().getText(document).replaceAll("\\s+", " ");
            assertThat(document.getNumberOfPages()).isGreaterThan(1);
            assertThat(text).containsSubsequence("기본 정보", "수업명 · 트랜잭션 <A&B>", "장소 · 미등록",
                    "수업 내용", "설명 1번째 문장", "설명 90번째 문장", "수강생 반응", "예외가 전달되는 지점에 대한 질문이 반복되었음.",
                    "수업 평가", "응답자 일부가 두 경로를 구별하는 데 어려움을 표현했음.", "향후 지도 계획", "두 호출 경로를 비교하는 예시를 제안함.",
                    "기록 참고", sheet.recordNote());
            assertThat(text).doesNotContain("기존 제목", "시간대별 상세 기록", "상세 기록 원문", "AI 회고 요약", "강연 회고 보고서",
                    ReportPrintFont.SUBSTITUTION_NOTE);
        }
    }

    @Test
    void rendersSearchableKoreanAndLegacyCountsWithoutExecutingMarkup() throws Exception {
        var content = mapper.readTree("""
                {
                  "overview":{"mainInterests":[{"text":"강사의 예제 & 청중의 질문",
                    "relatedWindows":[{"startAt":"2026-11-30T01:00:00Z","endAt":"2026-11-30T01:01:00Z"}],
                    "evidence":[{"type":"CHAT_MESSAGE","id":8}]}]},
                  "timeline":[{"startAt":"2026-11-30T01:00:00Z","endAt":"2026-11-30T01:01:00Z",
                    "chatMessages":[{"messageId":8,"createdAt":"2026-11-30T01:00:21Z","text":"<b>질문 원문</b>"}],
                    "understandingChecks":[{"pollId":9,"question":"설명을 이해하셨나요?",
                       "counts":{"UNDERSTOOD":8,"CONFUSED":4}}],
                    "sttGaps":[{"startedAt":"2026-11-30T01:00:15Z","endedAt":null}]}],
                  "dataLimitations":["분석에 실패한 구간이 있습니다."]
                }
                """);
        Path output = directory.resolve("한글.pdf");
        Instant start = Instant.parse("2026-11-30T01:00:00Z");
        renderer.render("리액트 강연", start, start.plusSeconds(3600), content, null, output);

        try (var document = Loader.loadPDF(output.toFile())) {
            String text = new PDFTextStripper().getText(document).replaceAll("\\s+", " ");
            assertThat(text).contains("리액트 강연", "강사의 예제 & 청중의 질문", "<b>질문 원문</b>", "이해됨", "8명",
                    "분석에 실패한 구간", "복구 시각 미확인", "00:21", "10:00", "11:00");
            assertThat(document.getPages()).anySatisfy(page ->
                    assertThat(page.getAnnotations()).anyMatch(annotation -> annotation.getSubtype().equals("Link")));
        }
    }

    @Test
    void keepsOpposingPerspectivesLinkedToTheirOwnPollOptionsAndFollowUpSources() throws Exception {
        var content = mapper.readTree("""
                {
                  "overview":{"reviewPoints":[{"text":"설명의 속도에 대한 의견이 엇갈렸습니다.",
                    "perspectives":[
                      {"text":"속도를 유지하자","evidence":[{"type":"POLL_RESULT","id":12,"optionIds":[31]}]},
                      {"text":"보충 설명이 필요하다","evidence":[{"type":"POLL_RESULT","id":12,"optionIds":[32]}]}]}]},
                  "followUp":{"status":"CANDIDATES","groups":[{"title":"선택지 차이","kind":"DRAFT","text":"두 경우를 비교해 보세요.",
                    "questions":[{"requests":[{"messageId":8,"quote":"어떻게 다른가요?","reexplanation":true}]}],"segmentIds":[6]}]},
                  "timeline":[{"startAt":"2026-11-30T01:00:00Z","endAt":"2026-11-30T01:01:00Z",
                    "chatMessages":[{"messageId":8,"createdAt":"2026-11-30T01:00:21Z","text":"두 가지는 어떻게 다른가요?"}],
                    "sttSegments":[{"segmentId":6,"startAt":"2026-11-30T01:00:00.123Z","endAt":"2026-11-30T01:00:05Z","transcript":"예를 들어 볼게요."}],
                    "polls":[{"pollId":12,"question":"다음 순서","options":[
                      {"optionId":31,"content":"바로 진행","count":3},{"optionId":32,"content":"추가 설명","count":2}]}],
                    "audienceOpinions":[{"status":"FAILED","startAt":"2026-11-30T01:00:00Z","endAt":"2026-11-30T01:00:30Z"}]}]}
                """);
        Path output = directory.resolve("opinions.pdf");
        Instant start = Instant.parse("2026-11-30T01:00:00Z");
        renderer.render("의견 검토", start, start, content, null, output);
        try (var document = Loader.loadPDF(output.toFile())) {
            String text = new PDFTextStripper().getText(document).replaceAll("\\s+", " ");
            assertThat(text).containsSubsequence("속도를 유지하자", "이 의견의 근거 선택지 바로 진행 · 3명",
                    "보충 설명이 필요하다", "이 의견의 근거 선택지 추가 설명 · 2명");
            assertThat(text).contains("재설명 요청 · 어떻게 다른가요?", "참고한 강사 발언", "보충 설명 초안 · AI 제안",
                    "10:00:00.123", "청중 의견 AI 분석 실패");
        }
    }

    @Test
    void rendersEmptyCompletedReportWithoutAddingSyntheticRecords() throws Exception {
        Path output = directory.resolve("empty.pdf");
        var content = mapper.readTree("""
                {"overview":{},"dataLimitations":["수집된 기록이 없어 요약할 수 없습니다."]}
                """);
        renderer.render("빈 기록", null, null, content, null, output);
        try (var document = Loader.loadPDF(output.toFile())) {
            String text = new PDFTextStripper().getText(document);
            assertThat(text).contains("표시할 시간대별 기록이 없습니다.", "수집된 기록이 없어 요약할 수 없습니다.")
                    .doesNotContain("후속 답변 후보");
        }
    }
}

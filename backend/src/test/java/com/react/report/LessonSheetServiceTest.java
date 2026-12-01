package com.react.report;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ArrayNode;
import com.fasterxml.jackson.databind.node.ObjectNode;
import com.react.report.print.ReportPrintFont;
import com.react.report.service.LessonSheetService;
import org.junit.jupiter.api.Test;

import static org.assertj.core.api.Assertions.assertThat;

class LessonSheetServiceTest {
    private final ObjectMapper mapper = new ObjectMapper();
    private final LessonSheetService service;
    private final ObjectNode content;

    LessonSheetServiceTest() throws Exception {
        service = new LessonSheetService(mapper, new ReportPrintFont());
        content = (ObjectNode) mapper.readTree("""
                {"review":{
                  "summary":[{"text":"주문 경로를 설명했음.","segmentIds":[1]},{"text":"실패 사례를 비교했음.","segmentIds":[2]}],
                  "audienceResponse":{"text":"결제 실패와 주문 상태에 관한 질문이 반복되었음.",
                                      "evidence":[{"type":"CHAT_MESSAGE","id":3}]},
                  "repeatedQuestions":[{"title":"주문은 남나요?","participantCount":2,"requestIds":[3,4],
                                        "answerSegmentIds":[],"suggestion":"각 경로를 도식화할 것을 제안함."}],
                  "evaluation":{"understood":[],"difficult":[{"text":"일부 수강생이 예외 전달을 어려워했음.",
                                                              "evidence":[{"type":"CHAT_MESSAGE","id":3}]}]},
                  "plans":[]},
                 "timeline":[{"sttGaps":[],"audienceOpinions":[{"status":"FAILED"}]}],
                 "dataLimitations":["청중 의견 분석에 실패했습니다."]}
                """);
    }

    @Test
    void buildsParagraphsFromStoredNarrativesAndSeparatesThePartialTranscriptNote() {
        var full = service.forReport(content);
        assertThat(full.sections()).hasSize(5);
        assertThat(full.sections().get(1).lines()).containsExactly("주문 경로를 설명했음. 실패 사례를 비교했음.");
        assertThat(full.sections().get(2).lines()).containsExactly("결제 실패와 주문 상태에 관한 질문이 반복되었음.");
        assertThat(full.sections().get(3).lines()).containsExactly("일부 수강생이 예외 전달을 어려워했음.");
        assertThat(full.recordNote()).isNull();

        ((ArrayNode) content.at("/timeline/0/sttGaps")).addObject().put("gapId", 42);
        var partial = service.forReport(content);
        assertThat(partial.sections()).isEqualTo(full.sections());
        assertThat(partial.recordNote()).isEqualTo("수업 내용은 음성 기록이 남아 있는 구간을 바탕으로 작성했음.");

        ((ArrayNode) content.at("/review/summary")).removeAll();
        var empty = service.forReport(content);
        assertThat(empty.sections().get(1).lines()).containsExactly("기록된 강사 발언으로 수업 내용을 요약하기 어려웠음.");
        assertThat(empty.recordNote()).isNull();
    }

    @Test
    void onlyOlderSavedReportsRecoverAnObservationFromOtherStoredEvidence() {
        var review = (ObjectNode) content.required("review");
        review.putNull("audienceResponse");
        assertThat(service.forReport(content).sections().get(2).lines())
                .containsExactly("기록에서 수강생의 주요 반응을 특정하기 어려웠음.");
        review.remove("audienceResponse");
        assertThat(service.forReport(content).sections().get(2).lines())
                .containsExactly("수업 중 ‘주문은 남나요?’라는 질문이 반복되었음.");
    }
}

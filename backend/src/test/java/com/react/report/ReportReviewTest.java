package com.react.report;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ObjectNode;
import com.react.report.dto.LessonInfo;
import com.react.report.dto.ReportContent;
import com.react.report.dto.ReportFollowUp;
import com.react.report.dto.ReportInput;
import com.react.report.service.ReportInputService;
import com.react.report.service.ReportOverviewService;
import com.react.report.service.ReportOverviewValidator;
import com.react.stt.dto.SttRecordsView;
import org.junit.jupiter.api.Test;

import java.time.Instant;
import java.time.LocalDateTime;
import java.util.List;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

class ReportReviewTest {
    private static final Instant START = Instant.parse("2026-12-01T00:00:00Z");
    private static final ReportInput.Window WINDOW = new ReportInput.Window(START, START.plusSeconds(60));
    private final ObjectMapper mapper = new ObjectMapper().findAndRegisterModules();

    @Test
    void 두_사람이_세_메시지로_물은_같은_질문은_답변이_확인되어도_보완점에_남는다() throws Exception {
        var draft = draft();
        var content = generate(draft);
        assertThat(content.followUp().status()).isEqualTo(ReportFollowUp.Status.ALL_ANSWERED);
        assertThat(content.review().repeatedQuestions()).singleElement().satisfies(group -> {
            assertThat(group.requestIds()).containsExactly(10L, 11L, 12L);
            assertThat(group.participantCount()).isEqualTo(2);
            assertThat(group.answerSegmentIds()).containsExactly(22L);
            assertThat(group.suggestion()).isEqualTo("호출 순서를 예시로 보충한다.");
        });
        assertThat(content.review().summary()).extracting(item -> item.segmentIds().getFirst()).containsExactly(20L, 22L);
        assertThat(content.review().evaluation().understood()).isEmpty();
        assertThat(content.review().evaluation().difficult()).hasSize(1);
        assertThat(content.review().plans()).hasSize(1);
        assertThat(content.lessonInfo().hostName()).isEqualTo("강연자 이름");
    }

    @Test
    void 질문_뒤의_답변이_확인되지_않아도_반복과_참여자_수는_보존한다() throws Exception {
        var draft = draft();
        ((ObjectNode) draft.at("/followUp/groups/0/questions/0"))
                .putArray("answerSegmentIds").add(20);
        var content = generate(draft);
        assertThat(content.followUp().status()).isEqualTo(ReportFollowUp.Status.CANDIDATES);
        assertThat(content.review().repeatedQuestions()).singleElement().satisfies(group -> {
            assertThat(group.answerSegmentIds()).isEmpty();
            assertThat(group.participantCount()).isEqualTo(2);
        });
    }

    @Test
    void 원문에_없는_인용이나_강사_단독_평가는_해당_항목에서만_제외한다() throws Exception {
        var draft = draft();
        ((ObjectNode) draft.at("/followUp/groups/0/questions/0/requests/0")).put("quote", "다른 방의 질문");
        ((ObjectNode) draft.at("/review/summary/0")).putArray("segmentIds").add(9999);
        ObjectNode evaluation = (ObjectNode) draft.at("/review/evaluation");
        var item = evaluation.withArray("understood").addObject().put("text", "모두 이해했다.");
        item.putArray("evidence").addObject().put("type", "STT_SEGMENT").put("id", 20);
        var content = generate(draft);
        assertThat(content.followUp().status()).isEqualTo(ReportFollowUp.Status.UNAVAILABLE);
        assertThat(content.review().repeatedQuestions()).isEmpty();
        assertThat(content.review().evaluation().understood()).isEmpty();
        assertThat(content.review().evaluation().difficult()).hasSize(1);
        assertThat(content.review().summary()).singleElement().satisfies(row -> assertThat(row.segmentIds()).containsExactly(20L));
        assertThat(content.review().plans()).hasSize(1);
        assertThat(content.dataLimitations()).anyMatch(note -> note.contains("강연 내용 요약"));
        assertThat(content.dataLimitations()).anyMatch(note -> note.contains("이해했다는 반응"));
    }

    private ObjectNode draft() throws Exception {
        return (ObjectNode) mapper.readTree("""
                {"review":{"summary":[{"text":"예시로 비교했다.","segmentIds":[22]},{"text":"용어를 소개했다.","segmentIds":[20]}],
                  "evaluation":{"understood":[],"difficult":[{"text":"차이를 다시 물었다.","evidence":[{"type":"CHAT_MESSAGE","id":11}]}]},
                  "plans":[{"text":"두 경우를 비교한다.","evidence":[{"type":"CHAT_MESSAGE","id":11}]}]},
                 "followUp":{"reviewedChatIds":[10,11,12],"groups":[{
                   "title":"차이가 무엇인가요?","kind":"PREPARATION","text":"참고 예시를 준비한다.","segmentIds":[],
                   "suggestion":"호출 순서를 예시로 보충한다.","questions":[{"requests":[
                     {"messageId":10,"quote":"차이?","reexplanation":false},
                     {"messageId":11,"quote":"차이를 다시요","reexplanation":true},
                     {"messageId":12,"quote":"차이점은요?","reexplanation":false}],
                   "answerSegmentIds":[22]}]}]}}
                """);
    }

    private ReportContent generate(JsonNode draft) {
        var chats = List.of(chat(10, "p1", "차이?"), chat(11, "p1", "차이를 다시요"), chat(12, "p2", "차이점은요?"));
        var stt = new SttRecordsView(1, List.of(speech(20, 1), speech(22, 14)), List.of());
        var at = LocalDateTime.of(2026, 12, 1, 9, 0);
        var room = new LessonInfo("수업명", "강연자 이름", at, at.plusMinutes(1), 2);
        var input = new ReportInput(1, START, WINDOW.endAt(), stt, chats, List.of(), List.of(), room);
        var inputs = mock(ReportInputService.class);
        when(inputs.collect(1, "host")).thenReturn(input);
        var reports = new ReportOverviewService(inputs, payload -> {
            assertThat(payload.toString()).doesNotContain("수업명", "강연자 이름");
            return draft;
        }, new ReportOverviewValidator(), mapper);
        return reports.generate(1, "host");
    }

    private ReportInput.Chat chat(long id, String participant, String text) {
        return new ReportInput.Chat(id, participant, text, START.plusSeconds(id), WINDOW);
    }

    private SttRecordsView.Segment speech(long id, int seconds) {
        Instant time = START.plusSeconds(seconds);
        return new SttRecordsView.Segment(id, 1, "발언 " + id, time, time.plusSeconds(1), time.plusSeconds(2));
    }
}

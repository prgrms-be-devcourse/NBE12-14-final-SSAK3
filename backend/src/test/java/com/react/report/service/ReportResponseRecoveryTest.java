package com.react.report.service;

import ch.qos.logback.classic.Logger;
import ch.qos.logback.classic.spi.ILoggingEvent;
import ch.qos.logback.core.read.ListAppender;
import com.react.report.repository.ReportAttemptRepository;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import org.slf4j.LoggerFactory;
import org.springframework.dao.DataAccessResourceFailureException;

import java.util.List;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.anyInt;
import static org.mockito.Mockito.*;

class ReportResponseRecoveryTest {
    private static final String RESPONSE_ID = "resp_private_test";
    private static final String PRIVATE_DETAIL = "private failure details";
    private final ReportAttemptRepository attempts = mock(ReportAttemptRepository.class);
    private final BackgroundReportClient client = mock(BackgroundReportClient.class);
    private final ReportResponseRecovery recovery = new ReportResponseRecovery(attempts,
            mock(BackgroundReportGeneration.class), client);
    private final Logger logger = (Logger) LoggerFactory.getLogger(ReportResponseRecovery.class);
    private final ListAppender<ILoggingEvent> logs = new ListAppender<>();

    @BeforeEach
    void prepare() {
        when(attempts.dueDeletes(anyInt())).thenReturn(List.of(RESPONSE_ID));
        logs.start();
        logger.addAppender(logs);
    }

    @AfterEach
    void detachAppender() {
        logger.detachAppender(logs);
        logs.stop();
    }

    @Test
    void 삭제_거부는_OpenAI_진단코드로_기록하고_다음_처리로_미룬다() {
        var failure = ReportGenerationException.httpFailure(403);
        failure.initCause(new IllegalStateException(PRIVATE_DETAIL));
        doThrow(failure).when(client).delete(RESPONSE_ID);

        recovery.deleteResponses();

        verify(attempts, never()).finishDelete(RESPONSE_ID);
        verify(attempts).deferDelete(RESPONSE_ID);
        assertSafeLog("stage=openai_delete", "code=OPENAI_HTTP_403");
    }

    @ParameterizedTest
    @ValueSource(booleans = {true, false})
    void 삭제_성공이나_404_후_완료_저장에_실패하면_DB_단계에서_재시도한다(boolean alreadyDeleted) {
        if (alreadyDeleted) doThrow(new BackgroundReportClient.NotFound()).when(client).delete(RESPONSE_ID);
        doThrow(new DataAccessResourceFailureException(PRIVATE_DETAIL)).when(attempts).finishDelete(RESPONSE_ID);

        recovery.deleteResponses();

        verify(client).delete(RESPONSE_ID);
        verify(attempts).finishDelete(RESPONSE_ID);
        verify(attempts).deferDelete(RESPONSE_ID);
        assertSafeLog("stage=db_finish", "code=DataAccessResourceFailureException",
                alreadyDeleted ? "remoteResult=not_found" : "remoteResult=deleted");
    }

    private void assertSafeLog(String... expectedFields) {
        assertThat(logs.list).singleElement().satisfies(event -> {
            assertThat(event.getFormattedMessage()).contains(expectedFields).doesNotContain(RESPONSE_ID, PRIVATE_DETAIL);
            assertThat(event.getThrowableProxy()).isNull();
        });
    }
}

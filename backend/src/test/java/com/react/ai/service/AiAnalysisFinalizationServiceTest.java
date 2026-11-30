package com.react.ai.service;

import com.react.ai.domain.AiAnalysisStatus;
import com.react.ai.event.AiAnalysisFinalized;
import com.react.ai.repository.AiAnalysisFinalizationRepository;
import com.react.ai.repository.AiAnalysisRepository;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.context.ApplicationEventPublisher;
import org.springframework.context.event.ContextClosedEvent;
import org.springframework.context.support.StaticApplicationContext;

import java.time.Duration;
import java.time.LocalDateTime;
import java.util.List;
import java.util.Set;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.*;
import static org.mockito.Mockito.*;

class AiAnalysisFinalizationServiceTest {
    private final AiAnalysisFinalizationRepository finalizations = mock(AiAnalysisFinalizationRepository.class);
    private final AiAnalysisRepository analyses = mock(AiAnalysisRepository.class);
    private final AudienceAnalysisService audience = mock(AudienceAnalysisService.class);
    private final AiAnalysisWindowCalculator calculator = new AiAnalysisWindowCalculator();
    private final ApplicationEventPublisher events = mock(ApplicationEventPublisher.class);
    private final LocalDateTime startedAt = LocalDateTime.of(2026, 11, 18, 10, 0);
    private final LocalDateTime endedAt = startedAt.plusSeconds(75);
    private final AiAnalysisFinalizationRepository.EndedRoom room =
            new AiAnalysisFinalizationRepository.EndedRoom(10L, startedAt, endedAt);
    private AiAnalysisFinalizationService service;

    @BeforeEach
    void setUp() {
        service = new AiAnalysisFinalizationService(finalizations, analyses, audience, calculator, events);
        when(finalizations.claim(eq(room), any(), eq(Duration.ofSeconds(90)))).thenReturn(true);
        when(finalizations.renewLease(eq(10L), any(), eq(Duration.ofSeconds(90)))).thenReturn(true);
        when(finalizations.complete(eq(10L), any(), anyInt())).thenReturn(true);
        when(analyses.findResumableBatchWindowStarts(anyLong(), any(), any())).thenReturn(Set.of());
    }

    @Test
    void 누락된_정규_구간과_잔여_구간을_오래된_순서로_최대_세개_처리한다() {
        when(analyses.findWithin(10L, startedAt, endedAt))
                .thenReturn(List.of())
                .thenReturn(List.of(
                        analysis(startedAt, startedAt.plusSeconds(30), AiAnalysisStatus.COMPLETED),
                        analysis(startedAt.plusSeconds(30), startedAt.plusSeconds(60), AiAnalysisStatus.COMPLETED),
                        analysis(startedAt.plusSeconds(60), endedAt, AiAnalysisStatus.COMPLETED)
                ));

        service.processRoom(room, 3, Duration.ofSeconds(90));

        var order = inOrder(audience);
        order.verify(audience).process(eq(10L), eq(startedAt), eq(startedAt.plusSeconds(30)), any());
        order.verify(audience).process(eq(10L), eq(startedAt.plusSeconds(30)), eq(startedAt.plusSeconds(60)), any());
        order.verify(audience).process(eq(10L), eq(startedAt.plusSeconds(60)), eq(endedAt), any());
        verify(finalizations).complete(eq(10L), any(), eq(0));
        verify(events).publishEvent(new AiAnalysisFinalized(10L));
    }

    @Test
    void PENDING이나_PROCESSING_분석이_있으면_finalization을_완료하지_않는다() {
        when(analyses.findWithin(10L, startedAt, endedAt)).thenReturn(List.of(
                analysis(startedAt, startedAt.plusSeconds(30), AiAnalysisStatus.COMPLETED),
                analysis(startedAt.plusSeconds(30), startedAt.plusSeconds(60), AiAnalysisStatus.PENDING),
                analysis(startedAt.plusSeconds(60), endedAt, AiAnalysisStatus.PROCESSING)
        ));

        service.processRoom(room, 3, Duration.ofSeconds(90));

        verify(finalizations).release(eq(10L), any());
        verify(finalizations, never()).complete(anyLong(), any(), anyInt());
        verifyNoInteractions(audience);
        verifyNoInteractions(events);
    }

    @Test
    void FAILED_분석은_종결로_보고_실패_개수를_기록한다() {
        when(analyses.findWithin(10L, startedAt, endedAt)).thenReturn(List.of(
                analysis(startedAt, startedAt.plusSeconds(30), AiAnalysisStatus.COMPLETED),
                analysis(startedAt.plusSeconds(30), startedAt.plusSeconds(60), AiAnalysisStatus.FAILED),
                analysis(startedAt.plusSeconds(60), endedAt, AiAnalysisStatus.COMPLETED)
        ));

        service.processRoom(room, 3, Duration.ofSeconds(90));

        verify(finalizations).complete(eq(10L), any(), eq(1));
        verify(events).publishEvent(new AiAnalysisFinalized(10L));
        verifyNoInteractions(audience);
    }

    @Test
    void 종료_후_처리_실행_결과는_완료와_실패한_분석_구간_수를_반환한다() {
        when(finalizations.findCandidates(5)).thenReturn(List.of(room));
        when(analyses.findWithin(10L, startedAt, endedAt)).thenReturn(List.of(
                analysis(startedAt, startedAt.plusSeconds(30), AiAnalysisStatus.COMPLETED),
                analysis(startedAt.plusSeconds(30), startedAt.plusSeconds(60), AiAnalysisStatus.FAILED),
                analysis(startedAt.plusSeconds(60), endedAt, AiAnalysisStatus.COMPLETED)
        ));

        var run = service.processPendingRooms(5, 3, Duration.ofSeconds(90));

        assertThat(run.targetRooms()).isEqualTo(1);
        assertThat(run.completedRooms()).isEqualTo(1);
        assertThat(run.failedRooms()).isZero();
        assertThat(run.deferredRooms()).isZero();
        assertThat(run.failedAnalysisWindows()).isEqualTo(1);
        assertThat(run.errors()).isZero();
    }

    @Test
    void 종료_gate가_활성화되면_새_finalization_room_claim을_시작하지_않는다() {
        AiAnalysisShutdownGate gate = stoppedGate();
        service = new AiAnalysisFinalizationService(finalizations, analyses, audience, calculator, events, gate);

        var run = service.processPendingRooms(5, 3, Duration.ofSeconds(90));

        assertThat(run.targetRooms()).isZero();
        verify(finalizations, never()).findCandidates(anyInt());
        verify(finalizations, never()).claim(any(), any(), any());
        verifyNoInteractions(audience);
    }

    @Test
    void 종료_gate가_현재_window_완료_후_활성화되면_lease를_해제하고_deferred로_남긴다() {
        AiAnalysisShutdownGate gate = new AiAnalysisShutdownGate();
        service = new AiAnalysisFinalizationService(finalizations, analyses, audience, calculator, events, gate);
        when(analyses.findWithin(10L, startedAt, endedAt)).thenReturn(List.of());
        doAnswer(invocation -> {
            gate.onContextClosed(new ContextClosedEvent(new StaticApplicationContext()));
            return null;
        }).when(audience).process(eq(10L), eq(startedAt), eq(startedAt.plusSeconds(30)), any());

        service.processRoom(room, 3, Duration.ofSeconds(90));

        verify(audience).process(eq(10L), eq(startedAt), eq(startedAt.plusSeconds(30)), any());
        verify(audience, never()).process(eq(10L), eq(startedAt.plusSeconds(30)), any(), any());
        verify(finalizations).release(eq(10L), any());
        verify(finalizations, never()).complete(anyLong(), any(), anyInt());
    }

    @Test
    void 미완료_분석이_남은_finalization은_지연으로_반환한다() {
        when(finalizations.findCandidates(5)).thenReturn(List.of(room));
        when(analyses.findWithin(10L, startedAt, endedAt)).thenReturn(List.of(
                analysis(startedAt, startedAt.plusSeconds(30), AiAnalysisStatus.COMPLETED),
                analysis(startedAt.plusSeconds(30), startedAt.plusSeconds(60), AiAnalysisStatus.PENDING)
        ));

        var run = service.processPendingRooms(5, 3, Duration.ofSeconds(90));

        assertThat(run.targetRooms()).isEqualTo(1);
        assertThat(run.deferredRooms()).isEqualTo(1);
        assertThat(run.completedRooms()).isZero();
        assertThat(run.failedRooms()).isZero();
    }

    @Test
    void lease를_갱신하지_못하면_더_이상_Gemini_호출을_시작하지_않는다() {
        when(analyses.findWithin(10L, startedAt, endedAt)).thenReturn(List.of());
        when(finalizations.renewLease(eq(10L), any(), eq(Duration.ofSeconds(90)))).thenReturn(false);

        service.processRoom(room, 3, Duration.ofSeconds(90));

        verifyNoInteractions(audience);
        verify(finalizations, never()).complete(anyLong(), any(), anyInt());
    }

    @Test
    void Gemini_호출_중_lease가_만료되면_finalization을_완료하지_않는다() {
        when(analyses.findWithin(10L, startedAt, endedAt)).thenReturn(List.of());
        when(finalizations.renewLease(eq(10L), any(), eq(Duration.ofSeconds(90))))
                .thenReturn(true, false);

        service.processRoom(room, 3, Duration.ofSeconds(90));

        verify(audience).process(eq(10L), eq(startedAt), eq(startedAt.plusSeconds(30)), any());
        verify(finalizations, never()).complete(anyLong(), any(), anyInt());
        verify(finalizations, never()).release(anyLong(), any());
    }

    @Test
    void 시작과_종료_시각이_같은_빈_강연은_분석을_호출하지_않고_정상_완료한다() {
        AiAnalysisFinalizationRepository.EndedRoom emptyRoom =
                new AiAnalysisFinalizationRepository.EndedRoom(10L, startedAt, startedAt);
        when(finalizations.claim(eq(emptyRoom), any(), eq(Duration.ofSeconds(90)))).thenReturn(true);

        service.processRoom(emptyRoom, 3, Duration.ofSeconds(90));

        verifyNoInteractions(audience);
        verify(finalizations).complete(eq(10L), any(), eq(0));
        verify(finalizations, never()).release(anyLong(), any());
    }

    @Test
    void 강연_시간_오류가_확정되면_해당_방의_종결을_알린다() {
        var invalid = new AiAnalysisFinalizationRepository.EndedRoom(10L, startedAt, startedAt.minusSeconds(1));
        when(finalizations.claim(eq(invalid), any(), any())).thenReturn(true);
        when(finalizations.markFailed(eq(10L), any(), eq("INVALID_LECTURE_TIME"))).thenReturn(true);

        service.processRoom(invalid, 3, Duration.ofSeconds(90));

        verify(events).publishEvent(new AiAnalysisFinalized(10L));
        verifyNoInteractions(audience);
    }

    private AiAnalysisRepository.Analysis analysis(LocalDateTime start, LocalDateTime end, AiAnalysisStatus status) {
        return new AiAnalysisRepository.Analysis(1L, 10L, start, end, status);
    }

    private AiAnalysisShutdownGate stoppedGate() {
        AiAnalysisShutdownGate gate = new AiAnalysisShutdownGate();
        gate.onContextClosed(new ContextClosedEvent(new StaticApplicationContext()));
        return gate;
    }
}

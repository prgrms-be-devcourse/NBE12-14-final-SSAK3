package com.react.ai.service;

/** 외부 Gemini 호출을 시작하기 전에만 강연방별 예산을 예약한다. */
@FunctionalInterface
public interface AudienceAnalysisCallBudget {
    boolean tryReserve(long roomId);

    static AudienceAnalysisCallBudget unlimited() {
        return ignored -> true;
    }
}

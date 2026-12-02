package com.react.ai.service;

import com.react.ai.config.AudienceAnalysisCallLimitProperties;
import com.react.ai.repository.AiLectureRoomLlmCallBudgetRepository;
import lombok.RequiredArgsConstructor;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

/** 짧은 DB 트랜잭션으로만 호출 예산을 선점하고, Gemini 호출은 트랜잭션 밖에서 수행한다. */
@Service
@RequiredArgsConstructor
public class AudienceAnalysisCallBudgetService implements AudienceAnalysisCallBudget {
    private final AiLectureRoomLlmCallBudgetRepository budgets;
    private final AudienceAnalysisCallLimitProperties properties;

    @Override
    @Transactional
    public boolean tryReserve(long roomId) {
        budgets.ensureRoom(roomId);
        return budgets.reserveOne(roomId, properties.maxCallsPerRoom());
    }
}

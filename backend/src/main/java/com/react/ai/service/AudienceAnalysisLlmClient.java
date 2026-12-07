package com.react.ai.service;

import com.react.ai.dto.AudienceAnalysisInputMessage;
import com.react.ai.dto.AudienceAnalysisLlmResponse;

import java.util.List;

/**
 * 청중 의견 분석 전용 LLM 호출 경계다. 제공자와 모델 선택은 후속 PR에서 구현한다.
 */
@FunctionalInterface
public interface AudienceAnalysisLlmClient {
    AudienceAnalysisLlmResponse analyze(List<AudienceAnalysisInputMessage> messages);

    /** 중복 출처 ID만 교정할 때 같은 입력에 추가 지시를 적용한다. */
    default AudienceAnalysisLlmResponse analyze(List<AudienceAnalysisInputMessage> messages,
                                                boolean correctDuplicateSourceIds) {
        return analyze(messages);
    }

    default String modelName() {
        return null;
    }
}

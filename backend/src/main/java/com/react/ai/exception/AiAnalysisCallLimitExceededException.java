package com.react.ai.exception;

/** 실제 Gemini HTTP 호출 직전 강연방 누적 호출 예산이 소진됐음을 나타낸다. */
public class AiAnalysisCallLimitExceededException extends RuntimeException {
    public static final String ERROR_CODE = "ROOM_LLM_CALL_LIMIT_EXCEEDED";

    public AiAnalysisCallLimitExceededException() {
        super(ERROR_CODE);
    }
}

package com.react.ai.exception;

/** LLM 결과의 안전한 검증 실패 위치를 관측용으로만 구분한다. */
public class AiAnalysisValidationException extends InvalidAiAnalysisResultException {
    private final Stage stage;
    private final Code code;

    public AiAnalysisValidationException(Stage stage, Code code, String message) {
        super(message);
        this.stage = stage;
        this.code = code;
    }

    public AiAnalysisValidationException(Stage stage, Code code, String message, Throwable cause) {
        super(message, cause);
        this.stage = stage;
        this.code = code;
    }

    public Stage stage() {
        return stage;
    }

    public Code code() {
        return code;
    }

    public enum Stage {
        GEMINI_RESPONSE_VALIDATION,
        JSON_PARSING,
        SOURCE_ID_VALIDATION,
        SOURCE_ID_EXPANSION,
        EXPANDED_SOURCE_VALIDATION,
        BATCH_MERGE_VALIDATION
    }

    public enum Code {
        MISSING_RESPONSE_CONTENT_OR_MODEL,
        INVALID_JSON,
        ROOT_NOT_OBJECT,
        ROOT_FIELDS_MISMATCH,
        TOPICS_NOT_ARRAY,
        TOPIC_NOT_OBJECT,
        TOPIC_FIELDS_MISMATCH,
        REQUIRED_TEXT_INVALID,
        TOPIC_NAME_TOO_LONG,
        INVALID_CATEGORY,
        SOURCE_IDS_EMPTY_OR_NOT_ARRAY,
        SOURCE_ID_NOT_POSITIVE_INTEGER,
        SOURCE_ID_DUPLICATE_WITHIN_TOPIC,
        SOURCE_ID_NOT_IN_INPUT,
        SOURCE_ID_DUPLICATED_ACROSS_TOPICS,
        SOURCE_ID_EXPANSION_FAILED,
        BATCH_INDEX_MISMATCH,
        BATCH_MODEL_MISSING,
        BATCH_MODEL_MISMATCH
    }
}

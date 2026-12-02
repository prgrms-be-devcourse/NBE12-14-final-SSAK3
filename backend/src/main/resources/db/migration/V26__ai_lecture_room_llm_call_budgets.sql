CREATE TABLE ai_lecture_room_llm_call_budgets (
    lecture_room_id     BIGINT      NOT NULL,
    reserved_call_count INT         NOT NULL DEFAULT 0,
    created_at          DATETIME    NOT NULL,
    updated_at          DATETIME    NOT NULL,
    PRIMARY KEY (lecture_room_id),
    CONSTRAINT fk_ai_lecture_room_llm_call_budgets_room
        FOREIGN KEY (lecture_room_id) REFERENCES lecture_rooms (id),
    CONSTRAINT chk_ai_lecture_room_llm_call_budgets_non_negative
        CHECK (reserved_call_count >= 0)
) ENGINE = InnoDB DEFAULT CHARSET = utf8mb4 COLLATE = utf8mb4_unicode_ci;

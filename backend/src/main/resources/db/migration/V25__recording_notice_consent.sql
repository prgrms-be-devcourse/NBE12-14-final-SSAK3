ALTER TABLE lecture_participants
    ADD COLUMN recording_notice_version VARCHAR(16) NULL,
    ADD COLUMN recording_notice_accepted_at DATETIME(6) NULL;

ALTER TABLE stt_sessions
    ADD COLUMN recording_notice_version VARCHAR(16) NULL,
    ADD COLUMN recording_notice_accepted_at DATETIME(6) NULL;

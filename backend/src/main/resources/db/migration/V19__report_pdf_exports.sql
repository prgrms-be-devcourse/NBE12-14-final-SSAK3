-- Export timestamps use UTC. Existing lecture/report timestamps use the project storage offset.
CREATE TABLE report_exports (
    id BIGINT NOT NULL AUTO_INCREMENT PRIMARY KEY,
    host_user_id BIGINT NOT NULL,
    request_key CHAR(36) NOT NULL,
    created_at DATETIME(6) NOT NULL,
    expires_at DATETIME(6) NOT NULL,
    UNIQUE KEY uk_report_exports_request (host_user_id, request_key),
    KEY idx_report_exports_history (host_user_id, id),
    CONSTRAINT fk_report_exports_host FOREIGN KEY (host_user_id) REFERENCES users(id)
) ENGINE=InnoDB;

CREATE TABLE report_export_items (
    id BIGINT NOT NULL AUTO_INCREMENT PRIMARY KEY,
    export_id BIGINT NOT NULL,
    report_id BIGINT NOT NULL,
    status VARCHAR(16) NOT NULL DEFAULT 'PENDING',
    attempt BIGINT NOT NULL DEFAULT 0,
    failure_count INT NOT NULL DEFAULT 0,
    dispatch_after DATETIME(6) NOT NULL,
    lease_until DATETIME(6) NULL,
    file_name VARCHAR(128) NULL,
    UNIQUE KEY uk_report_export_items_report (export_id, report_id),
    KEY idx_report_export_items_due (status, dispatch_after),
    CONSTRAINT fk_report_export_items_export FOREIGN KEY (export_id) REFERENCES report_exports(id) ON DELETE CASCADE,
    CONSTRAINT fk_report_export_items_report FOREIGN KEY (report_id) REFERENCES lecture_reports(id)
) ENGINE=InnoDB;

CREATE TABLE report_export_retries (
    export_id BIGINT NOT NULL,
    request_key CHAR(36) NOT NULL,
    PRIMARY KEY (export_id, request_key),
    CONSTRAINT fk_report_export_retries_export FOREIGN KEY (export_id) REFERENCES report_exports(id) ON DELETE CASCADE
) ENGINE=InnoDB;

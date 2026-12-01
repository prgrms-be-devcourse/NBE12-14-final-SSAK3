ALTER TABLE users
    ADD COLUMN email_password_setup_required BOOLEAN NOT NULL DEFAULT FALSE;

CREATE TABLE host_profile_photos (
    user_id BIGINT NOT NULL PRIMARY KEY,
    thumbnail MEDIUMBLOB NOT NULL,
    CONSTRAINT fk_host_profile_photo_user FOREIGN KEY (user_id) REFERENCES users(id) ON DELETE CASCADE
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4;

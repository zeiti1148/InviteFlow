USE invite_p1_dev;

CREATE TABLE IF NOT EXISTS invite_user_mutex (
    app_id BIGINT NOT NULL,
    user_id BIGINT UNSIGNED NOT NULL,
    PRIMARY KEY(app_id,user_id),
    FOREIGN KEY(app_id) REFERENCES invite_app(id),
    FOREIGN KEY(user_id) REFERENCES tb_user(id)
) ENGINE=InnoDB;

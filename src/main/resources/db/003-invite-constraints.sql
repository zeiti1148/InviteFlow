USE invite_p1_dev;

ALTER TABLE invite_claim
    ADD CONSTRAINT fk_claim_app FOREIGN KEY(app_id) REFERENCES invite_app(id),
    ADD CONSTRAINT ck_claim_state CHECK(status IN ('PENDING','ISSUED','RETRYABLE') AND reservation_state IN ('RESERVED','ACTIVE','RELEASED') AND attempt>0);

ALTER TABLE issue_batch
    ADD CONSTRAINT ck_batch_state CHECK(status IN ('DRAFT','PUBLISHED'));

ALTER TABLE app_slot
    ADD CONSTRAINT fk_slot_app FOREIGN KEY(app_id) REFERENCES invite_app(id),
    ADD CONSTRAINT fk_slot_user FOREIGN KEY(user_id) REFERENCES tb_user(id),
    ADD CONSTRAINT ck_slot_state CHECK(status IN ('RESERVED','ACTIVE'));

ALTER TABLE personal_code
    ADD CONSTRAINT ck_code_state CHECK(status IN ('UNUSED','ACTIVATED','EXPIRED'));

ALTER TABLE user_app_qualification
    ADD CONSTRAINT fk_qualification_app FOREIGN KEY(app_id) REFERENCES invite_app(id),
    ADD CONSTRAINT fk_qualification_user FOREIGN KEY(user_id) REFERENCES tb_user(id);

ALTER TABLE invite_outbox
    ADD CONSTRAINT ck_outbox_state CHECK(status IN ('NEW','SENT'));

USE invite_p1_dev;

ALTER TABLE invite_outbox
    ADD lease_token VARCHAR(36),
    ADD last_error VARCHAR(200);

ALTER TABLE invite_claim
    DROP CHECK ck_claim_state,
    ADD CONSTRAINT ck_claim_state CHECK(status IN ('PENDING','ISSUED','RETRYABLE','TERMINATED') AND reservation_state IN ('RESERVED','ACTIVE','RELEASED') AND attempt>0);

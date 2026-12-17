package com.hmdp.service;

import com.hmdp.mapper.InviteStore;

import org.springframework.stereotype.Component;

import javax.annotation.Resource;

/** Each attempt owns a random token. Expiry never grants a stale callback update authority. */
@Component
public class OutboxLeaseStore {
    public static final String CLAIM =
            "UPDATE invite_outbox SET lease_token=?,lease_until=TIMESTAMPADD(SECOND,30,UTC_TIMESTAMP(6)) WHERE id=? AND status='NEW' AND (next_retry_at IS NULL OR next_retry_at<=UTC_TIMESTAMP(6)) AND (lease_until IS NULL OR lease_until<UTC_TIMESTAMP(6))";
    public static final String SENT =
            "UPDATE invite_outbox SET status='SENT',lease_token=NULL,lease_until=NULL,last_error=NULL WHERE id=? AND lease_token=?";
    public static final String FAILED =
            "UPDATE invite_outbox SET retry_count=retry_count+1,last_error=?,next_retry_at=TIMESTAMPADD(SECOND,5,UTC_TIMESTAMP(6)),lease_token=NULL,lease_until=NULL WHERE id=? AND lease_token=?";
    @Resource
    private InviteStore store;

    public int claim(String token, String id) {
        return store.jdbc().update(CLAIM, token, id);
    }

    public int sent(String id, String token) {
        return store.jdbc().update(SENT, id, token);
    }

    public int failed(String error, String id, String token) {
        return store.jdbc().update(FAILED, error, id, token);
    }
}

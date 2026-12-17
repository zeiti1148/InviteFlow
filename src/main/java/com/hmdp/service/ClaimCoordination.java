package com.hmdp.service;

import com.hmdp.mapper.InviteStore;

import org.springframework.stereotype.Component;

import javax.annotation.Resource;

/** Shared application fence excludes recovery; persistent user row serializes first occupancy too. */
@Component
public class ClaimCoordination {
    @Resource
    private InviteStore store;

    public void lock(long app, long user) {
        store.jdbc()
                .queryForObject("SELECT id FROM invite_app WHERE id=? FOR SHARE", Long.class, app);
        store.jdbc()
                .update(
                        "INSERT INTO invite_user_mutex(app_id,user_id) VALUES (?,?) ON DUPLICATE KEY UPDATE user_id=VALUES(user_id)",
                        app,
                        user);
    }
}

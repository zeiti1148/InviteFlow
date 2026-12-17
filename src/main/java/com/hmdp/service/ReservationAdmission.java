package com.hmdp.service;

import com.hmdp.entity.IssueBatch;
import com.hmdp.mapper.InviteStore;
import com.hmdp.utils.InviteRedisKeys;

import org.springframework.http.HttpStatus;
import org.springframework.stereotype.Service;
import org.springframework.web.server.ResponseStatusException;

import java.util.Arrays;
import java.util.List;
import java.util.Map;

@Service
public class ReservationAdmission {
    private final InviteStore store;
    private final ReservationScripts scripts;

    public ReservationAdmission(InviteStore store, ReservationScripts scripts) {
        this.store = store;
        this.scripts = scripts;
    }

    // The caller retains all coordination locks until its transaction commits or rolls back.
    public void reserve(
            IssueBatch batch,
            long user,
            String token,
            java.util.concurrent.atomic.AtomicInteger checks) {
        int available = batch.getTotal() - batch.getReserved() - batch.getActivated();
        List<Map<String, Object>> slots =
                store.jdbc()
                        .queryForList(
                                "SELECT c.reservation_id,c.reservation_state,s.status FROM app_slot s "
                                        + "JOIN invite_claim c ON c.id=s.claim_id WHERE s.app_id=? AND s.user_id=?",
                                batch.getAppId(),
                                user);
        String expectedSlot = "";
        if (!slots.isEmpty()) {
            Map<String, Object> slot = slots.get(0);
            expectedSlot = (String) slot.get("reservation_id");
            if (!slot.get("status").equals(slot.get("reservation_state"))
                    || !Arrays.asList("RESERVED", "ACTIVE").contains(slot.get("status")))
                throw unavailable();
        }
        boolean qualified =
                store.jdbc()
                                .queryForObject(
                                        "SELECT COUNT(*) FROM user_app_qualification WHERE app_id=? AND user_id=?",
                                        Integer.class,
                                        batch.getAppId(),
                                        user)
                        > 0;
        if (available < 0
                || (qualified
                        && (slots.isEmpty() || !"ACTIVE".equals(slots.get(0).get("status"))))) {
            throw unavailable();
        }
        List<String> keys =
                Arrays.asList(
                        InviteRedisKeys.stock(batch.getAppId(), batch.getId()),
                        InviteRedisKeys.slot(batch.getAppId(), user));
        while (checks.get() < 2) {
            checks.incrementAndGet();
            ReservationScripts.Result result = scripts.check(keys, token);
            if (result.getStatus().equals("INVALID_TYPE")
                    || result.getStatus().equals("INVALID_INPUT")) throw unavailable();
            boolean matches =
                    result.getStockBefore().equals(Integer.toString(available))
                            && result.getSlotBefore().equals(expectedSlot);
            if (matches) {
                if ("OCCUPIED".equals(result.getStatus()) && !expectedSlot.isEmpty()) {
                    throw new ResponseStatusException(HttpStatus.CONFLICT, "已占用该应用名额");
                }
                if ("SOLD_OUT".equals(result.getStatus())
                        && available == 0
                        && expectedSlot.isEmpty()) {
                    throw new ResponseStatusException(HttpStatus.CONFLICT, "名额不足");
                }
                if ("RESERVED".equals(result.getStatus())
                        && expectedSlot.isEmpty()
                        && available > 0
                        && result.getStockAfter().equals(Integer.toString(available - 1))
                        && result.getSlotAfter().equals(token)) return;
            }
            scripts.calibrate(keys, available, expectedSlot, result);
            // Cleanup on the last attempt never starts another admission cycle.
            if (checks.get() == 2) throw unavailable();
        }
        throw unavailable();
    }

    private static ResponseStatusException unavailable() {
        return new ResponseStatusException(HttpStatus.SERVICE_UNAVAILABLE, "名额状态暂不可确认，请重试");
    }
}

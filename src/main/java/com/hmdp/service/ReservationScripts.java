package com.hmdp.service;

import lombok.Value;

import org.springframework.core.io.ClassPathResource;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.data.redis.core.script.DefaultRedisScript;
import org.springframework.http.HttpStatus;
import org.springframework.stereotype.Component;
import org.springframework.web.server.ResponseStatusException;

import java.util.List;

@Component
public class ReservationScripts {
    private final StringRedisTemplate redis;
    private final DefaultRedisScript<List> reserve = new DefaultRedisScript<>();
    private final DefaultRedisScript<Long> calibrate = new DefaultRedisScript<>();

    public ReservationScripts(StringRedisTemplate redis) {
        this.redis = redis;
        reserve.setLocation(new ClassPathResource("invite-reserve.lua"));
        reserve.setResultType(List.class);
        calibrate.setLocation(new ClassPathResource("invite-calibrate.lua"));
        calibrate.setResultType(Long.class);
    }

    public Result check(List<String> keys, String token) {
        List<?> values = redis.execute(reserve, keys, token);
        if (values == null || values.size() != 5) throw unavailable();
        String status = (String) values.get(0);
        if (!java.util.Arrays.asList(
                        "RESERVED",
                        "OCCUPIED",
                        "SOLD_OUT",
                        "NEED_REPAIR",
                        "INVALID_TYPE",
                        "INVALID_INPUT")
                .contains(status)) throw unavailable();
        return new Result(
                status,
                (String) values.get(1),
                (String) values.get(2),
                (String) values.get(3),
                (String) values.get(4));
    }

    public void calibrate(List<String> keys, int available, String slot, Result observed) {
        if (!Long.valueOf(1)
                .equals(
                        redis.execute(
                                calibrate,
                                keys,
                                Integer.toString(available),
                                slot,
                                observed.stockAfter,
                                observed.slotAfter))) throw unavailable();
    }

    private static ResponseStatusException unavailable() {
        return new ResponseStatusException(HttpStatus.SERVICE_UNAVAILABLE, "Redis名额状态暂不可确认");
    }

    @Value
    public static class Result {
        String status;
        String stockBefore;
        String slotBefore;
        String stockAfter;
        String slotAfter;
    }
}

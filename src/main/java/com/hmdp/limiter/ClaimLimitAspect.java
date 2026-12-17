package com.hmdp.limiter;

import com.hmdp.utils.UserHolder;

import org.aspectj.lang.JoinPoint;
import org.aspectj.lang.annotation.Aspect;
import org.aspectj.lang.annotation.Before;
import org.springframework.core.io.ClassPathResource;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.data.redis.core.script.DefaultRedisScript;
import org.springframework.http.HttpStatus;
import org.springframework.stereotype.Component;
import org.springframework.web.context.request.RequestContextHolder;
import org.springframework.web.context.request.ServletRequestAttributes;
import org.springframework.web.server.ResponseStatusException;

import java.util.*;
import java.util.concurrent.atomic.AtomicLong;

@Aspect
@Component
public class ClaimLimitAspect {
    private final StringRedisTemplate redis;
    private final LimitPolicies policies;
    private final String instance = UUID.randomUUID().toString();
    private final AtomicLong sequence = new AtomicLong();
    private final DefaultRedisScript<Long> script;

    public ClaimLimitAspect(StringRedisTemplate redis, LimitPolicies policies) {
        this.redis = redis;
        this.policies = policies;
        script = new DefaultRedisScript<>();
        script.setLocation(new ClassPathResource("claim-limit.lua"));
        script.setResultType(Long.class);
    }

    @Before("@annotation(limit)")
    public void check(JoinPoint point, SlidingLimit limit) {
        LimitPolicies.Policy policy = policies.require(limit.policy());
        if (!policy.isEnabled()) {
            return;
        }
        if (UserHolder.getUser() == null) {
            throw new ResponseStatusException(HttpStatus.UNAUTHORIZED);
        }

        String totalKey = "total";
        if ("resource".equals(policy.getScope())) {
            int index = limit.resourceParameter();
            if (index < 0 || index >= point.getArgs().length || point.getArgs()[index] == null) {
                throw new IllegalArgumentException("Missing rate limit resource parameter");
            }
            totalKey += ":resource:" + point.getArgs()[index];
        }

        String prefix = "invite:p1:{limit}:" + limit.policy() + ":";
        String address =
                ((ServletRequestAttributes) RequestContextHolder.currentRequestAttributes())
                        .getRequest()
                        .getRemoteAddr();
        List<String> keys =
                Arrays.asList(
                        prefix + totalKey,
                        prefix + "user:" + UserHolder.getUser().getId(),
                        prefix + "ip:" + address);

        Long result =
                redis.execute(
                        script,
                        keys,
                        Long.toString(policy.getWindowMs()),
                        instance + ":" + sequence.incrementAndGet(),
                        Long.toString(policy.getTotal()),
                        Long.toString(policy.getUser()),
                        Long.toString(policy.getIp()));

        if (result == null || result < 0 || result > 3) {
            throw new IllegalStateException("Invalid limiter result");
        }
        if (result != 0) {
            throw new ResponseStatusException(HttpStatus.TOO_MANY_REQUESTS, "请求频率超限，维度=" + result);
        }
    }
}

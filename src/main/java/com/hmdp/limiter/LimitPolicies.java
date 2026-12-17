package com.hmdp.limiter;

import lombok.Data;

import org.springframework.boot.context.properties.ConfigurationProperties;
import org.springframework.core.env.Environment;
import org.springframework.stereotype.Component;

import java.util.*;

import javax.annotation.PostConstruct;

@Component
@ConfigurationProperties("invite.rate")
@Data
public class LimitPolicies {
    private Map<String, Policy> policies = new HashMap<>();
    private final Environment environment;

    public LimitPolicies(Environment environment) {
        this.environment = environment;
        Policy display = new Policy();
        display.setTotal(100);
        display.setUser(12);
        display.setIp(30);
        policies.put("display", display);
    }

    @PostConstruct
    public void validate() {
        if (policies.containsKey("claim"))
            throw new IllegalArgumentException("Configure claim through invite.limit");
        Policy claim = new Policy();
        claim.setEnabled(environment.getProperty("invite.limit.enabled", Boolean.class, true));
        claim.setWindowMs(environment.getProperty("invite.limit.window-ms", Long.class, 1000L));
        claim.setTotal(environment.getProperty("invite.limit.total", Long.class, 10000L));
        claim.setUser(environment.getProperty("invite.limit.user", Long.class, 100L));
        claim.setIp(environment.getProperty("invite.limit.ip", Long.class, 10000L));
        String scope = environment.getProperty("invite.limit.scope", "batch");
        if (!Arrays.asList("batch", "interface").contains(scope))
            throw new IllegalArgumentException("Invalid claim scope");
        claim.setScope("batch".equals(scope) ? "resource" : "policy");
        policies.put("claim", claim);
        policies.forEach(
                (name, p) -> {
                    if (!name.matches("[a-z][a-z0-9-]*")
                            || p == null
                            || p.windowMs <= 0
                            || p.total < 0
                            || p.user < 0
                            || p.ip < 0
                            || !Arrays.asList("resource", "policy").contains(p.scope)) {
                        throw new IllegalArgumentException("Invalid limit policy " + name);
                    }
                });
        if (!"policy".equals(require("display").scope))
            throw new IllegalArgumentException("Display quota must be shared");
    }

    public Policy require(String name) {
        Policy policy = policies.get(name);
        if (policy == null) throw new IllegalArgumentException("Unknown limit policy " + name);
        return policy;
    }

    @Data
    public static class Policy {
        private boolean enabled = true;
        private long windowMs = 1000;
        private long total;
        private long user;
        private long ip;
        private String scope = "policy";
    }
}

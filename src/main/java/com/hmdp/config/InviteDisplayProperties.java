package com.hmdp.config;

import lombok.Data;
import org.springframework.boot.context.properties.ConfigurationProperties;
import org.springframework.stereotype.Component;

import javax.annotation.PostConstruct;

@Data
@Component
@ConfigurationProperties("invite.display")
public class InviteDisplayProperties {
    private boolean enabled;
    private long localMs = 2000;
    private int localSize = 2048;
    private long softMs = 30000;
    private long hardMs = 120000;
    private long missingMs = 5000;
    private long lockMs = 3000;
    private long retryMs = 500;
    private long coldWaitMs = 250;
    private long loadWaitMs = 1000;
    private int workers = 2;
    private int queueSize = 8;
    private long redisTimeoutMs = 150;

    @PostConstruct
    public void validate() {
        if (localMs <= 0 || localSize <= 0 || softMs <= 0 || hardMs <= softMs || missingMs <= 0
                || lockMs <= loadWaitMs || retryMs <= 0 || retryMs >= lockMs || coldWaitMs <= 0
                || loadWaitMs <= 0 || workers <= 0 || queueSize <= 0 || redisTimeoutMs <= 0) {
            throw new IllegalArgumentException("Invalid display cache configuration");
        }
    }
}

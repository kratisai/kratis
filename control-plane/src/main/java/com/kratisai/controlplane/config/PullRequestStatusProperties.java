package com.kratisai.controlplane.config;

import jakarta.validation.constraints.AssertTrue;
import jakarta.validation.constraints.Min;
import jakarta.validation.constraints.NotNull;
import java.time.Duration;
import org.springframework.boot.context.properties.ConfigurationProperties;
import org.springframework.stereotype.Component;
import org.springframework.validation.annotation.Validated;

@Component
@Validated
@ConfigurationProperties(prefix = "kratis.pull-request-status")
public class PullRequestStatusProperties {

    @NotNull
    private Duration maxExecutionAge = Duration.ofDays(14);

    @NotNull
    private Duration pollInterval = Duration.ofSeconds(60);

    @Min(1)
    private int maxAutoSteerAttempts = 3;

    private boolean enabled = true;

    @AssertTrue(message = "kratis.pull-request-status.max-execution-age must be positive")
    public boolean isMaxExecutionAgePositive() {
        return maxExecutionAge == null || !maxExecutionAge.isNegative() && !maxExecutionAge.isZero();
    }

    @AssertTrue(message = "kratis.pull-request-status.poll-interval must be positive")
    public boolean isPollIntervalPositive() {
        return pollInterval == null || !pollInterval.isNegative() && !pollInterval.isZero();
    }

    public boolean isEnabled() {
        return enabled;
    }

    public void setEnabled(boolean enabled) {
        this.enabled = enabled;
    }

    public Duration getMaxExecutionAge() {
        return maxExecutionAge;
    }

    public void setMaxExecutionAge(Duration maxExecutionAge) {
        this.maxExecutionAge = maxExecutionAge;
    }

    public Duration getPollInterval() {
        return pollInterval;
    }

    public int getMaxAutoSteerAttempts() {
        return maxAutoSteerAttempts;
    }

    public void setMaxAutoSteerAttempts(int maxAutoSteerAttempts) {
        this.maxAutoSteerAttempts = maxAutoSteerAttempts;
    }

    public void setPollInterval(Duration pollInterval) {
        this.pollInterval = pollInterval;
    }
}

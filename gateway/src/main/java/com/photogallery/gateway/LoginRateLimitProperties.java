package com.photogallery.gateway;

import java.time.Duration;
import org.springframework.boot.context.properties.ConfigurationProperties;

/** Token bucket per client IP: {@code capacity} login attempts, fully refilled every {@code refillPeriod}. */
@ConfigurationProperties(prefix = "app.login-rate-limit")
public record LoginRateLimitProperties(int capacity, Duration refillPeriod) {}

package com.photogallery.notification;

import java.time.Duration;
import org.springframework.boot.context.properties.ConfigurationProperties;

/** Bounded blocking retry before an album.ready record is dead-lettered to album.ready.DLT. */
@ConfigurationProperties(prefix = "app.retry")
public record RetryProperties(int maxRetries, Duration initialInterval, double multiplier, Duration maxInterval,
                              Duration dltSendTimeout) {}

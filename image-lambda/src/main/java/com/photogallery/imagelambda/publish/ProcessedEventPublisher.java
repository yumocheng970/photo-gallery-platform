package com.photogallery.imagelambda.publish;

import com.photogallery.events.PhotoProcessedEvent;

/**
 * The transport seam between image code and the event bus. Image processing never knows how events travel.
 *
 * <p>Contract for every implementation: {@link #publish} returns only after the transport has durably accepted the
 * event (for Kafka in Phase 3: broker ack with {@code acks=all}); otherwise it throws. The caller treats a throw as
 * a transient failure and lets Lambda retry, which republishes the same stable {@code eventId}.
 *
 * <p>Phase 2 ships only {@link LoggingProcessedEventPublisher}, a local placeholder. It is NOT a Kafka integration.
 */
public interface ProcessedEventPublisher {

    void publish(PhotoProcessedEvent event);
}

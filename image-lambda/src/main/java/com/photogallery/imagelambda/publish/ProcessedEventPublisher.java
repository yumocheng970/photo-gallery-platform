package com.photogallery.imagelambda.publish;

import com.photogallery.events.PhotoProcessedEvent;
import com.photogallery.events.PhotoRejectedEvent;

/**
 * The transport seam between image code and the event bus. Image processing never knows how events travel, so the
 * cloud transport can be swapped (e.g. a documented SQS bridge) without touching image code.
 *
 * <p>Contract for every implementation: each method returns only after the transport durably accepted the event
 * (Kafka: broker ack with {@code acks=all}); otherwise it throws. The caller treats a throw as a transient failure
 * and lets Lambda retry the event, which republishes the same stable {@code eventId}.
 */
public interface ProcessedEventPublisher {

    /** {@code photo.processed}: only after both processed objects were written. */
    void publish(PhotoProcessedEvent event);

    /** {@code photo.rejected}: permanent rejection of an identifiable upload. */
    void publish(PhotoRejectedEvent event);
}

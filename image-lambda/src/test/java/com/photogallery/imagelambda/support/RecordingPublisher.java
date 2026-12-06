package com.photogallery.imagelambda.support;

import com.photogallery.events.PhotoProcessedEvent;
import com.photogallery.events.PhotoRejectedEvent;
import com.photogallery.imagelambda.publish.ProcessedEventPublisher;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;

/** Records published events into the shared op log; can fail the next N publishes for a photo (e.g. broker down). */
public class RecordingPublisher implements ProcessedEventPublisher {

    private final List<String> ops;
    private final List<PhotoProcessedEvent> published = new ArrayList<>();
    private final List<PhotoRejectedEvent> rejected = new ArrayList<>();
    private final Map<UUID, Integer> failuresRemaining = new HashMap<>();

    public RecordingPublisher(List<String> ops) {
        this.ops = ops;
    }

    public void failPublishes(UUID photoId, int times) {
        failuresRemaining.put(photoId, times);
    }

    public List<PhotoProcessedEvent> published() {
        return published;
    }

    public List<PhotoRejectedEvent> rejected() {
        return rejected;
    }

    @Override
    public void publish(PhotoProcessedEvent event) {
        int remaining = failuresRemaining.getOrDefault(event.photoId(), 0);
        if (remaining > 0) {
            failuresRemaining.put(event.photoId(), remaining - 1);
            ops.add("publish-FAILED " + event.photoId());
            throw new IllegalStateException("Injected publish failure (no broker ack) for " + event.photoId());
        }
        ops.add("publish " + event.photoId());
        published.add(event);
    }

    @Override
    public void publish(PhotoRejectedEvent event) {
        int remaining = failuresRemaining.getOrDefault(event.photoId(), 0);
        if (remaining > 0) {
            failuresRemaining.put(event.photoId(), remaining - 1);
            ops.add("publish-rejected-FAILED " + event.photoId());
            throw new IllegalStateException("Injected publish failure (no broker ack) for " + event.photoId());
        }
        ops.add("publish-rejected " + event.photoId() + " " + event.reason());
        rejected.add(event);
    }
}

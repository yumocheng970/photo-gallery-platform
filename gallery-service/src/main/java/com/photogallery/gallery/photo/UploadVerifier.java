package com.photogallery.gallery.photo;

import com.photogallery.gallery.storage.ObjectStore;
import com.photogallery.gallery.storage.StoredObject;
import java.util.Optional;
import org.springframework.stereotype.Component;

/**
 * Checks an original with S3 HeadObject. NETWORK CALL: never invoke while holding a DB lock.
 * Confirms the object exists with the declared size and type; it does NOT prove the bytes are a valid image.
 */
@Component
public class UploadVerifier {

    private final ObjectStore store;

    public UploadVerifier(ObjectStore store) {
        this.store = store;
    }

    /** @return empty if the object is fine, otherwise a reason it is not */
    public Optional<String> verify(Photo photo) {
        Optional<StoredObject> obj = store.head(photo.getOriginalKey());
        if (obj.isEmpty()) {
            return Optional.of("OBJECT_NOT_UPLOADED");
        }
        StoredObject o = obj.get();
        if (o.sizeBytes() != photo.getDeclaredSizeBytes()) {
            return Optional.of("SIZE_MISMATCH");
        }
        if (o.contentType() == null || !o.contentType().equalsIgnoreCase(photo.getDeclaredContentType())) {
            return Optional.of("CONTENT_TYPE_MISMATCH");
        }
        return Optional.empty();
    }
}

package com.photogallery.gallery.photo;

import com.photogallery.gallery.config.AppProperties;
import com.photogallery.gallery.error.BadRequestException;
import java.util.Locale;
import java.util.Set;
import java.util.stream.Collectors;
import org.springframework.stereotype.Component;

/** Declared-metadata checks before anything is signed. Not a substitute for decoding the bytes later. */
@Component
public class UploadPolicy {

    private final long maxSizeBytes;
    private final Set<String> allowedContentTypes;

    public UploadPolicy(AppProperties props) {
        this.maxSizeBytes = props.upload().maxSizeBytes();
        this.allowedContentTypes = props.upload().allowedContentTypes().stream()
                .map(t -> t.toLowerCase(Locale.ROOT))
                .collect(Collectors.toUnmodifiableSet());
    }

    /** @return the normalized content type that will be signed into the PUT */
    public String validate(UploadRequest request) {
        String contentType = request.contentType().strip().toLowerCase(Locale.ROOT);
        if (!allowedContentTypes.contains(contentType)) {
            throw new BadRequestException("UNSUPPORTED_CONTENT_TYPE", "Allowed content types: " + allowedContentTypes);
        }
        if (request.sizeBytes() <= 0 || request.sizeBytes() > maxSizeBytes) {
            throw new BadRequestException("FILE_TOO_LARGE", "File size must be between 1 and " + maxSizeBytes + " bytes");
        }
        return contentType;
    }
}

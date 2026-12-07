package com.photogallery.gallery.storage;

import com.photogallery.gallery.config.AppProperties;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import org.springframework.stereotype.Component;
import software.amazon.awssdk.services.s3.S3Client;
import software.amazon.awssdk.services.s3.model.GetObjectRequest;
import software.amazon.awssdk.services.s3.model.HeadObjectRequest;
import software.amazon.awssdk.services.s3.model.HeadObjectResponse;
import software.amazon.awssdk.services.s3.model.NoSuchKeyException;
import software.amazon.awssdk.services.s3.model.PutObjectRequest;
import software.amazon.awssdk.services.s3.model.S3Exception;
import software.amazon.awssdk.services.s3.presigner.S3Presigner;
import software.amazon.awssdk.services.s3.presigner.model.PresignedPutObjectRequest;

@Component
public class S3ObjectStore implements ObjectStore {

    private final S3Client s3;
    private final S3Presigner presigner;
    private final AppProperties.S3 props;

    public S3ObjectStore(S3Client s3, S3Presigner presigner, AppProperties props) {
        this.s3 = s3;
        this.presigner = presigner;
        this.props = props.s3();
    }

    @Override
    public PresignedUpload presignUpload(String key, String contentType, long contentLength) {
        PutObjectRequest put = PutObjectRequest.builder()
                .bucket(props.bucket())
                .key(key)
                .contentType(contentType)
                .contentLength(contentLength)
                // Conditional write: S3 rejects the PUT with 412 if the key already exists, so a leaked
                // URL cannot overwrite an uploaded original. Because it is signed, the client cannot drop it.
                .ifNoneMatch("*")
                .build();
        PresignedPutObjectRequest presigned = presigner.presignPutObject(b -> b
                .signatureDuration(props.presignPutTtl())
                .putObjectRequest(put));

        Map<String, String> headers = new LinkedHashMap<>();
        for (Map.Entry<String, List<String>> h : presigned.signedHeaders().entrySet()) {
            if (!h.getKey().equalsIgnoreCase("host")) {
                headers.put(h.getKey(), String.join(",", h.getValue()));
            }
        }
        return new PresignedUpload("PUT", presigned.url().toString(), headers, presigned.expiration());
    }

    @Override
    public String presignDownload(String key) {
        GetObjectRequest get = GetObjectRequest.builder().bucket(props.bucket()).key(key).build();
        return presigner.presignGetObject(b -> b.signatureDuration(props.presignGetTtl()).getObjectRequest(get))
                .url()
                .toString();
    }

    @Override
    public Optional<StoredObject> head(String key) {
        try {
            HeadObjectResponse r = s3.headObject(HeadObjectRequest.builder().bucket(props.bucket()).key(key).build());
            return Optional.of(new StoredObject(r.contentLength(), r.contentType()));
        } catch (NoSuchKeyException e) {
            return Optional.empty();
        } catch (S3Exception e) {
            if (e.statusCode() == 404) {
                return Optional.empty();
            }
            if (e.statusCode() == 403) {
                // Real S3 answers 403 (not 404) for a MISSING key when the caller lacks s3:ListBucket, so "not
                // uploaded yet" and "no permission" look the same. Never guess: fail loudly with the likely fix.
                // LocalStack (no IAM) always answers 404, so this only shows up on AWS.
                throw new ObjectStoreAccessDeniedException(key, e);
            }
            throw e;
        }
    }

    @Override
    public void delete(String key) {
        s3.deleteObject(b -> b.bucket(props.bucket()).key(key));
    }
}

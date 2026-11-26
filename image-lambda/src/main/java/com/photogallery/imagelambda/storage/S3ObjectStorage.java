package com.photogallery.imagelambda.storage;

import com.photogallery.imagelambda.key.ProcessedKeys;
import java.io.IOException;
import java.io.UncheckedIOException;
import java.util.Optional;
import software.amazon.awssdk.core.ResponseInputStream;
import software.amazon.awssdk.core.sync.RequestBody;
import software.amazon.awssdk.services.s3.S3Client;
import software.amazon.awssdk.services.s3.model.GetObjectResponse;
import software.amazon.awssdk.services.s3.model.NoSuchKeyException;
import software.amazon.awssdk.services.s3.model.S3Exception;

public class S3ObjectStorage implements ObjectStorage {

    private final S3Client s3;
    private final String bucket;

    public S3ObjectStorage(S3Client s3, String bucket) {
        this.s3 = s3;
        this.bucket = bucket;
    }

    @Override
    public Optional<Long> sizeOf(String key) {
        try {
            return Optional.of(s3.headObject(b -> b.bucket(bucket).key(key)).contentLength());
        } catch (NoSuchKeyException e) {
            return Optional.empty();
        } catch (S3Exception e) {
            if (e.statusCode() == 404) { // HeadObject has no body, so a miss is often a bare 404
                return Optional.empty();
            }
            throw e;
        }
    }

    @Override
    public Optional<byte[]> readAtMost(String key, long limit) {
        if (limit >= Integer.MAX_VALUE) {
            throw new IllegalArgumentException("limit too large for an in-memory read: " + limit);
        }
        ResponseInputStream<GetObjectResponse> in;
        try {
            in = s3.getObject(b -> b.bucket(bucket).key(key));
        } catch (NoSuchKeyException e) {
            return Optional.empty();
        }
        try (in) {
            byte[] bytes = in.readNBytes((int) limit + 1);
            if (bytes.length > limit) {
                in.abort(); // don't drain the rest of an oversized body just to close the connection politely
            }
            return Optional.of(bytes);
        } catch (IOException e) {
            throw new UncheckedIOException("Reading s3://" + bucket + "/" + key + " failed", e);
        }
    }

    @Override
    public void putJpeg(String key, byte[] bytes) {
        ProcessedKeys.requireProcessedPrefix(key); // last line of defence: never write outside processed/
        s3.putObject(b -> b.bucket(bucket).key(key).contentType("image/jpeg"), RequestBody.fromBytes(bytes));
    }
}

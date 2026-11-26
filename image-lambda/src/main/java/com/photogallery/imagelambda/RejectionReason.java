package com.photogallery.imagelambda;

/**
 * Permanent rejection reasons: retrying the same object can never succeed, so the record is logged and acknowledged
 * instead of thrown back to Lambda for retry. Codes appear verbatim in the structured {@code photo.rejected} log.
 *
 * <p>Consequence (documented MVP limitation): no {@code photo.processed} event is sent, so the photo never reaches
 * PROCESSED and a finalized album containing it stays FINALIZING until a recovery path is implemented.
 */
public enum RejectionReason {
    /** Event bucket is not the configured bucket. */
    WRONG_BUCKET,
    /** Key is not exactly originals/{albumId}/{photoId}/{uploadId}/source. */
    NOT_AN_ORIGINALS_KEY,
    /** HeadObject/GetObject found no object (e.g. the pending photo was deleted after the event fired). */
    OBJECT_MISSING,
    /** Object exceeds the byte limit (checked by HeadObject AND while reading). */
    OBJECT_TOO_LARGE,
    /** Bytes are not a JPEG or PNG, whatever the declared Content-Type says. */
    UNSUPPORTED_FORMAT,
    /**
     * JPEG with 4 colour components (CMYK or Adobe YCCK), detected from the frame header before decoding. The JDK can
     * decode these, but its colour conversion is approximate, so they are rejected rather than shown with wrong colours.
     */
    UNSUPPORTED_COLOR_SPACE,
    /** Width or height above the per-side limit (read from the header, before decoding). */
    DIMENSIONS_TOO_LARGE,
    /** width * height above the pixel limit (read from the header, before decoding). */
    PIXEL_LIMIT_EXCEEDED,
    /** Header or pixel data is corrupt or truncated, the decoder warned, or the decoder cannot handle the encoding. */
    DECODE_FAILED
}

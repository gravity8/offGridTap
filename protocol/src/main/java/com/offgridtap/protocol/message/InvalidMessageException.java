package com.offgridtap.protocol.message;

/** Bytes that are not a valid OffGridTap message: bad CBOR, wrong shape, or a non-canonical signature. */
public final class InvalidMessageException extends Exception {
    public InvalidMessageException(String message) {
        super(message);
    }

    public InvalidMessageException(String message, Throwable cause) {
        super(message, cause);
    }
}

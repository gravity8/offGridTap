package com.offgridtap.protocol.cbor;

/** Input is not valid OffGridTap CBOR: malformed, non-canonical, or outside the allowed subset. */
public final class CborException extends Exception {
    public CborException(String message) {
        super(message);
    }
}

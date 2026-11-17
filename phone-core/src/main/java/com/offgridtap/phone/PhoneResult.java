package com.offgridtap.phone;

import com.offgridtap.protocol.verify.Reason;

/**
 * Outcome of a phone operation: a value, or why it failed. Failures carry a stable code
 * ({@link Error}) and, when a protocol check declined, its {@link Reason}. SDKs surface these
 * codes to partners and telemetry instead of logging message contents.
 */
public final class PhoneResult<T> {

    public enum Error {
        /** A protocol check declined; see {@link #reason()}. */
        DECLINED,
        NO_BATCH,
        BATCH_ALREADY_OPEN,
        /** A key was consumed without a stored entry (crash mid-sign); offline use stops, timed release. */
        BATCH_BROKEN,
        BATCH_CLOSED,
        NO_REQUEST,
        NOTHING_TO_UPLOAD,
        KEY_STORE,
        STORAGE,
        NETWORK,
        PLATFORM_MISMATCH
    }

    private final T value;
    private final Error error;
    private final Reason reason;

    private PhoneResult(T value, Error error, Reason reason) {
        this.value = value;
        this.error = error;
        this.reason = reason;
    }

    public static <T> PhoneResult<T> ok(T value) {
        return new PhoneResult<>(value, null, null);
    }

    public static <T> PhoneResult<T> failed(Error error) {
        return new PhoneResult<>(null, error, null);
    }

    public static <T> PhoneResult<T> declined(Reason reason) {
        return new PhoneResult<>(null, Error.DECLINED, reason);
    }

    public boolean isOk() {
        return error == null;
    }

    public T value() {
        if (error != null) {
            throw new IllegalStateException("failed: " + this);
        }
        return value;
    }

    public Error error() {
        return error;
    }

    /** Set only when {@link #error()} is {@link Error#DECLINED}. */
    public Reason reason() {
        return reason;
    }

    @Override
    public String toString() {
        if (error == null) {
            return "ok";
        }
        return reason == null ? error.name() : error.name() + " " + reason.name();
    }
}

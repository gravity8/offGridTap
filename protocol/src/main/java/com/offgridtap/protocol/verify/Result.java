package com.offgridtap.protocol.verify;

/** Either a value or the reason it was declined. Never both. */
public final class Result<T> {

    private final T value;
    private final Reason reason;

    private Result(T value, Reason reason) {
        this.value = value;
        this.reason = reason;
    }

    public static <T> Result<T> ok(T value) {
        if (value == null) {
            throw new IllegalArgumentException("ok value must not be null");
        }
        return new Result<>(value, null);
    }

    public static <T> Result<T> declined(Reason reason) {
        if (reason == null) {
            throw new IllegalArgumentException("reason must not be null");
        }
        return new Result<>(null, reason);
    }

    public boolean isOk() {
        return reason == null;
    }

    /** The value; throws if declined. */
    public T value() {
        if (reason != null) {
            throw new IllegalStateException("declined: " + reason);
        }
        return value;
    }

    /** The decline reason, or null if ok. */
    public Reason reason() {
        return reason;
    }

    @Override
    public String toString() {
        return reason == null ? "ok" : "declined: " + reason;
    }
}

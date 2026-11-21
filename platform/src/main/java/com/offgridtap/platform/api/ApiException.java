package com.offgridtap.platform.api;

/**
 * An API error: HTTP status plus a stable code (docs/api.md), sent as the
 * {@code X-OffGridTap-Error} header. Codes carry no personal data.
 */
public final class ApiException extends RuntimeException {

    private final int status;
    private final String code;

    public ApiException(int status, String code) {
        super(code);
        this.status = status;
        this.code = code;
    }

    public int status() {
        return status;
    }

    public String code() {
        return code;
    }

    public static ApiException badRequest(String code) {
        return new ApiException(400, code);
    }

    public static ApiException unauthorized(String code) {
        return new ApiException(401, code);
    }

    public static ApiException forbidden(String code) {
        return new ApiException(403, code);
    }

    public static ApiException notFound(String code) {
        return new ApiException(404, code);
    }

    public static ApiException conflict(String code) {
        return new ApiException(409, code);
    }

    public static ApiException payloadTooLarge(String code) {
        return new ApiException(413, code);
    }

    public static ApiException unprocessable(String code) {
        return new ApiException(422, code);
    }

    public static ApiException unavailable(String code) {
        return new ApiException(503, code);
    }
}

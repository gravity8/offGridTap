package com.offgridtap.platform;

import org.springframework.boot.context.properties.ConfigurationProperties;

/**
 * Platform configuration ({@code offgridtap.*}).
 *
 * @param issuerKeysFile local issuer key file (gitignored); replaced by a KMS implementation later
 * @param attestation {@code REQUIRED} (real Android key attestation) or {@code SIMULATOR}
 *     (software keys without attestation; sandbox only)
 * @param integrity {@code STUB} (sandbox only) until the real Play Integrity check exists
 * @param partnerBaseUrl the Model C hold partner (the mock bank in development)
 * @param appPackage Android package name every attested key must come from
 * @param appSigningCertSha256 hex SHA-256 of the app's signing certificate
 * @param tierALimit largest batch for a Tier A phone, kobo; Tier B gets half
 * @param keysPerBatch n
 * @param holdMarginSeconds extra hold life beyond batch expiry + claim window
 */
@ConfigurationProperties("offgridtap")
public record PlatformProperties(
        String issuerKeysFile,
        AttestationMode attestation,
        IntegrityMode integrity,
        String partnerBaseUrl,
        String appPackage,
        String appSigningCertSha256,
        long tierALimit,
        int keysPerBatch,
        long holdMarginSeconds) {

    public enum AttestationMode { REQUIRED, SIMULATOR }

    public enum IntegrityMode { STUB, GOOGLE }

    public static final long BATCH_LIFETIME_SECONDS = 7L * 24 * 3600;
    public static final long CLAIM_WINDOW_SECONDS = 7L * 24 * 3600;
    public static final long NONCE_LIFETIME_SECONDS = 5L * 60;
}

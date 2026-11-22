package com.offgridtap.bench

import android.security.keystore.KeyGenParameterSpec
import android.security.keystore.KeyProperties
import android.security.keystore.StrongBoxUnavailableException
import java.security.KeyPairGenerator
import java.security.KeyStore
import java.security.PrivateKey
import java.security.Signature
import java.security.spec.ECGenParameterSpec

/**
 * The payment key, the way the real Customer SDK will make it: an EC P-256 key in the Android
 * Keystore the hardware lets sign exactly once (`setMaxUsageCount(1)`, API 31+) and only after the
 * device PIN or a strong biometric, every use (`timeout 0`). On-device — no Google Cloud project.
 * Tier A when StrongBox backs it, Tier B (TEE) otherwise — matching the platform's AttestationPolicy.
 */
object KeystoreKeys {

    data class Generated(val strongBox: Boolean, val attestationChain: List<ByteArray>)

    fun generatePaymentKey(alias: String, challenge: ByteArray): Generated {
        fun generate(strongBox: Boolean) {
            val kpg = KeyPairGenerator.getInstance(KeyProperties.KEY_ALGORITHM_EC, "AndroidKeyStore")
            val spec = KeyGenParameterSpec.Builder(alias, KeyProperties.PURPOSE_SIGN)
                .setAlgorithmParameterSpec(ECGenParameterSpec("secp256r1"))
                .setDigests(KeyProperties.DIGEST_SHA256)
                .setMaxUsageCount(1)
                .setUserAuthenticationRequired(true)
                .setUserAuthenticationParameters(
                    0, KeyProperties.AUTH_BIOMETRIC_STRONG or KeyProperties.AUTH_DEVICE_CREDENTIAL)
                .setInvalidatedByBiometricEnrollment(false)
                .setAttestationChallenge(challenge)
                .apply { if (strongBox) setIsStrongBoxBacked(true) }
                .build()
            kpg.initialize(spec)
            kpg.generateKeyPair()
        }

        val strongBox = try {
            generate(true); true
        } catch (e: StrongBoxUnavailableException) {
            generate(false); false
        }
        return Generated(strongBox, chainFor(alias))
    }

    /** A SHA256withECDSA signature initialised for [alias]; wrap in a CryptoObject for BiometricPrompt. */
    fun signatureFor(alias: String): Signature {
        val key = keyStore().getKey(alias, null) as PrivateKey
        return Signature.getInstance("SHA256withECDSA").apply { initSign(key) }
    }

    /** Attestation chain (leaf first), DER-encoded — sent to the backend at enrolment. */
    fun chainFor(alias: String): List<ByteArray> =
        keyStore().getCertificateChain(alias)?.map { it.encoded } ?: emptyList()

    fun deleteKey(alias: String) {
        try { keyStore().deleteEntry(alias) } catch (_: Exception) {}
    }

    private fun keyStore(): KeyStore = KeyStore.getInstance("AndroidKeyStore").apply { load(null) }
}

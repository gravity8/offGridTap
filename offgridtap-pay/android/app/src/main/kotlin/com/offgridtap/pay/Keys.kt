package com.offgridtap.pay

import android.content.SharedPreferences
import android.security.keystore.KeyGenParameterSpec
import android.security.keystore.KeyProperties
import android.security.keystore.StrongBoxUnavailableException
import com.offgridtap.phone.Signer
import com.offgridtap.phone.SingleUseKeys
import com.offgridtap.protocol.crypto.P256
import java.security.KeyPairGenerator
import java.security.KeyStore
import java.security.PrivateKey
import java.security.Signature
import java.security.interfaces.ECPublicKey
import java.security.spec.ECGenParameterSpec

private fun keyStore(): KeyStore = KeyStore.getInstance("AndroidKeyStore").apply { load(null) }

/**
 * The batch's payment keys in the Android Keystore: key j signs exactly once
 * (`setMaxUsageCount(1)`) and only right after the PIN or a strong biometric (`timeout 0`).
 *
 * phone-core calls [sign] synchronously, but such a key can only sign with a [Signature] the user
 * just unlocked through BiometricPrompt. So the app first asks for [signatureFor] key j, shows the
 * prompt with it, hands the unlocked signature back with [arm], and only then calls
 * `CustomerWallet.approve()`, which lands here and uses it. Nothing is signed without that unlock.
 */
class KeystoreSingleUseKeys(private val prefs: SharedPreferences) : SingleUseKeys {

    private class Armed(val alias: String, val index: Int, val signature: Signature)

    @Volatile private var armed: Armed? = null

    /** The batch alias phone-core created keys under (one open batch at a time). */
    val currentAlias: String? get() = prefs.getString("keys.alias", null)

    override fun create(alias: String, n: Int, challenge: ByteArray): List<SingleUseKeys.CreatedKey> {
        try {
            val out = ArrayList<SingleUseKeys.CreatedKey>()
            for (i in 1..n) {
                val name = "$alias-$i"
                generate(name, challenge)
                val ks = keyStore()
                val pub = ks.getCertificate(name).publicKey as ECPublicKey
                val chain = ks.getCertificateChain(name)?.map { it.encoded } ?: emptyList()
                out.add(SingleUseKeys.CreatedKey(pub, chain))
            }
            prefs.edit().putString("keys.alias", alias).putInt("keys.n", n).apply()
            return out
        } catch (e: Exception) {
            delete(alias)
            throw SingleUseKeys.KeyStoreFailure("could not create payment keys", e)
        }
    }

    /** True when the last key generation landed in StrongBox (Tier A hardware). */
    var strongBox: Boolean = prefs.getBoolean("keys.strongbox", false)
        private set

    private fun generate(name: String, challenge: ByteArray) {
        fun build(strong: Boolean) = KeyGenParameterSpec.Builder(name, KeyProperties.PURPOSE_SIGN)
            .setAlgorithmParameterSpec(ECGenParameterSpec("secp256r1"))
            .setDigests(KeyProperties.DIGEST_SHA256)
            .setMaxUsageCount(1)
            .setUserAuthenticationRequired(true)
            .setUserAuthenticationParameters(0,
                KeyProperties.AUTH_BIOMETRIC_STRONG or KeyProperties.AUTH_DEVICE_CREDENTIAL)
            .setInvalidatedByBiometricEnrollment(false)
            .setAttestationChallenge(challenge)
            .apply { if (strong) setIsStrongBoxBacked(true) }
            .build()
        val kpg = KeyPairGenerator.getInstance(KeyProperties.KEY_ALGORITHM_EC, "AndroidKeyStore")
        try {
            kpg.initialize(build(true)); kpg.generateKeyPair(); strongBox = true
        } catch (e: StrongBoxUnavailableException) {
            kpg.initialize(build(false)); kpg.generateKeyPair(); strongBox = false
        }
        prefs.edit().putBoolean("keys.strongbox", strongBox).apply()
    }

    /** A signature for key [index] of the current batch, to wrap in a BiometricPrompt CryptoObject. */
    fun signatureFor(index: Int): Signature {
        val alias = currentAlias ?: throw IllegalStateException("no batch")
        val key = keyStore().getKey("$alias-$index", null) as? PrivateKey
            ?: throw SingleUseKeys.KeyAlreadyUsed("payment key $index is gone (already used)")
        return Signature.getInstance("SHA256withECDSA").apply { initSign(key) }
    }

    /** Hands over the signature the user just unlocked; the next [sign] for that key uses it. */
    fun arm(index: Int, unlocked: Signature) {
        armed = Armed(currentAlias ?: return, index, unlocked)
    }

    fun disarm() {
        armed = null
    }

    override fun sign(alias: String, index: Int, body: ByteArray): ByteArray {
        val a = armed
        armed = null
        if (a == null || a.alias != alias || a.index != index) {
            throw SingleUseKeys.KeyStoreFailure("payment key $index was not unlocked by the user", null)
        }
        try {
            a.signature.update(body)
            return P256.derToRawLowS(a.signature.sign())
        } catch (e: android.security.keystore.KeyPermanentlyInvalidatedException) {
            // The hardware refuses a spent single-use key: phone-core then marks the batch broken.
            throw SingleUseKeys.KeyAlreadyUsed("payment key $index is spent")
        } catch (e: Exception) {
            // Anything else: nothing was signed; phone-core undoes and the user can retry.
            throw SingleUseKeys.KeyStoreFailure("signing with payment key $index failed", e)
        }
    }

    override fun delete(alias: String) {
        val ks = keyStore()
        ks.aliases().toList().filter { it.startsWith("$alias-") }.forEach {
            try { ks.deleteEntry(it) } catch (_: Exception) {}
        }
    }
}

/**
 * A long-lived Keystore key that signs API requests: the device key (customer) or the POS key
 * (merchant). Hardware-backed, but no per-use auth: it signs many times, as AttestationPolicy allows
 * for device keys. Signatures come out raw 64-byte low-S, as the protocol requires.
 */
class KeystoreSigner(private val alias: String) : Signer {

    init {
        if (!keyStore().containsAlias(alias)) {
            val kpg = KeyPairGenerator.getInstance(KeyProperties.KEY_ALGORITHM_EC, "AndroidKeyStore")
            kpg.initialize(KeyGenParameterSpec.Builder(alias, KeyProperties.PURPOSE_SIGN)
                .setAlgorithmParameterSpec(ECGenParameterSpec("secp256r1"))
                .setDigests(KeyProperties.DIGEST_SHA256)
                .build())
            kpg.generateKeyPair()
        }
    }

    val publicKey: ECPublicKey get() = keyStore().getCertificate(alias).publicKey as ECPublicKey

    override fun sign(body: ByteArray): ByteArray {
        val key = keyStore().getKey(alias, null) as PrivateKey
        val s = Signature.getInstance("SHA256withECDSA")
        s.initSign(key)
        s.update(body)
        return P256.derToRawLowS(s.sign())
    }
}

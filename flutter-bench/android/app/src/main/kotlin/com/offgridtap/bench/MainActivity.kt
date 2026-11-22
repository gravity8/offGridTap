package com.offgridtap.bench

import android.content.ComponentName
import android.content.pm.PackageManager
import android.nfc.NfcAdapter
import android.nfc.cardemulation.CardEmulation
import android.os.Build
import androidx.biometric.BiometricManager
import androidx.biometric.BiometricPrompt
import androidx.core.content.ContextCompat
import com.offgridtap.protocol.crypto.P256
import io.flutter.embedding.android.FlutterFragmentActivity
import io.flutter.embedding.engine.FlutterEngine
import io.flutter.plugin.common.MethodChannel

/**
 * The Flutter host and the native bridge. Dart sends commands over the "offgridtap/bench" channel;
 * the hardware work (Keystore, NFC reader) happens here, and log lines are pushed back to Dart on
 * the same channel. FlutterFragmentActivity (not the plain FlutterActivity) is required so
 * BiometricPrompt has a FragmentActivity to attach to.
 */
class MainActivity : FlutterFragmentActivity() {

    private val channelName = "offgridtap/bench"
    private var channel: MethodChannel? = null
    private var reader: ReaderController? = null

    private val keyAlias = "bench-payment"
    private val signBody = ByteArray(32) { it.toByte() }

    override fun configureFlutterEngine(flutterEngine: FlutterEngine) {
        super.configureFlutterEngine(flutterEngine)
        // Card emulation only answers while the screen is on; keep it on during the test.
        window.addFlags(android.view.WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
        val ch = MethodChannel(flutterEngine.dartExecutor.binaryMessenger, channelName)
        channel = ch
        BenchHostApduService.listener = { log(it) }
        ch.setMethodCallHandler { call, result ->
            when (call.method) {
                "nfcCheck" -> { nfcCheck(); result.success(null) }
                "keyTest" -> { runKeyTest(); result.success(null) }
                "cardMode" -> {
                    reader?.stop()
                    log("CARD mode: hold this phone to the reader phone. The HCE service answers automatically.")
                    result.success(null)
                }
                "startReader" -> { startReader(); result.success(null) }
                "stopReader" -> { reader?.stop(); log("reader stopped"); result.success(null) }
                else -> result.notImplemented()
            }
        }
    }

    override fun onPause() {
        super.onPause()
        reader?.stop()
    }

    private fun log(message: String) {
        runOnUiThread { channel?.invokeMethod("log", message) }
    }

    // ---- 1 · single-use key ----

    private fun runKeyTest() {
        KeystoreKeys.deleteKey(keyAlias)
        val generated = try {
            KeystoreKeys.generatePaymentKey(keyAlias, ByteArray(16) { (it + 1).toByte() })
        } catch (e: Exception) {
            log("key generation failed: ${e.javaClass.simpleName}: ${e.message}"); return
        }
        log("key created · tier ${if (generated.strongBox) "A (StrongBox)" else "B (TEE)"} · chain ${generated.attestationChain.size} certs")

        val signature = KeystoreKeys.signatureFor(keyAlias)
        val prompt = BiometricPrompt(this, ContextCompat.getMainExecutor(this),
            object : BiometricPrompt.AuthenticationCallback() {
                override fun onAuthenticationSucceeded(result: BiometricPrompt.AuthenticationResult) {
                    val s = result.cryptoObject?.signature ?: return log("no signature in crypto object")
                    try {
                        s.update(signBody)
                        val der = s.sign()
                        log("sign #1 OK · ${der.size} B DER → ${P256.derToRawLowS(der).size} B raw low-S")
                    } catch (e: Exception) {
                        log("sign #1 failed: ${e.javaClass.simpleName}"); return
                    }
                    try {
                        s.update(signBody)
                        s.sign()
                        log("sign #2 UNEXPECTEDLY succeeded — single use NOT enforced on this phone")
                    } catch (e: Exception) {
                        log("sign #2 rejected → single-use enforced (${e.javaClass.simpleName})")
                    }
                }

                override fun onAuthenticationError(code: Int, msg: CharSequence) = log("auth error $code: $msg")
                override fun onAuthenticationFailed() = log("auth failed (not recognised)")
            })

        val info = BiometricPrompt.PromptInfo.Builder()
            .setTitle("Authorize payment")
            .setSubtitle("Single-use key test")
            .setAllowedAuthenticators(BiometricManager.Authenticators.BIOMETRIC_STRONG)
            .setNegativeButtonText("Cancel")
            .build()
        prompt.authenticate(info, BiometricPrompt.CryptoObject(signature))
    }

    // ---- 0 · what this phone's NFC can do ----

    private fun nfcCheck() {
        val pm = packageManager
        log("phone: ${Build.MANUFACTURER} ${Build.MODEL} · Android ${Build.VERSION.RELEASE} (API ${Build.VERSION.SDK_INT})")
        val hasNfc = pm.hasSystemFeature(PackageManager.FEATURE_NFC)
        val hasHce = pm.hasSystemFeature(PackageManager.FEATURE_NFC_HOST_CARD_EMULATION)
        log("NFC hardware: ${if (hasNfc) "yes" else "NO — this phone cannot do NFC at all"}")
        log("Card emulation (HCE): ${if (hasHce) "yes" else "NO — this phone cannot act as the CARD"}")
        val adapter = NfcAdapter.getDefaultAdapter(this)
        if (adapter == null) {
            log("NFC adapter: none"); return
        }
        log("NFC switched on: ${if (adapter.isEnabled) "yes" else "NO — turn it on in Settings"}")
        if (hasHce) {
            val ours = ComponentName(this, BenchHostApduService::class.java)
            val registered = try {
                CardEmulation.getInstance(adapter).isDefaultServiceForAid(ours, "F04F475401")
            } catch (e: Exception) {
                null
            }
            log("our card service owns AID F04F475401: ${registered ?: "unknown"}")
        }
    }

    // ---- 3/4 · NFC ----

    private fun startReader() {
        val r = reader ?: ReaderController(this) { log(it) }.also { reader = it }
        if (r.start()) log("READER mode on · hold the card phone to this one")
        else log("no NFC adapter on this phone")
    }
}

package com.offgridtap.pay

import android.Manifest
import android.content.pm.PackageManager
import android.nfc.NfcAdapter
import android.nfc.Tag
import android.nfc.tech.IsoDep
import android.os.Build
import android.view.WindowManager
import androidx.biometric.BiometricManager
import androidx.biometric.BiometricPrompt
import androidx.core.content.ContextCompat
import io.flutter.embedding.android.FlutterFragmentActivity
import io.flutter.embedding.engine.FlutterEngine
import io.flutter.plugin.common.MethodChannel

/**
 * Flutter host and native bridge. Dart sends commands on "offgridtap/pay"; Engine pushes events
 * back as invokeMethod("event", map). The fingerprint prompt and NFC reader mode need the Activity,
 * so they live here. FlutterFragmentActivity is required for BiometricPrompt.
 */
class MainActivity : FlutterFragmentActivity(), NfcAdapter.ReaderCallback {

    private lateinit var engine: Engine
    private var channel: MethodChannel? = null

    override fun configureFlutterEngine(flutterEngine: FlutterEngine) {
        super.configureFlutterEngine(flutterEngine)
        window.addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
        engine = Engine.get(this)
        val ch = MethodChannel(flutterEngine.dartExecutor.binaryMessenger, "offgridtap/pay")
        channel = ch
        engine.sink = { event -> ch.invokeMethod("event", event) }
        askForNotifications()

        ch.setMethodCallHandler { call, result ->
            when (call.method) {
                "state" -> result.success(engine.state())
                "setup" -> {
                    engine.setup(
                        call.argument<String>("platformUrl")!!, call.argument<String>("bankUrl")!!,
                        call.argument<String>("adminToken")!!, call.argument<String>("partnerToken")!!,
                        call.argument<String>("name")!!,
                        (call.argument<Number>("openingBalance")!!).toLong(),
                        (call.argument<Number>("offlineAmount")!!).toLong())
                    result.success(null)
                }
                "reset" -> { stopReader(); engine.reset(); result.success(null) }
                "refresh" -> { engine.refreshBalance(); result.success(null) }
                "sync" -> { engine.sync(); result.success(null) }
                "startSend" -> { engine.sendMode = true; stopReader(); result.success(nfcProblem()) }
                "stopSend" -> { engine.sendMode = false; result.success(null) }
                "approve" -> { promptAndApprove(); result.success(null) }
                "startReceive" -> {
                    val problem = nfcProblem()
                    if (problem == null) {
                        engine.sendMode = false
                        engine.startReceive((call.argument<Number>("amount")!!).toLong())
                        startReader()
                    }
                    result.success(problem)
                }
                "cancelReceive" -> { engine.cancelReceive(); stopReader(); result.success(null) }
                else -> result.notImplemented()
            }
        }
    }

    override fun onPause() {
        super.onPause()
        stopReader()
    }

    override fun onResume() {
        super.onResume()
        if (::engine.isInitialized && engine.receiving) startReader()
    }

    // ---- fingerprint → sign entry j ----

    private fun promptAndApprove() {
        val signature = try {
            engine.signatureForNextPayment()
        } catch (e: Exception) {
            engine.log("cannot unlock payment key: ${e.message}")
            return channel?.invokeMethod("event", mapOf("type" to "sendFailed",
                "reason" to (e.message ?: "payment key unavailable"), "state" to engine.state())) ?: Unit
        }
        val prompt = BiometricPrompt(this, ContextCompat.getMainExecutor(this),
            object : BiometricPrompt.AuthenticationCallback() {
                override fun onAuthenticationSucceeded(result: BiometricPrompt.AuthenticationResult) {
                    val s = result.cryptoObject?.signature
                    if (s == null) {
                        engine.log("no unlocked signature returned")
                        return
                    }
                    engine.approve(s)
                }

                override fun onAuthenticationError(code: Int, msg: CharSequence) {
                    channel?.invokeMethod("event", mapOf("type" to "authCancelled", "reason" to msg.toString(),
                        "state" to engine.state()))
                }
            })
        val info = BiometricPrompt.PromptInfo.Builder()
            .setTitle("Confirm payment")
            .setSubtitle("Touch the sensor to pay")
            .setAllowedAuthenticators(BiometricManager.Authenticators.BIOMETRIC_STRONG)
            .setNegativeButtonText("Cancel")
            .build()
        prompt.authenticate(info, BiometricPrompt.CryptoObject(signature))
    }

    // ---- NFC reader (receiving) ----

    private fun startReader() {
        NfcAdapter.getDefaultAdapter(this)?.enableReaderMode(this, this,
            NfcAdapter.FLAG_READER_NFC_A or NfcAdapter.FLAG_READER_NFC_B or NfcAdapter.FLAG_READER_SKIP_NDEF_CHECK,
            null)
    }

    private fun stopReader() {
        NfcAdapter.getDefaultAdapter(this)?.disableReaderMode(this)
    }

    override fun onTagDiscovered(tag: Tag) {
        val iso = IsoDep.get(tag) ?: return
        try {
            iso.connect()
            iso.timeout = 5000
            engine.onReaderContact { command -> iso.transceive(command) }
        } catch (e: Exception) {
            engine.log("reader: ${e.javaClass.simpleName}")
        } finally {
            try { iso.close() } catch (_: Exception) {}
            if (!engine.receiving) runOnUiThread { stopReader() }
        }
    }

    // ---- helpers ----

    /** Null if NFC is ready, otherwise what the user must fix. */
    private fun nfcProblem(): String? {
        val a = NfcAdapter.getDefaultAdapter(this) ?: return "This phone has no NFC"
        if (!a.isEnabled) return "Turn on NFC in Settings"
        return null
    }

    private fun askForNotifications() {
        if (Build.VERSION.SDK_INT >= 33 &&
            ContextCompat.checkSelfPermission(this, Manifest.permission.POST_NOTIFICATIONS) != PackageManager.PERMISSION_GRANTED) {
            requestPermissions(arrayOf(Manifest.permission.POST_NOTIFICATIONS), 1)
        }
    }
}

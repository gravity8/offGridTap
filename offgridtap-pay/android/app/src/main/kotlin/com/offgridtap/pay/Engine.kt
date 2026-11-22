package com.offgridtap.pay

import android.app.NotificationChannel
import android.app.NotificationManager
import android.content.Context
import android.os.Handler
import android.os.Looper
import androidx.core.app.NotificationCompat
import androidx.core.app.NotificationManagerCompat
import com.offgridtap.phone.CardService
import com.offgridtap.phone.CustomerWallet
import com.offgridtap.phone.MerchantTerminal
import com.offgridtap.phone.PhoneResult
import com.offgridtap.phone.ReaderSession
import com.offgridtap.protocol.crypto.P256
import com.offgridtap.protocol.crypto.RootKey
import com.offgridtap.protocol.nfc.Apdu
import org.json.JSONArray
import org.json.JSONObject
import java.io.File
import java.security.SecureRandom
import java.security.Signature
import java.util.concurrent.Executors

/**
 * Both roles of this phone, built on the real phone-core: the payer side (CustomerWallet behind the
 * HCE CardService) and the receiver side (MerchantTerminal behind ReaderSession). Everything the UI
 * shows comes from here as events; the protocol itself is never reimplemented.
 */
class Engine private constructor(private val ctx: Context) {

    companion object {
        @Volatile private var instance: Engine? = null
        fun get(context: Context): Engine =
            instance ?: synchronized(this) { instance ?: Engine(context.applicationContext).also { instance = it } }

        const val KEYS_PER_BATCH = 5
        private const val CHANNEL_ID = "payments"
    }

    private val prefs = ctx.getSharedPreferences("offgridtap", Context.MODE_PRIVATE)
    private val main = Handler(Looper.getMainLooper())
    private val work = Executors.newSingleThreadExecutor()
    private val random = SecureRandom()

    /** Set by MainActivity; receives every event for the Flutter UI. */
    @Volatile var sink: ((Map<String, Any?>) -> Unit)? = null

    val keys = KeystoreSingleUseKeys(prefs)
    private val deviceKey by lazy { KeystoreSigner("offgridtap.device") }
    private val posKey by lazy { KeystoreSigner("offgridtap.pos") }

    private var platform: AndroidPlatform? = null
    private var bank: MockBank? = null
    var wallet: CustomerWallet? = null
        private set
    private var card: CardService? = null
    private var terminal: MerchantTerminal? = null
    private var reader: ReaderSession? = null

    /** The HCE card answers only while the user is on the Send screen. */
    @Volatile var sendMode = false

    /** CONFIRMING: paid, but the payer hasn't received our acceptance yet; one more tap delivers it. */
    private enum class Rx { IDLE, WAIT_TAP1, WAIT_TAP2, CONFIRMING }
    @Volatile private var rx = Rx.IDLE
    private var rxRequest: ByteArray? = null
    private var rxAmount = 0L

    init {
        createChannel()
        if (prefs.getBoolean("setup.done", false)) {
            try { open() } catch (e: Exception) { log("reopen failed: ${e.javaClass.simpleName}") }
        }
    }

    val isSetUp: Boolean get() = prefs.getBoolean("setup.done", false) && wallet != null && terminal != null

    // ---- setup ----

    fun setup(platformUrl: String, bankUrl: String, adminToken: String, partnerToken: String,
              name: String, openingBalance: Long, offlineAmount: Long) {
        work.execute {
            try {
                prefs.edit()
                    .putString("cfg.platform", platformUrl.trimEnd('/'))
                    .putString("cfg.bank", bankUrl.trimEnd('/'))
                    .putString("cfg.admin", adminToken)
                    .putString("cfg.partner", partnerToken)
                    .putString("cfg.name", name)
                    .apply()
                val p = AndroidPlatform(platformUrl.trimEnd('/'), adminToken, deviceKey, prefs)
                val b = MockBank(bankUrl.trimEnd('/'), partnerToken)

                progress("Fetching the sandbox root key")
                val root = p.sandboxRootKey()
                prefs.edit()
                    .putString("root.id", hex(root.keyId()))
                    .putString("root.key", hex(P256.encodePublicKey(root.key())))
                    .apply()

                progress("Opening your bank account")
                val customerId = "cust-" + hex(ByteArray(6).also { random.nextBytes(it) })
                b.openAccount(customerId, openingBalance)
                prefs.edit().putString("bank.customer", customerId).apply()

                progress("Enrolling this phone")
                p.enrol(b.loginToken(customerId))

                progress("Registering this phone to receive payments")
                val merchantRef = ByteArray(16).also { random.nextBytes(it) }
                val posId = ByteArray(16).also { random.nextBytes(it) }
                val credential = p.provisionMerchant(merchantRef, posId, posKey.publicKey, name, customerId)
                prefs.edit().putBoolean("setup.done", true).apply()
                open()
                check(terminal!!.provision(credential), "provision")
                check(terminal!!.sync(p), "first sync")

                progress("Holding offline money at your bank")
                check(wallet!!.refill(p, offlineAmount, KEYS_PER_BATCH), "offline money")

                emit("setupDone")
                refreshBalance()
            } catch (e: Exception) {
                emit("setupFailed", "reason" to describe(e))
            }
        }
    }

    /** Wipes this phone's demo state: keys, wallet, terminal, settings. */
    fun reset() {
        keys.currentAlias?.let { keys.delete(it) }
        File(ctx.filesDir, "customer.wallet").delete()
        File(ctx.filesDir, "merchant.terminal").delete()
        prefs.edit().clear().apply()
        wallet = null; card = null; terminal = null; reader = null; platform = null; bank = null
        sendMode = false; rx = Rx.IDLE
        emit("state")
    }

    private fun open() {
        val p = AndroidPlatform(prefs.getString("cfg.platform", "")!!, prefs.getString("cfg.admin", "")!!, deviceKey, prefs)
        platform = p
        bank = MockBank(prefs.getString("cfg.bank", "")!!, prefs.getString("cfg.partner", "")!!)
        val root = RootKey(unhex(prefs.getString("root.id", "")!!), P256.decodePublicKey(unhex(prefs.getString("root.key", "")!!)))
        val w = CustomerWallet.open(FileBlobStore(File(ctx.filesDir, "customer.wallet")), keys,
            PersistentClock(prefs, "clock.customer", ctx.contentResolver), root)
        wallet = w
        card = CardService(w)
        val t = MerchantTerminal.open(FileBlobStore(File(ctx.filesDir, "merchant.terminal")), posKey,
            PersistentClock(prefs, "clock.merchant", ctx.contentResolver), root)
        terminal = t
        reader = ReaderSession(t)
    }

    // ---- paying (card side, called from PayHceService on the main thread) ----

    fun processApdu(apdu: ByteArray): ByteArray {
        val c = card
        val w = wallet
        if (!sendMode || c == null || w == null) return Apdu.response(Apdu.SW_WRONG_STATE)
        val isSelect = try { Apdu.isSelect(Apdu.parse(apdu)) } catch (e: Exception) { false }
        val before = w.pendingRequest()
        val response = c.process(apdu)
        val after = w.pendingRequest()

        if (isSelect) emit("tap")
        if (after != null && !after.signed() && (before == null || !before.requestId().contentEquals(after.requestId()))) {
            emit("request", "amount" to after.amount(), "merchant" to String(after.merchantName(), Charsets.UTF_8))
        }
        if (before != null && before.signed() && after == null) {
            val who = String(before.merchantName(), Charsets.UTF_8)
            addHistory("sent", before.amount(), who, "offline")
            notifyUser("Payment sent", "${naira(before.amount())} to $who")
            emit("sent", "amount" to before.amount(), "merchant" to who)
            sendMode = false
        }
        return response
    }

    fun onCardDeactivated() {
        card?.deactivate()
    }

    /** Which payment key the next approval will use; the UI unlocks exactly that one. */
    fun nextPaymentKey(): Int = (wallet?.entries()?.size ?: 0) + 1

    fun signatureForNextPayment(): Signature = keys.signatureFor(nextPaymentKey())

    /** After the fingerprint unlocked [unlocked]: sign entry j for the pending request. */
    fun approve(unlocked: Signature) {
        val w = wallet ?: return emit("sendFailed", "reason" to "not set up")
        keys.arm(nextPaymentKey(), unlocked)
        val r = w.approve()
        keys.disarm()
        if (r.isOk) {
            emit("approved")
        } else {
            addHistory("sent", w.pendingRequest()?.amount() ?: 0, "", "failed · ${failure(r)}")
            notifyUser("Payment failed", failure(r))
            emit("sendFailed", "reason" to failure(r))
        }
    }

    // ---- receiving (reader side) ----

    fun startReceive(amount: Long) {
        val t = terminal ?: return emit("receiveFailed", "reason" to "not set up")
        val r = t.newRequest(amount)
        if (!r.isOk) return emit("receiveFailed", "reason" to failure(r))
        rxRequest = r.value()
        rxAmount = amount
        rx = Rx.WAIT_TAP1
        emit("receiveWaiting", "step" to 1)
    }

    fun cancelReceive() {
        rx = Rx.IDLE
        rxRequest = null
    }

    val receiving: Boolean get() = rx != Rx.IDLE

    /** Called from the NFC reader callback (binder thread) for each contact with the payer's phone. */
    fun onReaderContact(t: ReaderSession.Transceiver) {
        val session = reader ?: return
        when (rx) {
            Rx.IDLE -> return
            Rx.WAIT_TAP1 -> when (val o = session.tap1(t, rxRequest)) {
                ReaderSession.Tap1Outcome.DELIVERED -> {
                    rx = Rx.WAIT_TAP2
                    emit("receiveWaiting", "step" to 2)
                }
                ReaderSession.Tap1Outcome.CUSTOMER_REFUSED -> failReceive("the payer's phone refused (not enough offline money?)")
                ReaderSession.Tap1Outcome.NOT_OFFGRIDTAP -> emit("hint", "text" to "The other phone isn't on its Send screen")
                else -> emit("hint", "text" to "Link dropped (${o.name.lowercase()}) — hold the phones together again")
            }
            Rx.CONFIRMING -> {
                // An exact re-send gets the stored acceptance back; nothing is counted twice.
                if (session.tap2(t).outcome == ReaderSession.Tap2Outcome.PAID) {
                    rx = Rx.IDLE
                    emit("hint", "text" to "The payer's phone has confirmed")
                    emit("receiveDone")
                }
            }
            Rx.WAIT_TAP2 -> {
                val r = session.tap2(t)
                when (r.outcome) {
                    ReaderSession.Tap2Outcome.PAID, ReaderSession.Tap2Outcome.PAID_UNCONFIRMED -> {
                        val confirmed = r.outcome == ReaderSession.Tap2Outcome.PAID
                        rx = if (confirmed) Rx.IDLE else Rx.CONFIRMING
                        addHistory("received", rxAmount, "Offline payment", "offline")
                        notifyUser("Payment received", naira(rxAmount))
                        emit("received", "amount" to rxAmount, "confirmed" to confirmed)
                        if (confirmed) emit("receiveDone")
                        else emit("hint", "text" to "Paid. Tap once more so the payer's phone gets the receipt")
                    }
                    ReaderSession.Tap2Outcome.NOTHING_WAITING ->
                        emit("hint", "text" to "Waiting for the payer to confirm with their fingerprint")
                    ReaderSession.Tap2Outcome.DECLINED -> failReceive("declined: ${r.reason?.name ?: "unknown"}")
                    ReaderSession.Tap2Outcome.TERMINAL_ERROR -> failReceive("this phone could not record the payment")
                    else -> emit("hint", "text" to "Link dropped — hold the phones together again")
                }
            }
        }
    }

    private fun failReceive(reason: String) {
        rx = Rx.IDLE
        addHistory("received", rxAmount, "", "failed · $reason")
        notifyUser("Payment failed", reason)
        emit("receiveFailed", "reason" to reason)
    }

    // ---- online ----

    fun sync() {
        work.execute {
            try {
                val p = platform ?: throw IllegalStateException("not set up")
                val w = wallet!!
                progress("Uploading your payments")
                if (w.status() == CustomerWallet.Status.ACTIVE && w.entries().isNotEmpty()) {
                    val r = w.upload(p)
                    if (!r.isOk) log("upload: ${failure(r)}")
                }
                if (w.status() == CustomerWallet.Status.ACTIVE) {
                    val r = w.refreshStamp(p)
                    if (!r.isOk) log("stamp: ${failure(r)}")
                }
                progress("Uploading payments you received")
                val s = terminal!!.sync(p)
                if (!s.isOk) throw IllegalStateException("merchant sync: ${failure(s)}")
                markSynced()
                progress("Waiting for the bank to settle")
                Thread.sleep(3000)   // the platform's settlement worker captures and pays every second
                refreshBalanceNow()
                emit("syncDone")
            } catch (e: Exception) {
                emit("syncFailed", "reason" to describe(e))
            }
        }
    }

    fun refreshBalance() = work.execute { try { refreshBalanceNow() } catch (e: Exception) { log("balance: ${describe(e)}") } }

    private fun refreshBalanceNow() {
        val a = bank?.account(prefs.getString("bank.customer", "")!!) ?: return
        prefs.edit().putLong("bal.available", a.available).putLong("bal.held", a.held)
            .putLong("bal.at", System.currentTimeMillis()).apply()
        emit("state")
    }

    // ---- state for the UI ----

    fun state(): Map<String, Any?> {
        val w = wallet
        return mapOf(
            "setUp" to isSetUp,
            "name" to prefs.getString("cfg.name", ""),
            "platformUrl" to prefs.getString("cfg.platform", ""),
            "bankUrl" to prefs.getString("cfg.bank", ""),
            "available" to (if (prefs.contains("bal.available")) prefs.getLong("bal.available", 0) else null),
            "held" to prefs.getLong("bal.held", 0),
            "balanceAt" to prefs.getLong("bal.at", 0),
            "offlineRoom" to (w?.room() ?: 0L),
            "offlineLimit" to (w?.limit() ?: 0L),
            "walletStatus" to (w?.status()?.name ?: "NONE"),
            "tier" to (if (keys.strongBox) "A" else "B"),
            "history" to history(),
        )
    }

    // ---- history ----

    private fun history(): List<Map<String, Any?>> {
        val a = JSONArray(prefs.getString("history", "[]"))
        return (a.length() - 1 downTo 0).map { i ->
            val o = a.getJSONObject(i)
            mapOf("dir" to o.getString("dir"), "amount" to o.getLong("amount"), "who" to o.getString("who"),
                "at" to o.getLong("at"), "status" to o.getString("status"))
        }
    }

    private fun addHistory(dir: String, amount: Long, who: String, status: String) {
        val a = JSONArray(prefs.getString("history", "[]"))
        a.put(JSONObject().put("dir", dir).put("amount", amount).put("who", who)
            .put("at", System.currentTimeMillis()).put("status", status))
        prefs.edit().putString("history", a.toString()).apply()
    }

    private fun markSynced() {
        val a = JSONArray(prefs.getString("history", "[]"))
        for (i in 0 until a.length()) {
            val o = a.getJSONObject(i)
            if (o.getString("status") == "offline") o.put("status", "synced")
        }
        prefs.edit().putString("history", a.toString()).apply()
    }

    // ---- plumbing ----

    private fun check(r: PhoneResult<*>, step: String) {
        if (!r.isOk) throw IllegalStateException("$step: ${failure(r)}")
    }

    private fun failure(r: PhoneResult<*>): String =
        if (r.error() == PhoneResult.Error.DECLINED) "declined (${r.reason()?.name})" else r.error().name.lowercase()

    private fun describe(e: Exception): String = when (e) {
        is PlatformError -> "${e.code} (HTTP ${e.status})"
        else -> e.message ?: e.javaClass.simpleName
    }

    private fun progress(text: String) = emit("progress", "text" to text)

    fun log(text: String) = emit("log", "text" to text)

    private fun emit(type: String, vararg fields: Pair<String, Any?>) {
        val m = mutableMapOf<String, Any?>("type" to type)
        fields.forEach { m[it.first] = it.second }
        if (type != "log") m["state"] = state()
        main.post { sink?.invoke(m) }
        if (type != "log" && type != "state") main.post { sink?.invoke(mapOf("type" to "log", "text" to describeEvent(m))) }
    }

    private fun describeEvent(m: Map<String, Any?>): String =
        m.filterKeys { it != "state" }.entries.joinToString(" ") { "${it.key}=${it.value}" }

    private fun createChannel() {
        val nm = ctx.getSystemService(NotificationManager::class.java)
        nm.createNotificationChannel(NotificationChannel(CHANNEL_ID, "Payments", NotificationManager.IMPORTANCE_HIGH))
    }

    private fun notifyUser(title: String, text: String) {
        try {
            val n = NotificationCompat.Builder(ctx, CHANNEL_ID)
                .setSmallIcon(android.R.drawable.stat_sys_download_done)
                .setContentTitle(title)
                .setContentText(text)
                .setPriority(NotificationCompat.PRIORITY_HIGH)
                .setAutoCancel(true)
                .build()
            NotificationManagerCompat.from(ctx).notify((System.currentTimeMillis() % 100000).toInt(), n)
        } catch (e: SecurityException) {
            // Notifications not allowed: the in-app sheet still shows the result.
        }
    }
}

fun naira(kobo: Long): String {
    val n = kobo / 100
    val k = kobo % 100
    val whole = n.toString().reversed().chunked(3).joinToString(",").reversed()
    return if (k == 0L) "₦$whole" else "₦$whole.%02d".format(k)
}

private fun hex(b: ByteArray) = b.joinToString("") { "%02x".format(it) }
private fun unhex(s: String) = ByteArray(s.length / 2) { s.substring(it * 2, it * 2 + 2).toInt(16).toByte() }

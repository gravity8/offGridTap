package com.offgridtap.pay

import android.content.SharedPreferences
import com.offgridtap.phone.Platform
import com.offgridtap.phone.SingleUseKeys
import com.offgridtap.protocol.cbor.Cbor
import com.offgridtap.protocol.cbor.CborValue
import com.offgridtap.protocol.crypto.P256
import com.offgridtap.protocol.crypto.RootKey
import com.offgridtap.protocol.message.DeviceRequest
import com.offgridtap.protocol.message.Signed
import org.json.JSONObject
import java.io.IOException
import java.net.HttpURLConnection
import java.net.URL
import java.security.SecureRandom
import java.security.interfaces.ECPublicKey
import java.util.TreeMap

/** A non-2xx answer, with the platform's error code. */
class PlatformError(val status: Int, val code: String) : IOException("HTTP $status $code")

private fun hex(b: ByteArray) = b.joinToString("") { "%02x".format(it) }
private fun unhex(s: String) = ByteArray(s.length / 2) { s.substring(it * 2, it * 2 + 2).toInt(16).toByte() }

private fun http(method: String, url: String, body: ByteArray?, contentType: String?,
                 headers: Map<String, String>): ByteArray {
    val c = URL(url).openConnection() as HttpURLConnection
    try {
        c.requestMethod = method
        c.connectTimeout = 10_000
        c.readTimeout = 30_000
        headers.forEach { (k, v) -> c.setRequestProperty(k, v) }
        if (body != null) {
            c.doOutput = true
            if (contentType != null) c.setRequestProperty("Content-Type", contentType)
            c.outputStream.use { it.write(body) }
        }
        val status = c.responseCode
        if (status / 100 != 2) {
            throw PlatformError(status, c.getHeaderField("X-OffGridTap-Error") ?: "HTTP_$status")
        }
        return c.inputStream.use { it.readBytes() }
    } finally {
        c.disconnect()
    }
}

/**
 * The OffGridTap platform as both roles on this phone see it (docs/api.md), byte-for-byte the wire
 * format of the simulator's HttpPlatform. Requests are signed by this phone's Keystore device key;
 * the admin token goes only to the sandbox admin route.
 */
class AndroidPlatform(
    private val baseUrl: String,
    private val adminToken: String,
    private val deviceKey: KeystoreSigner,
    private val prefs: SharedPreferences,
) : Platform {

    private val random = SecureRandom()

    val deviceId: ByteArray? get() = prefs.getString("device.id", null)?.let(::unhex)
    val customerRef: ByteArray? get() = prefs.getString("device.customerRef", null)?.let(::unhex)

    // ---- setup (sandbox) ----

    /** Sandbox only: the root key. A real app ships it inside the build. */
    fun sandboxRootKey(): RootKey {
        val m = decode(http("GET", "$baseUrl/v1/keys/root", null, null, emptyMap()))
        return RootKey(bytes(m, 0), P256.decodePublicKey(bytes(m, 1)))
    }

    /** Enrols this phone for the bank customer behind [partnerToken]. */
    fun enrol(partnerToken: String) {
        val p = TreeMap<Long, CborValue>()
        p[0L] = CborValue.Bytes(partnerToken.toByteArray(Charsets.UTF_8))
        p[2L] = CborValue.Bytes(P256.encodePublicKey(deviceKey.publicKey))
        p[3L] = CborValue.Bytes(ByteArray(0))
        val r = call("/v1/devices", signedRequest(DeviceRequest.NO_DEVICE, DeviceRequest.ENROL, p))
        prefs.edit()
            .putString("device.id", hex(bytes(r, 0)))
            .putString("device.customerRef", hex(bytes(r, 1)))
            .apply()
    }

    /** Sandbox only: registers this phone's POS key and its payout account; returns the credential. */
    fun provisionMerchant(merchantRef: ByteArray, posId: ByteArray, posKey: ECPublicKey, name: String,
                          settlementAccount: String): ByteArray {
        val m = TreeMap<Long, CborValue>()
        m[0L] = CborValue.Bytes(merchantRef)
        m[1L] = CborValue.Bytes(posId)
        m[2L] = CborValue.Bytes(P256.encodePublicKey(posKey))
        m[3L] = CborValue.Bytes(name.toByteArray(Charsets.UTF_8))
        m[4L] = CborValue.Bytes(settlementAccount.toByteArray(Charsets.UTF_8))
        return bytes(call("/v1/admin/merchants", Cbor.encode(CborValue.Map(m))), 0)
    }

    // ---- Platform ----

    @Throws(IOException::class)
    override fun challenge(): ByteArray = bytes(call("/v1/challenge", ByteArray(0)), 0)

    @Throws(IOException::class)
    override fun requestBatch(challenge: ByteArray, amount: Long, keys: List<SingleUseKeys.CreatedKey>): Platform.BatchGrant {
        val device = deviceId ?: throw IOException("not enrolled")
        val ks = keys.map { k ->
            val m = TreeMap<Long, CborValue>()
            m[0L] = CborValue.Bytes(P256.encodePublicKey(k.publicKey))
            if (k.attestationChain.isNotEmpty()) {
                m[1L] = CborValue.Array(k.attestationChain.map { CborValue.Bytes(it) as CborValue })
            }
            CborValue.Map(m) as CborValue
        }
        val p = TreeMap<Long, CborValue>()
        p[0L] = CborValue.Bytes(ByteArray(16).also { random.nextBytes(it) })
        p[1L] = CborValue.Uint(amount)
        p[2L] = CborValue.Array(ks)
        p[3L] = CborValue.Bytes(ByteArray(0))
        val r = call("/v1/batches", signedRequest(device, challenge, DeviceRequest.REQUEST_BATCH, p))
        return Platform.BatchGrant(bytes(r, 0), bytes(r, 1), bytes(r, 2))
    }

    @Throws(IOException::class)
    override fun refreshStamp(batchId: ByteArray): ByteArray {
        val device = deviceId ?: throw IOException("not enrolled")
        val p = TreeMap<Long, CborValue>()
        p[0L] = CborValue.Bytes(batchId)
        return bytes(call("/v1/batches/stamp", signedRequest(device, DeviceRequest.REFRESH_STAMP, p)), 0)
    }

    @Throws(IOException::class)
    override fun uploadLog(bundle: ByteArray, acceptances: List<ByteArray>) {
        val device = deviceId ?: throw IOException("not enrolled")
        val p = TreeMap<Long, CborValue>()
        p[0L] = CborValue.Bytes(bundle)
        p[1L] = CborValue.Array(acceptances.map { CborValue.Bytes(it) as CborValue })
        call("/v1/logs", signedRequest(device, DeviceRequest.UPLOAD_LOG, p))
    }

    @Throws(IOException::class)
    override fun merchantSync(signedRequest: ByteArray): ByteArray =
        bytes(call("/v1/merchants/sync", signedRequest), 0)

    @Throws(IOException::class)
    override fun uploadClaims(claims: List<Platform.Claim>) {
        val items = claims.map { c ->
            val m = TreeMap<Long, CborValue>()
            m[0L] = CborValue.Bytes(c.bundle)
            m[1L] = CborValue.Bytes(c.acceptance)
            CborValue.Map(m) as CborValue
        }
        val body = TreeMap<Long, CborValue>()
        body[0L] = CborValue.Array(items)
        call("/v1/claims", Cbor.encode(CborValue.Map(body)))
    }

    // ---- requests ----

    private fun signedRequest(device: ByteArray, endpoint: Long, payload: TreeMap<Long, CborValue>): ByteArray =
        signedRequest(device, challenge(), endpoint, payload)

    private fun signedRequest(device: ByteArray, nonce: ByteArray, endpoint: Long,
                              payload: TreeMap<Long, CborValue>): ByteArray {
        val body = DeviceRequest.body(device, nonce, endpoint, CborValue.Map(payload))
        return Signed.of(body, deviceKey.sign(body)).encoded()
    }

    private fun call(path: String, body: ByteArray): CborValue.Map {
        val headers = if (path.startsWith("/v1/admin/")) mapOf("X-OffGridTap-Admin-Token" to adminToken) else emptyMap()
        return decode(http("POST", baseUrl + path, body, "application/cbor", headers))
    }

    private fun decode(body: ByteArray): CborValue.Map =
        Cbor.decode(body) as? CborValue.Map ?: throw IOException("bad platform answer")

    private fun bytes(m: CborValue.Map, key: Long): ByteArray =
        (m.get(key) as? CborValue.Bytes)?.value() ?: throw IOException("bad platform answer: field $key")
}

/**
 * The mock bank's sandbox controls: open an account, get the login token the platform checks, read
 * the balance. Stands in for "sign in to your bank app"; a real partner app gets these itself.
 */
class MockBank(private val baseUrl: String, private val token: String) {

    data class Account(val balance: Long, val held: Long) {
        val available: Long get() = balance - held
    }

    private val headers get() = mapOf("X-OffGridTap-Partner-Token" to token)

    fun openAccount(customerId: String, balance: Long) {
        val body = JSONObject().put("customerId", customerId).put("balance", balance).toString()
        http("POST", "$baseUrl/dev/accounts", body.toByteArray(), "application/json", headers)
    }

    fun loginToken(customerId: String): String =
        JSONObject(String(http("POST", "$baseUrl/dev/accounts/$customerId/token", ByteArray(0),
            "application/json", headers))).getString("token")

    fun account(customerId: String): Account {
        val j = JSONObject(String(http("GET", "$baseUrl/dev/accounts/$customerId", null, null, headers)))
        return Account(j.getLong("balance"), j.getLong("held"))
    }
}

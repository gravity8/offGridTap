package com.offgridtap.pay

import android.content.ContentResolver
import android.content.SharedPreferences
import android.os.SystemClock
import android.provider.Settings
import com.offgridtap.phone.BlobStore
import com.offgridtap.phone.Clock
import com.offgridtap.protocol.verify.TrustedTime
import java.io.File
import java.io.IOException

/** A wallet or terminal snapshot in app-private storage, replaced atomically. */
class FileBlobStore(private val file: File) : BlobStore {

    @Throws(IOException::class)
    override fun load(): ByteArray? = if (file.exists()) file.readBytes() else null

    @Throws(IOException::class)
    override fun save(snapshot: ByteArray) {
        val tmp = File(file.parentFile, file.name + ".tmp")
        tmp.writeBytes(snapshot)
        if (!tmp.renameTo(file)) {
            throw IOException("could not save ${file.name}")
        }
    }
}

/**
 * Trusted time that never reads the wall clock: the server time received at the last sync plus the
 * monotonic time elapsed since, kept across app restarts. A reboot resets the monotonic clock, so
 * after one there is no trusted time until the phone syncs again (protocol TrustedTime).
 */
class PersistentClock(
    private val prefs: SharedPreferences,
    private val role: String,
    private val resolver: ContentResolver,
) : Clock {

    override fun trustedNow(): Long? {
        if (!prefs.contains("$role.server")) return null
        return TrustedTime.now(
            prefs.getLong("$role.server", 0),
            prefs.getLong("$role.elapsed", 0),
            prefs.getLong("$role.boot", -1),
            SystemClock.elapsedRealtime(),
            bootCount())
    }

    override fun synced(serverTime: Long) {
        prefs.edit()
            .putLong("$role.server", serverTime)
            .putLong("$role.elapsed", SystemClock.elapsedRealtime())
            .putLong("$role.boot", bootCount())
            .apply()
    }

    /** Written into entries for information only; never trusted. */
    override fun wallTime(): Long = System.currentTimeMillis() / 1000

    private fun bootCount(): Long =
        Settings.Global.getInt(resolver, Settings.Global.BOOT_COUNT, 0).toLong()
}

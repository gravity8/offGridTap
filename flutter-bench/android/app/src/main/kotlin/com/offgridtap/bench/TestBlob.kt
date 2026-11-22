package com.offgridtap.bench

import com.offgridtap.protocol.crypto.P256

/**
 * A fixed ~3 KB payload the card phone serves and the reader phone reassembles — the size of a real
 * payment bundle, which must cross NFC in chunks of at most 255 bytes. Both phones embed the same
 * bytes, so the reader can check the round trip by hash.
 */
object TestBlob {
    val BYTES: ByteArray = ByteArray(3000) { ((it * 31 + 7) and 0xFF).toByte() }
    val SHA256: ByteArray = P256.sha256(BYTES)
}

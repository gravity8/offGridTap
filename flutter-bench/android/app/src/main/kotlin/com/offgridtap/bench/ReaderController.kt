package com.offgridtap.bench

import android.app.Activity
import android.nfc.NfcAdapter
import android.nfc.Tag
import android.nfc.tech.IsoDep
import com.offgridtap.protocol.crypto.P256
import com.offgridtap.protocol.nfc.Apdu
import com.offgridtap.protocol.nfc.Chunks
import java.util.Arrays

/**
 * The reader side, standing in for the merchant phone. Puts the NFC hardware in reader mode, and
 * when the card phone appears it SELECTs the AID and pulls the bundle chunk by chunk with the real
 * {@link Chunks.Reassembler}, then checks the bytes against [TestBlob]. This is the merchant SDK's
 * tap-2 pull, minus the payment checks. Results come back through [log] (called off the UI thread,
 * so the lambda marshals to the UI itself).
 */
class ReaderController(private val activity: Activity, private val log: (String) -> Unit) : NfcAdapter.ReaderCallback {

    fun start(): Boolean {
        val adapter = NfcAdapter.getDefaultAdapter(activity) ?: return false
        adapter.enableReaderMode(
            activity, this,
            NfcAdapter.FLAG_READER_NFC_A or NfcAdapter.FLAG_READER_NFC_B or NfcAdapter.FLAG_READER_SKIP_NDEF_CHECK,
            null)
        return true
    }

    fun stop() {
        NfcAdapter.getDefaultAdapter(activity)?.disableReaderMode(activity)
        reset()
    }

    // Kept across contacts: if the link drops at chunk i, the next contact resumes at chunk i.
    // Safe because the card serves the same bytes every time (as the real protocol re-sends the
    // same entry), and the reassembler only accepts chunks in order.
    @Volatile private var partial: Chunks.Reassembler? = null
    @Volatile private var nextChunk = 0

    override fun onTagDiscovered(tag: Tag) {
        val iso = IsoDep.get(tag) ?: return report("tag is not ISO-DEP")
        var i = nextChunk
        try {
            iso.connect()
            iso.timeout = 5000

            val sel = iso.transceive(Apdu.select())
            if (Apdu.statusWord(sel) != Apdu.SW_OK) return report("SELECT failed: 0x%04X".format(Apdu.statusWord(sel)))
            val head = Apdu.responseData(sel)
            if (head.isEmpty() || head[0].toInt() != 1) return report("not an OffGridTap card")

            val r = partial ?: Chunks.Reassembler().also { partial = it; nextChunk = 0 }
            i = nextChunk
            report(if (i == 0) "connected · reading" else "connected again · resuming at chunk ${i + 1}")
            while (i < Chunks.MAX_CHUNKS) {
                val ans = iso.transceive(Apdu.get(Apdu.KIND_BUNDLE, i))
                if (Apdu.statusWord(ans) != Apdu.SW_OK) { reset(); return report("GET chunk ${i + 1} refused — starting over next time") }
                val data = Apdu.responseData(ans)
                if (data.isEmpty()) { reset(); return report("empty answer at chunk ${i + 1}") }
                val last = (data[0].toInt() and 1) != 0
                val chunk = data.copyOfRange(1, data.size)
                when (r.offer(i, last, chunk)) {
                    Chunks.Reassembler.Outcome.COMPLETE -> { val msg = r.message(); val n = i + 1; reset(); return verify(msg, n) }
                    Chunks.Reassembler.Outcome.MORE -> { i++; nextChunk = i }
                    else -> { reset(); return report("reassembly stopped at chunk ${i + 1} — starting over next time") }
                }
            }
            reset()
            report("message needed more than ${Chunks.MAX_CHUNKS} chunks")
        } catch (e: Exception) {
            // Link dropped: keep what we have; the next contact picks up from chunk i.
            report("link lost at chunk ${i + 1} (${e.javaClass.simpleName}) — hold again to resume")
        } finally {
            try { iso.close() } catch (_: Exception) {}
        }
    }

    private fun reset() {
        partial = null
        nextChunk = 0
    }

    private fun verify(message: ByteArray, chunks: Int) {
        val ok = message.size == TestBlob.BYTES.size && Arrays.equals(P256.sha256(message), TestBlob.SHA256)
        if (ok) report("OK — ${message.size} bytes in $chunks chunks, hash matches")
        else report("MISMATCH — got ${message.size} bytes, hash differs")
    }

    private fun report(message: String) = activity.runOnUiThread { log(message) }
}

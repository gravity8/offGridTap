package com.offgridtap.bench

import android.nfc.cardemulation.HostApduService
import android.os.Bundle
import com.offgridtap.protocol.nfc.Apdu
import com.offgridtap.protocol.nfc.Chunks

/**
 * The card side of the NFC transport, standing in for the customer phone. It answers the reader's
 * SELECT, then serves [TestBlob] one chunk per GET using the real protocol codec (Apdu + Chunks) —
 * exactly as the Customer SDK's CardService serves a payment bundle. Runs on its own whenever the
 * other phone's reader selects our AID (F0 4F 47 54 01); independent of Flutter.
 */
class BenchHostApduService : HostApduService() {

    companion object {
        /** Set by MainActivity so the card phone can show what reaches it over NFC. */
        @Volatile var listener: ((String) -> Unit)? = null
    }

    private var chunks: List<ByteArray>? = null

    override fun processCommandApdu(commandApdu: ByteArray?, extras: Bundle?): ByteArray {
        if (commandApdu == null) return Apdu.response(Apdu.SW_WRONG_LENGTH)
        val response = handle(commandApdu)
        return response
    }

    private fun handle(commandApdu: ByteArray): ByteArray {

        val c = try {
            Apdu.parse(commandApdu)
        } catch (e: Apdu.MalformedApduException) {
            return Apdu.response(e.statusWord)
        }

        if (Apdu.isSelect(c)) {
            chunks = Chunks.split(TestBlob.BYTES, Chunks.DEFAULT_CHUNK_SIZE)
            listener?.invoke("card: reader selected us — serving ${chunks!!.size} chunks")
            return Apdu.response(byteArrayOf(1, 1), Apdu.SW_OK)   // status 1 = OffGridTap card, ready
        }
        if (c.cla != Apdu.CLA_PROPRIETARY) return Apdu.response(Apdu.SW_UNKNOWN_CLA)

        if (c.ins == Apdu.INS_GET && c.p1 == Apdu.KIND_BUNDLE) {
            val cs = chunks ?: return Apdu.response(Apdu.SW_WRONG_STATE)
            if (c.p2 < 0 || c.p2 >= cs.size) return Apdu.response(Apdu.SW_BAD_P1_P2)
            val last = c.p2 == cs.size - 1
            if (last) listener?.invoke("card: sent last chunk (${cs.size}/${cs.size})")
            return Apdu.response(Chunks.getAnswer(cs[c.p2], last), Apdu.SW_OK)
        }
        return Apdu.response(Apdu.SW_UNKNOWN_INS)
    }

    override fun onDeactivated(reason: Int) {
        if (chunks != null) listener?.invoke(
            "card: link ended (${if (reason == DEACTIVATION_LINK_LOSS) "phones moved apart" else "reader finished"})")
        chunks = null
    }
}

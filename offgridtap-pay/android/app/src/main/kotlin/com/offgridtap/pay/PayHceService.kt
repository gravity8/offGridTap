package com.offgridtap.pay

import android.nfc.cardemulation.HostApduService
import android.os.Bundle
import com.offgridtap.protocol.nfc.Apdu

/**
 * The payer's card side. Android calls this when the receiver's reader selects the OffGridTap AID;
 * every APDU goes to phone-core's CardService through [Engine]. It answers only while the user is
 * on the Send screen, so a phone in a pocket never responds to a stray reader.
 */
class PayHceService : HostApduService() {

    override fun processCommandApdu(commandApdu: ByteArray?, extras: Bundle?): ByteArray {
        if (commandApdu == null) return Apdu.response(Apdu.SW_WRONG_LENGTH)
        return Engine.get(this).processApdu(commandApdu)
    }

    override fun onDeactivated(reason: Int) {
        Engine.get(this).onCardDeactivated()
    }
}

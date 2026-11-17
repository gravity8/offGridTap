package com.offgridtap.protocol.verify;

import com.offgridtap.protocol.message.PaymentRequest;
import com.offgridtap.protocol.message.Signed;

/**
 * What the merchant phone remembers about one request it issued. The merchant SDK persists this;
 * the verifier only reads it.
 */
public final class RequestState {

    private final PaymentRequest request;
    private final Signed acceptedEntry;
    private final Signed storedAcceptance;

    private RequestState(PaymentRequest request, Signed acceptedEntry, Signed storedAcceptance) {
        this.request = request;
        this.acceptedEntry = acceptedEntry;
        this.storedAcceptance = storedAcceptance;
    }

    /** Issued and still waiting for an entry. */
    public static RequestState open(PaymentRequest request) {
        return new RequestState(request, null, null);
    }

    /** Already accepted: the entry it accepted and the acceptance record it signed. */
    public static RequestState accepted(PaymentRequest request, Signed entry, Signed acceptance) {
        return new RequestState(request, entry, acceptance);
    }

    public PaymentRequest request() {
        return request;
    }

    public boolean isAccepted() {
        return acceptedEntry != null;
    }

    Signed acceptedEntry() {
        return acceptedEntry;
    }

    Signed storedAcceptance() {
        return storedAcceptance;
    }

    /** Finds the merchant's state for a request ID; null if unknown, expired or cancelled. */
    public interface Lookup {
        RequestState find(byte[] requestId);
    }
}

package com.offgridtap.phone;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import org.junit.jupiter.api.Test;

/**
 * The merchant terminal must not keep payment requests for ever: a request older than the window a
 * batch can still be used offline (48 h since its last stamp) can never be accepted again, and a
 * busy POS must not grow its saved state without bound. Both are enforced by {@code prune}.
 */
class MerchantTerminalPruneTest {

    /** Maps a stored "created at" (here the value itself) to its time. */
    private static LinkedHashMap<String, Long> map(long... createdAt) {
        LinkedHashMap<String, Long> m = new LinkedHashMap<>();
        for (int i = 0; i < createdAt.length; i++) {
            m.put("k" + i, createdAt[i]);
        }
        return m;
    }

    @Test
    void dropsRequestsOlderThanTheRetentionWindow() {
        long now = 1_000_000;
        LinkedHashMap<String, Long> m = map(now - (MerchantTerminal.REQUEST_RETENTION_SECONDS + 1), now - 100);
        MerchantTerminal.prune(m, Long::longValue, now, MerchantTerminal.REQUEST_RETENTION_SECONDS,
                MerchantTerminal.MAX_REQUESTS);
        assertFalse(m.containsKey("k0"), "the stale request is dropped");
        assertTrue(m.containsKey("k1"), "a recent request is kept");
    }

    @Test
    void keepsRequestsExactlyAtTheRetentionBoundary() {
        long now = 1_000_000;
        LinkedHashMap<String, Long> m = map(now - MerchantTerminal.REQUEST_RETENTION_SECONDS);
        MerchantTerminal.prune(m, Long::longValue, now, MerchantTerminal.REQUEST_RETENTION_SECONDS,
                MerchantTerminal.MAX_REQUESTS);
        assertTrue(m.containsKey("k0"), "exactly at the boundary is not yet stale");
    }

    @Test
    void withoutTrustedTimeDoesNotAgePruneButStillCaps() {
        LinkedHashMap<String, Long> m = new LinkedHashMap<>();
        for (int i = 0; i < 5; i++) {
            m.put("k" + i, 0L); // ancient, but no trusted time to judge age
        }
        MerchantTerminal.prune(m, Long::longValue, null, MerchantTerminal.REQUEST_RETENTION_SECONDS, 3);
        assertEquals(3, m.size(), "no age prune without trusted time, but the cap still holds");
    }

    @Test
    void capEvictsTheOldestFirst() {
        long now = 1_000_000;
        LinkedHashMap<String, Long> m = map(now - 3, now - 2, now - 1); // all recent, insertion order
        MerchantTerminal.prune(m, Long::longValue, now, MerchantTerminal.REQUEST_RETENTION_SECONDS, 2);
        assertFalse(m.containsKey("k0"), "the oldest (first inserted) is evicted");
        assertEquals(List.of("k1", "k2"), new ArrayList<>(m.keySet()));
    }

    @Test
    void underCapAndFreshIsUnchanged() {
        long now = 1_000_000;
        LinkedHashMap<String, Long> m = map(now - 1, now - 2);
        MerchantTerminal.prune(m, Long::longValue, now, MerchantTerminal.REQUEST_RETENTION_SECONDS,
                MerchantTerminal.MAX_REQUESTS);
        assertEquals(2, m.size());
    }
}

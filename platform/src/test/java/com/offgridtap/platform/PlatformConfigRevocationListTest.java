package com.offgridtap.platform;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;

import com.offgridtap.platform.PlatformConfig.CachedRevocationList;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.time.ZoneId;
import java.util.Set;
import java.util.function.Supplier;
import org.junit.jupiter.api.Test;

/**
 * The cached Google revocation list must fail closed. A device's attestation is only trustworthy
 * if we can still tell whether its key was revoked; a list we could not refresh for too long can
 * no longer answer that, so verification must stop rather than trust a possibly-revoked device.
 */
class PlatformConfigRevocationListTest {

    /** A clock the test moves by hand. */
    private static final class MovableClock extends Clock {
        private Instant now = Instant.parse("2026-11-21T00:00:00Z");

        void advance(Duration d) {
            now = now.plus(d);
        }

        @Override
        public Instant instant() {
            return now;
        }

        @Override
        public ZoneId getZone() {
            return ZoneId.of("UTC");
        }

        @Override
        public Clock withZone(ZoneId zone) {
            return this;
        }
    }

    /** A fetch that counts calls and can be switched to fail. */
    private static final class Fetch implements Supplier<Set<String>> {
        private final Set<String> value;
        boolean failing;
        int calls;

        Fetch(Set<String> value) {
            this.value = value;
        }

        @Override
        public Set<String> get() {
            calls++;
            if (failing) {
                throw new RuntimeException("web fetch down");
            }
            return value;
        }
    }

    @Test
    void failsClosedWhenItHasNeverBeenFetched() {
        Fetch fetch = new Fetch(Set.of("aa"));
        fetch.failing = true;
        CachedRevocationList list = new CachedRevocationList(new MovableClock(), fetch);
        assertThrows(IllegalStateException.class, list::get);
    }

    @Test
    void servesTheCachedListBetweenRefreshesWithoutRefetching() {
        Fetch fetch = new Fetch(Set.of("aa"));
        MovableClock clock = new MovableClock();
        CachedRevocationList list = new CachedRevocationList(clock, fetch);
        list.get(); // first call fetches
        int afterFirst = fetch.calls;
        clock.advance(Duration.ofMinutes(30));
        list.get();
        assertEquals(afterFirst, fetch.calls, "no refetch within the refresh interval");
    }

    @Test
    void keepsServingTheLastGoodListWhenRefreshFailsWithinMaxAge() {
        Fetch fetch = new Fetch(Set.of("aa"));
        MovableClock clock = new MovableClock();
        CachedRevocationList list = new CachedRevocationList(clock, fetch);
        assertEquals(Set.of("aa"), list.get());
        clock.advance(Duration.ofHours(2));
        fetch.failing = true;
        assertEquals(Set.of("aa"), list.get(), "a failed refresh still serves the last good list for now");
    }

    @Test
    void failsClosedOnceTheListIsOlderThanMaxAge() {
        Fetch fetch = new Fetch(Set.of("aa"));
        MovableClock clock = new MovableClock();
        CachedRevocationList list = new CachedRevocationList(clock, fetch);
        assertEquals(Set.of("aa"), list.get());
        clock.advance(Duration.ofHours(25));
        fetch.failing = true;
        assertThrows(IllegalStateException.class, list::get, "too old to trust");
    }

    @Test
    void doesNotRefetchMoreOftenThanTheRetryIntervalWhileFailing() {
        Fetch fetch = new Fetch(Set.of("aa"));
        MovableClock clock = new MovableClock();
        CachedRevocationList list = new CachedRevocationList(clock, fetch);
        list.get();
        clock.advance(Duration.ofHours(2)); // now stale
        fetch.failing = true;
        list.get();
        int afterFirstFailure = fetch.calls;
        list.get(); // immediately again
        assertEquals(afterFirstFailure, fetch.calls, "no fetch attempt again within the retry interval");
    }
}

package com.offgridtap.simulator;

import com.offgridtap.phone.Clock;

/** Simulated time shared by every phone and the platform. */
public final class World {

    private long now;

    public World(long start) {
        this.now = start;
    }

    public synchronized long now() {
        return now;
    }

    public synchronized void advance(long seconds) {
        now += seconds;
    }

    /** A phone's clock: trusted time only between a sync and the next reboot. */
    public Phone clock() {
        return new Phone();
    }

    public final class Phone implements Clock {
        private boolean synced;

        @Override
        public synchronized Long trustedNow() {
            return synced ? now() : null;
        }

        @Override
        public synchronized void synced(long serverTime) {
            synced = true;
        }

        @Override
        public long wallTime() {
            return now();
        }

        /** The monotonic clock restarts: no trusted time until the next sync. */
        public synchronized void reboot() {
            synced = false;
        }
    }
}

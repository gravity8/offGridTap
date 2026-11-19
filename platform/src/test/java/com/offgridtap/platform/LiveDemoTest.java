package com.offgridtap.platform;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.offgridtap.platform.settlement.SettlementWorker;
import com.offgridtap.simulator.LiveDemo;
import java.io.ByteArrayOutputStream;
import java.io.PrintStream;
import java.nio.charset.StandardCharsets;
import java.time.Instant;
import java.util.List;
import java.util.concurrent.atomic.AtomicBoolean;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;

/**
 * The end-of-Phase-3 demo, {@code sim demo --live}, against the real platform and mock bank:
 * hold → offline payment → claim → capture → payout → CLOSE → release, from simulators only.
 * Tests switch the scheduled worker off, so a thread here plays its part.
 */
class LiveDemoTest extends PlatformTestSupport {

    @Autowired
    SettlementWorker worker;

    @Test
    void fullModelCDemoRunsAgainstTheRealPlatform() throws Exception {
        AtomicBoolean running = new AtomicBoolean(true);
        Thread scheduler = new Thread(() -> {
            while (running.get()) {
                worker.drain(Instant.now());
                try {
                    Thread.sleep(100);
                } catch (InterruptedException e) {
                    return;
                }
            }
        });
        scheduler.start();
        ByteArrayOutputStream out = new ByteArrayOutputStream();
        try {
            new LiveDemo(platformUrl(), bankUrl, new PrintStream(out, true, StandardCharsets.UTF_8)).run();
        } finally {
            running.set(false);
            scheduler.join();
        }
        String story = out.toString(StandardCharsets.UTF_8);
        assertTrue(story.contains("Done: customer charged ₦4,000 once"), story);
        assertEquals(List.of(), invariants.violations());
    }
}

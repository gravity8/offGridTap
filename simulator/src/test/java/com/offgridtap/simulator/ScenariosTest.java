package com.offgridtap.simulator;

import java.util.stream.Stream;
import org.junit.jupiter.api.DynamicTest;
import org.junit.jupiter.api.TestFactory;

/** Runs every scenario from {@link Scenarios} as its own test. */
class ScenariosTest {

    @TestFactory
    Stream<DynamicTest> scenarios() {
        return Scenarios.all().stream()
                .map(s -> DynamicTest.dynamicTest(s.name() + ": " + s.claim(), s::run));
    }
}

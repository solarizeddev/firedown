package com.solarized.firedown.geckoview;

import static org.junit.Assert.assertEquals;

import org.junit.Test;

import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collections;
import java.util.List;

public class ExtensionsReadyTest {

    private final List<Runnable> timers = new ArrayList<>();
    private final List<String> loads = new ArrayList<>();
    private final ExtensionsReady gate = new ExtensionsReady((ms, r) -> {
        assertEquals(ExtensionsReady.CAP_MS, ms);
        timers.add(r);
    });

    private void load(String url) {
        gate.run(() -> loads.add(url));
    }

    @Test
    public void heldUntilEveryEnabledExtensionReported() {
        load("a");
        gate.expect(Arrays.asList("catcher", "ublock"));
        gate.ready("catcher");
        assertEquals(Collections.emptyList(), loads);
        gate.ready("ublock");
        assertEquals(Collections.singletonList("a"), loads);
        load("b");
        assertEquals(Arrays.asList("a", "b"), loads);
    }

    @Test
    public void readyBeforeTheListIsKnownCounts() {
        gate.ready("catcher");
        load("a");
        assertEquals(Collections.emptyList(), loads);
        gate.expect(Collections.singletonList("catcher"));
        assertEquals(Collections.singletonList("a"), loads);
    }

    @Test
    public void capOpensOnceAndKeepsTheOrder() {
        load("a");
        load("b");
        assertEquals(1, timers.size());
        timers.get(0).run();
        assertEquals(Arrays.asList("a", "b"), loads);
        gate.expect(Collections.singletonList("late"));
        gate.ready("late");
        timers.get(0).run();
        assertEquals(Arrays.asList("a", "b"), loads);
    }

    @Test
    public void nothingIsHeldOnceTheExtensionsAreUp() {
        gate.expect(Collections.singletonList("catcher"));
        gate.ready("catcher");
        load("a");
        assertEquals(Collections.singletonList("a"), loads);
        assertEquals(0, timers.size());
    }
}

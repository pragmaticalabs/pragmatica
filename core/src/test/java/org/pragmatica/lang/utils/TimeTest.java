package org.pragmatica.lang.utils;

import java.lang.reflect.Modifier;
import java.util.Arrays;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicReference;

import org.junit.jupiter.api.Test;

import static org.assertj.core.api.Assertions.assertThat;


/// This module has no `testing` library on its class path, as a production program has not.
class TimeTest {
    @Test
    void control_withoutAProvider_isTheSystemClock() {
        assertThat(Time.control()).isNull();

        var before = System.nanoTime();
        var now = Time.nanos();

        assertThat(now).isBetween(before, System.nanoTime());
        assertThat(Math.abs(Time.millis() - System.currentTimeMillis())).isLessThan(TimeUnit.SECONDS.toMillis(1));
    }

    @Test
    void time_offersNoWayToChangeTheClock() throws NoSuchFieldException {
        assertThat(Modifier.isFinal(Time.class.getDeclaredField("CONTROL")
                                              .getModifiers())).isTrue();
        assertThat(Arrays.stream(Time.class.getDeclaredMethods())
                         .filter(method -> Arrays.asList(method.getParameterTypes())
                                                 .contains(Time.Control.class))).isEmpty();
    }

    @Test
    void start_namedThread_runsTheTask() throws InterruptedException {
        var seen = new AtomicReference<String>();
        var thread = Time.start("named", () -> seen.set(Thread.currentThread()
                                                              .getName()));

        thread.join();

        assertThat(seen.get()).isEqualTo("named");
    }
}

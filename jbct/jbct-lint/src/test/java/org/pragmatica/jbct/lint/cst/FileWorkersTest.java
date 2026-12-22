package org.pragmatica.jbct.lint.cst;

import java.time.Duration;
import java.util.List;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.stream.IntStream;

import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;


/// The contract of [FileWorkers] (#4336): list order, the first failure in list order, and threads that end with the call.
class FileWorkersTest {
    private static final List<Integer> ITEMS = IntStream.range(0, 20).boxed().toList();

    private final Set<Thread> used = ConcurrentHashMap.newKeySet();

    /// The first item finishes only after every other item has.
    @Test
    void inOrder_joinsInListOrder_whenTheFirstItemFinishesLast() {
        var others = new CountDownLatch(ITEMS.size() - 1);

        assertEquals(ITEMS.stream().map(item -> "r" + item).toList(),
                     FileWorkers.inOrder(ITEMS, 4, item -> firstAfter(others, item)));
    }

    private static String firstAfter(CountDownLatch others, int item) {
        if (item == 0) {
            await(others);
        } else {
            others.countDown();
        }

        return "r" + item;
    }

    /// Item 9 has thrown before item 3 does.
    @Test
    void inOrder_throwsTheFirstFailureInListOrder_asTheActionThrewIt() {
        var laterThrew = new CountDownLatch(1);
        var first = new IllegalArgumentException("item 3");
        var thrown = assertThrows(IllegalArgumentException.class,
                                  () -> FileWorkers.inOrder(ITEMS, 8, item -> failing(item, laterThrew, first)));

        assertSame(first, thrown);
    }

    private static int failing(int item, CountDownLatch laterThrew, RuntimeException first) {
        if (item == 9) {
            laterThrew.countDown();

            throw new IllegalStateException("item 9");
        }

        if (item == 3) {
            await(laterThrew);

            throw first;
        }

        return item;
    }

    /// The failure interrupts the items still running: what they then throw is not what the caller gets.
    @Test
    void inOrder_throwsTheFirstFailureInListOrder_notWhatAnInterruptedItemThrows() {
        var running = new CountDownLatch(1);
        var interrupted = new AtomicBoolean();
        var first = new IllegalArgumentException("item 0");
        var thrown = assertThrows(IllegalArgumentException.class,
                                  () -> FileWorkers.inOrder(List.of(0, 1),
                                                            2,
                                                            item -> failingOrInterrupted(item,
                                                                                         running,
                                                                                         interrupted,
                                                                                         first)));

        assertSame(first, thrown);
        assertTrue(interrupted.get(), "the running item was not interrupted");
    }

    private static int failingOrInterrupted(int item,
                                            CountDownLatch running,
                                            AtomicBoolean interrupted,
                                            RuntimeException first) {
        if (item == 0) {
            await(running);

            throw first;
        }

        running.countDown();
        try {
            new CountDownLatch(1).await(30, TimeUnit.SECONDS);
        } catch (InterruptedException e) {
            interrupted.set(true);

            throw new IllegalStateException("interrupted", e);
        }

        return item;
    }

    @Test
    void inOrder_throwsAnErrorAsItIs() {
        var error = new StackOverflowError("deep");
        var thrown = assertThrows(StackOverflowError.class,
                                  () -> FileWorkers.inOrder(ITEMS,
                                                            4,
                                                            _ -> {
                                                                throw error;
                                                            }));

        assertSame(error, thrown);
    }

    @Test
    void inOrder_endsItsThreads_whenItReturns() {
        FileWorkers.inOrder(ITEMS, 4, this::recorded);
        assertAllEnded();
    }

    /// The failure comes while another item is still running: that item is awaited, and none of the many left starts.
    @Test
    void inOrder_endsItsThreads_whenAnItemFails() {
        var running = new CountDownLatch(1);
        var release = new CountDownLatch(1);
        var started = ConcurrentHashMap.<Integer> newKeySet();

        assertThrows(IllegalStateException.class,
                     () -> FileWorkers.inOrder(IntStream.range(0, 10_000).boxed().toList(),
                                               2,
                                               item -> failingBesideABlockedItem(item, running, release, started)));
        assertAllEnded();
        assertTrue(started.size() < 10_000, "every item was started after the failure");
    }

    /// Every item but the first stays until it is interrupted. One that is never interrupted gives up and releases the
    /// rest, so that the test fails instead of hanging.
    private int failingBesideABlockedItem(int item,
                                          CountDownLatch running,
                                          CountDownLatch release,
                                          Set<Integer> started) {
        recorded(item);
        started.add(item);
        if (item == 0) {
            await(running);

            throw new IllegalStateException("item 0");
        }

        running.countDown();
        blockUntilInterrupted(release);

        return item;
    }

    private static void blockUntilInterrupted(CountDownLatch release) {
        try {
            if (!release.await(10, TimeUnit.SECONDS)) {
                release.countDown();
            }
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
        }
    }

    @Test
    void inOrder_usesNoMoreThreadsThanAsked_andNamesThem() {
        FileWorkers.inOrder(ITEMS, 3, this::recorded);
        assertTrue(used.size() <= 3, "threads used: " + used.size());
        assertTrue(used.stream().allMatch(thread -> thread.getName()
                                                          .startsWith(FileWorkers.THREAD_PREFIX)));
    }

    @Test
    void inOrder_staysOnTheCallersThread_forOneThread() {
        assertEquals(ITEMS, FileWorkers.inOrder(ITEMS, 1, this::recorded));
        assertEquals(Set.of(Thread.currentThread()),
                     used);
    }

    @Test
    void inOrder_returnsNothing_forNoItems() {
        assertEquals(List.of(), FileWorkers.inOrder(List.<Integer> of(), 4, this::recorded));
    }

    private int recorded(int item) {
        used.add(Thread.currentThread());

        return item;
    }

    private void assertAllEnded() {
        assertFalse(used.isEmpty());
        assertFalse(used.contains(Thread.currentThread()));
        assertTrue(used.stream().allMatch(FileWorkersTest::ends),
                   "a thread of the pool is still alive: " + used);
    }

    /// A terminated pool runs nothing more, yet its last thread may be a moment away from having exited.
    private static boolean ends(Thread thread) {
        try {
            return thread.join(Duration.ofSeconds(5));
        } catch (InterruptedException e) {
            throw new IllegalStateException(e);
        }
    }

    private static void await(CountDownLatch latch) {
        try {
            assertTrue(latch.await(30, TimeUnit.SECONDS), "the other items did not run beside this one");
        } catch (InterruptedException e) {
            throw new IllegalStateException(e);
        }
    }
}

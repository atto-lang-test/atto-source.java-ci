package dev.oreslang.runtime;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotSame;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.junit.jupiter.api.Assertions.fail;

import java.util.ArrayList;
import java.util.List;
import java.util.Random;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.LinkedBlockingQueue;
import java.util.concurrent.ThreadPoolExecutor;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicIntegerArray;
import java.util.concurrent.atomic.AtomicReference;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

/**
 * Idle soft lanes take a turn that is queued behind a busy lane once it has
 * waited the steal grace; the turn still runs exactly once.
 */
final class ActorLaneIdleStealTest {
    private static final int CAPACITY = 1_024;

    private static ActorAffinityDispatcher lanes(int parallelism, long graceNanos,
            List<Thread> laneThreads) {
        return lanes(parallelism, graceNanos, laneThreads, false);
    }

    private static ActorAffinityDispatcher lanes(int parallelism, long graceNanos,
            List<Thread> laneThreads, boolean demandGrowth) {
        return new ActorAffinityDispatcher(parallelism, CAPACITY, new int[0], lane -> {
            ThreadPoolExecutor pool = new ThreadPoolExecutor(1, 1, 0L, TimeUnit.MILLISECONDS,
                    new LinkedBlockingQueue<>(CAPACITY), r -> {
                        Thread thread = Thread.ofPlatform().daemon(true)
                                .name("steal-test-lane-" + lane).unstarted(r);
                        synchronized (laneThreads) {
                            while (laneThreads.size() <= lane) laneThreads.add(null);
                            laneThreads.set(lane, thread);
                        }
                        return thread;
                    });
            if (!demandGrowth) pool.prestartAllCoreThreads();
            return pool;
        }, demandGrowth, graceNanos);
    }

    private static void close(ExecutorService lanes) throws InterruptedException {
        lanes.shutdownNow();
        assertTrue(lanes.awaitTermination(10, TimeUnit.SECONDS));
    }

    private static Runnable blocker(CountDownLatch entered, CountDownLatch release) {
        return () -> {
            entered.countDown();
            try {
                release.await();
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
            }
        };
    }

    @Test
    void aTurnQueuedBehindABlockedLaneRunsOnAnIdleLaneAfterTheGrace() throws Exception {
        List<Thread> threads = new ArrayList<>();
        ActorAffinityDispatcher lanes = lanes(2, TimeUnit.MICROSECONDS.toNanos(200), threads);
        CountDownLatch release = new CountDownLatch(1);
        try {
            CountDownLatch entered = new CountDownLatch(1);
            lanes.executeOnLane(0, blocker(entered, release));
            assertTrue(entered.await(5, TimeUnit.SECONDS));
            AtomicReference<Thread> ranOn = new AtomicReference<>();
            AtomicInteger runs = new AtomicInteger();
            CountDownLatch ran = new CountDownLatch(1);
            long start = System.nanoTime();
            lanes.executeOnLane(0, () -> {
                runs.incrementAndGet();
                ranOn.set(Thread.currentThread());
                ran.countDown();
            });
            assertTrue(ran.await(5, TimeUnit.SECONDS), "turn stranded behind a blocked lane");
            assertTrue(System.nanoTime() - start < TimeUnit.SECONDS.toNanos(2));
            assertSame(threads.get(1), ranOn.get(), "an idle lane takes the turn");
            // The thief counts the steal after the turn that woke this thread.
            long counted = System.nanoTime() + TimeUnit.SECONDS.toNanos(5);
            while (lanes.steals() == 0 && System.nanoTime() < counted) Thread.onSpinWait();
            assertEquals(1, lanes.steals());
            release.countDown();
            Thread.sleep(50); // the home lane now reaches the original entry
            assertEquals(1, runs.get(), "the original queue entry must not run it again");
            assertEquals(CAPACITY, lanes.availableQueueSlots());
            assertEquals(0, lanes.outstandingTurns());
        } finally {
            release.countDown();
            close(lanes);
        }
    }

    @Test
    void aTurnWhoseHomeLaneIsIdleStaysHomeAndSendsNoProbe() throws Exception {
        List<Thread> threads = new ArrayList<>();
        // Longer than any OS delay in waking the home lane; on a busy machine
        // that delay alone can exceed a microsecond grace and allow a real steal.
        ActorAffinityDispatcher lanes = lanes(4, TimeUnit.SECONDS.toNanos(5), threads);
        try {
            for (int i = 0; i < 200; i++) {
                AtomicReference<Thread> ranOn = new AtomicReference<>();
                CountDownLatch ran = new CountDownLatch(1);
                lanes.executeOnLane(2, () -> {
                    ranOn.set(Thread.currentThread());
                    ran.countDown();
                });
                assertTrue(ran.await(5, TimeUnit.SECONDS));
                assertSame(threads.get(2), ranOn.get());
            }
            assertEquals(0, lanes.steals());
        } finally {
            close(lanes);
        }
    }

    @Test
    void stealingDisabledLeavesTheTurnOnItsHomeLane() throws Exception {
        List<Thread> threads = new ArrayList<>();
        ActorAffinityDispatcher lanes = lanes(2, -1L, threads);
        CountDownLatch release = new CountDownLatch(1);
        try {
            CountDownLatch entered = new CountDownLatch(1);
            lanes.executeOnLane(0, blocker(entered, release));
            assertTrue(entered.await(5, TimeUnit.SECONDS));
            AtomicReference<Thread> ranOn = new AtomicReference<>();
            CountDownLatch ran = new CountDownLatch(1);
            lanes.executeOnLane(0, () -> {
                ranOn.set(Thread.currentThread());
                ran.countDown();
            });
            assertTrue(!ran.await(100, TimeUnit.MILLISECONDS), "ran before its home lane was free");
            release.countDown();
            assertTrue(ran.await(5, TimeUnit.SECONDS));
            assertSame(threads.get(0), ranOn.get());
            assertEquals(0, lanes.steals());
        } finally {
            release.countDown();
            close(lanes);
        }
    }

    @Test
    void aTurnQueuedWhileEveryLaneWasBusyRunsOnTheFirstLaneToGoIdle() throws Exception {
        List<Thread> threads = new ArrayList<>();
        ActorAffinityDispatcher lanes = lanes(2, TimeUnit.MICROSECONDS.toNanos(50), threads);
        CountDownLatch release = new CountDownLatch(1);
        CountDownLatch releaseOther = new CountDownLatch(1);
        try {
            CountDownLatch entered = new CountDownLatch(2);
            lanes.executeOnLane(0, blocker(entered, release));
            lanes.executeOnLane(1, blocker(entered, releaseOther));
            assertTrue(entered.await(5, TimeUnit.SECONDS));
            // No lane is idle now, so nothing can be offered these turns yet.
            List<Thread> ranOn = java.util.Collections.synchronizedList(new ArrayList<>());
            CountDownLatch ran = new CountDownLatch(3);
            for (int i = 0; i < 3; i++) {
                lanes.executeOnLane(0, () -> {
                    ranOn.add(Thread.currentThread());
                    ran.countDown();
                });
            }
            assertEquals(3, ran.getCount());
            releaseOther.countDown();
            assertTrue(ran.await(5, TimeUnit.SECONDS), "turns stranded behind a blocked lane");
            assertEquals(1, release.getCount(), "lane 0 is still blocked");
            for (Thread thread : ranOn) assertSame(threads.get(1), thread);
        } finally {
            release.countDown();
            releaseOther.countDown();
            close(lanes);
        }
    }

    @Test
    void aProbeWhoseLaneGetsItsOwnWorkRunsThatFirstAndThenTakesTheTurn() throws Exception {
        List<Thread> threads = new ArrayList<>();
        // A long grace makes the race deterministic: lane 1's own turn arrives
        // while its probe is still waiting.
        ActorAffinityDispatcher lanes = lanes(2, TimeUnit.MILLISECONDS.toNanos(300), threads);
        CountDownLatch release = new CountDownLatch(1);
        try {
            CountDownLatch entered = new CountDownLatch(1);
            lanes.executeOnLane(0, blocker(entered, release));
            assertTrue(entered.await(5, TimeUnit.SECONDS));
            List<String> order = java.util.Collections.synchronizedList(new ArrayList<>());
            AtomicReference<Thread> ranOn = new AtomicReference<>();
            CountDownLatch ran = new CountDownLatch(1);
            lanes.executeOnLane(0, () -> {
                order.add("waiting");
                ranOn.set(Thread.currentThread());
                ran.countDown();
            });
            lanes.executeOnLane(1, () -> order.add("own"));
            assertTrue(ran.await(5, TimeUnit.SECONDS), "turn stranded behind a blocked lane");
            assertEquals(1, release.getCount(), "lane 0 is still blocked");
            assertEquals(List.of("own", "waiting"), order, "a lane runs its own work before it steals");
            assertSame(threads.get(1), ranOn.get());
        } finally {
            release.countDown();
            close(lanes);
        }
    }

    @ParameterizedTest(name = "demandGrowth {0}")
    @ValueSource(booleans = {false, true})
    void noTurnWaitsForABlockedLaneWhateverTheSubmissionTiming(boolean demandGrowth) throws Exception {
        final int submitters = 3;
        for (int round = 0; round < 150; round++) {
            ActorAffinityDispatcher lanes = lanes(3, TimeUnit.MICROSECONDS.toNanos(20),
                    new ArrayList<>(), demandGrowth);
            CountDownLatch release = new CountDownLatch(1);
            List<Thread> threads = new ArrayList<>();
            try {
                CountDownLatch ran = new CountDownLatch(submitters * 20);
                CountDownLatch entered = new CountDownLatch(1);
                java.util.concurrent.CyclicBarrier start =
                        new java.util.concurrent.CyclicBarrier(submitters + 1);
                for (int i = 0; i < submitters; i++) {
                    long seed = round * 31L + i;
                    Thread thread = Thread.ofPlatform().daemon(true).start(() -> {
                        Random random = new Random(seed);
                        try {
                            start.await();
                        } catch (Exception e) {
                            throw new IllegalStateException(e);
                        }
                        for (int turn = 0; turn < 20; turn++) {
                            lanes.executeOnLane(random.nextInt(3), ran::countDown);
                        }
                    });
                    threads.add(thread);
                }
                start.await();
                lanes.executeOnLane(0, blocker(entered, release));
                assertTrue(entered.await(5, TimeUnit.SECONDS));
                assertTrue(ran.await(5, TimeUnit.SECONDS), "round " + round + ": "
                        + ran.getCount() + " turns stranded behind a blocked lane");
            } finally {
                release.countDown();
                for (Thread thread : threads) thread.join();
                close(lanes);
            }
        }
    }

    @ParameterizedTest(name = "seed {0}")
    @ValueSource(longs = {1L, 8L, 64L, 2_048L, 99_991L})
    void everyTurnRunsExactlyOnceAndAccountingReturnsToZero(long seed) throws Exception {
        Random random = new Random(seed);
        final int parallelism = 4;
        final int turns = 3_000;
        ActorAffinityDispatcher lanes = lanes(parallelism, TimeUnit.MICROSECONDS.toNanos(30),
                new ArrayList<>());
        AtomicIntegerArray runs = new AtomicIntegerArray(turns);
        try {
            for (int i = 0; i < turns; i++) {
                int id = i;
                long spin = random.nextInt(10) == 0 ? random.nextInt(500_000) : random.nextInt(2_000);
                Runnable turn = () -> {
                    runs.incrementAndGet(id);
                    long until = System.nanoTime() + spin;
                    while (System.nanoTime() < until) Thread.onSpinWait();
                };
                int home = random.nextInt(parallelism);
                while (true) {
                    try {
                        lanes.executeOnLane(home, turn);
                        break;
                    } catch (java.util.concurrent.RejectedExecutionException full) {
                        Thread.sleep(1); // bounded queue: back off, as a producer would
                    }
                }
            }
            long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(60);
            while (lanes.outstandingTurns() > 0 && System.nanoTime() < deadline) Thread.sleep(5);
            Thread.sleep(20); // late duplicates would land here
            for (int i = 0; i < turns; i++) {
                if (runs.get(i) != 1) fail("seed " + seed + ": turn " + i + " ran " + runs.get(i) + " times");
            }
            assertEquals(0, lanes.outstandingTurns(), "seed " + seed);
            assertEquals(CAPACITY, lanes.availableQueueSlots(), "seed " + seed + ": leaked queue slots");
        } finally {
            close(lanes);
        }
    }

    @Test
    void shutdownNowReturnsEachUnrunTurnOnceAndIgnoresProbes() throws Exception {
        List<Thread> threads = new ArrayList<>();
        ActorAffinityDispatcher lanes = lanes(3, TimeUnit.SECONDS.toNanos(5), threads);
        CountDownLatch release = new CountDownLatch(1);
        CountDownLatch entered = new CountDownLatch(1);
        lanes.executeOnLane(0, blocker(entered, release));
        assertTrue(entered.await(5, TimeUnit.SECONDS));
        AtomicInteger ran = new AtomicInteger();
        List<Runnable> queued = new ArrayList<>();
        for (int i = 0; i < 6; i++) {
            Runnable turn = ran::incrementAndGet;
            queued.add(turn);
            lanes.executeOnLane(0, turn); // each sends a probe to an idle lane
        }
        List<Runnable> abandoned = lanes.shutdownNow();
        release.countDown();
        assertTrue(lanes.awaitTermination(10, TimeUnit.SECONDS));
        assertEquals(6, abandoned.size(), "every unrun turn exactly once, no probe objects");
        for (Runnable turn : queued) assertTrue(abandoned.contains(turn));
        assertEquals(0, ran.get());
        assertNotSame(null, threads.get(0));
    }
}

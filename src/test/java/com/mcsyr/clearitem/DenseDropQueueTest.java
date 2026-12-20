package com.mcsyr.clearitem;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertTrue;

import java.util.ArrayList;
import java.util.List;

import org.junit.Test;

public class DenseDropQueueTest {

    /** 假时钟，按毫秒推进 */
    private static final class FakeClock implements DenseDropQueue.Nanos {
        private long millis;

        private FakeClock(long millis) {
            this.millis = millis;
        }

        @Override
        public long now() {
            return millis * 1000000L;
        }
    }

    /** 记录被复核的区块，并按需推进假时钟 */
    private static final class Recorder implements DenseDropQueue.Handler {
        private final List<String> keys = new ArrayList<>();
        private final FakeClock clock;
        private final long costMillis;

        private Recorder(FakeClock clock, long costMillis) {
            this.clock = clock;
            this.costMillis = costMillis;
        }

        @Override
        public void run(String key, org.bukkit.World world, int chunkX, int chunkZ) {
            keys.add(key);
            clock.millis += costMillis;
        }
    }

    @Test
    public void duplicateOfferIsIgnored() {
        FakeClock clock = new FakeClock(0L);
        DenseDropQueue queue = new DenseDropQueue(clock);
        assertTrue(queue.offer("w:0:0", null, 0, 0, 0L, 0L));
        assertFalse("the same chunk is queued only once", queue.offer("w:0:0", null, 0, 0, 0L, 0L));
        assertEquals(1, queue.size());
    }

    @Test
    public void drainRespectsPerTickLimit() {
        FakeClock clock = new FakeClock(0L);
        DenseDropQueue queue = new DenseDropQueue(clock);
        Recorder recorder = new Recorder(clock, 0L);
        for (int index = 0; index < 20; ++index) {
            queue.offer("w:0:" + index, null, 0, index, 0L, 0L);
        }
        assertEquals(16, queue.drain(1L, 16, 1000000000L, recorder));
        assertEquals(16, recorder.keys.size());
        assertEquals(4, queue.size());
        assertEquals(4, queue.drain(2L, 16, 1000000000L, recorder));
        assertEquals(0, queue.size());
        assertTrue(queue.isEmpty());
    }

    @Test
    public void rotatingDeferredChunksAlsoConsumesBudget() {
        long[] elapsed = {0};
        DenseDropQueue queue = new DenseDropQueue(() -> elapsed[0]++);
        Recorder recorder = new Recorder(new FakeClock(0L), 0L);
        queue.offer("later", null, 0, 1, 1L, 6L);
        queue.offer("due", null, 0, 0, 1L, 1L);
        assertEquals(0, queue.drain(1L, 16, 1L, recorder));
        assertEquals(2, queue.size());
        assertEquals(1, queue.drain(2L, 16, 1L, recorder));
        assertEquals("due", recorder.keys.get(0));
        assertEquals(1, queue.drain(6L, 16, 1L, recorder));
        assertTrue(queue.isEmpty());
    }

    @Test
    public void drainStopsWhenBudgetIsSpent() {
        FakeClock clock = new FakeClock(0L);
        DenseDropQueue queue = new DenseDropQueue(clock);
        Recorder recorder = new Recorder(clock, 1L);
        for (int index = 0; index < 10; ++index) {
            queue.offer("w:1:" + index, null, 1, index, 0L, 0L);
        }
        int first = queue.drain(1L, 16, 2000000L, recorder);
        assertEquals("2 ms budget stops after two chunks", 2, first);
        assertEquals(8, queue.size());
        int second = queue.drain(2L, 16, 2000000L, recorder);
        assertEquals(2, second);
        assertEquals(6, queue.size());
    }

    @Test
    public void drainSkipsChunksThatAreNotDueYet() {
        FakeClock clock = new FakeClock(0L);
        DenseDropQueue queue = new DenseDropQueue(clock);
        Recorder recorder = new Recorder(clock, 0L);
        assertTrue(queue.offer("due", null, 0, 0, 1L, 1L));
        assertTrue(queue.offer("later", null, 0, 1, 1L, 6L));
        assertEquals(1, queue.drain(1L, 16, 1000000000L, recorder));
        assertEquals("only the due chunk is scanned", 1, recorder.keys.size());
        assertEquals("due", recorder.keys.get(0));
        assertEquals(1, queue.size());
        assertEquals("the deferred chunk stays queued", 0, queue.drain(5L, 16, 1000000000L, recorder));
        assertEquals(1, queue.drain(6L, 16, 1000000000L, recorder));
        assertTrue(queue.isEmpty());
    }

    @Test
    public void notBeforeIsNeverEarlierThanTheCurrentTick() {
        FakeClock clock = new FakeClock(0L);
        DenseDropQueue queue = new DenseDropQueue(clock);
        Recorder recorder = new Recorder(clock, 0L);
        queue.offer("w:2:0", null, 2, 0, 9L, 3L);
        assertEquals("a past deadline does not delay the scan", 1, queue.drain(9L, 16, 1000000000L, recorder));
    }

    @Test
    public void dropRemovesQueuedChunk() {
        FakeClock clock = new FakeClock(0L);
        DenseDropQueue queue = new DenseDropQueue(clock);
        Recorder recorder = new Recorder(clock, 0L);
        queue.offer("w:0:0", null, 0, 0, 0L, 0L);
        queue.offer("w:0:1", null, 0, 1, 0L, 0L);
        assertTrue(queue.drop("w:0:0"));
        assertFalse("an absent chunk drops nothing", queue.drop("w:9:9"));
        assertEquals(1, queue.drain(1L, 16, 1000000000L, recorder));
        assertEquals("w:0:1", recorder.keys.get(0));
    }

    @Test
    public void dropPrefixRemovesWholeWorld() {
        FakeClock clock = new FakeClock(0L);
        DenseDropQueue queue = new DenseDropQueue(clock);
        Recorder recorder = new Recorder(clock, 0L);
        queue.offer("w:0:0", null, 0, 0, 0L, 0L);
        queue.offer("w:0:1", null, 0, 1, 0L, 0L);
        queue.offer("w2:0:0", null, 0, 0, 0L, 0L);
        queue.dropPrefix("w:");
        assertTrue(queue.contains("w2:0:0"));
        assertEquals(1, queue.drain(1L, 16, 1000000000L, recorder));
        assertEquals("w2:0:0", recorder.keys.get(0));
    }

    @Test
    public void clearDropsEverything() {
        FakeClock clock = new FakeClock(0L);
        DenseDropQueue queue = new DenseDropQueue(clock);
        Recorder recorder = new Recorder(clock, 0L);
        queue.offer("w:0:0", null, 0, 0, 0L, 0L);
        queue.clear();
        assertTrue(queue.isEmpty());
        assertEquals(0, queue.drain(1L, 16, 1000000000L, recorder));
    }

    @Test
    public void backlogIsKeptWhenLimitIsReached() {
        FakeClock clock = new FakeClock(0L);
        DenseDropQueue queue = new DenseDropQueue(clock);
        Recorder recorder = new Recorder(clock, 0L);
        for (int index = 0; index < 40; ++index) {
            queue.offer("w:0:" + index, null, 0, index, 0L, 0L);
        }
        long tick = 1L;
        List<String> seen = new ArrayList<>();
        while (!queue.isEmpty()) {
            int handled = queue.drain(tick++, 16, 1000000000L, recorder);
            assertTrue("a non-empty queue always makes progress", handled > 0);
        }
        seen.addAll(recorder.keys);
        assertEquals("every queued chunk is handled exactly once", 40, seen.size());
        assertEquals(40, seen.stream().distinct().count());
    }
}

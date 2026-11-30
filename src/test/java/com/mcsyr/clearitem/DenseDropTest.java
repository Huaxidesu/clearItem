package com.mcsyr.clearitem;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertTrue;

import org.junit.Test;

public class DenseDropTest {

    @Test
    public void chunkCoordinateUsesFloorDivision() {
        assertEquals(0, DenseDrop.toChunk(0.0));
        assertEquals(0, DenseDrop.toChunk(15.9));
        assertEquals(1, DenseDrop.toChunk(16.0));
        assertEquals(-1, DenseDrop.toChunk(-0.1));
        assertEquals(-1, DenseDrop.toChunk(-16.0));
        assertEquals(-2, DenseDrop.toChunk(-16.1));
    }

    @Test
    public void alertStartsAtThreshold() {
        assertFalse("999 items is below the 1000 threshold", DenseDrop.shouldAlert(999, 1000));
        assertTrue("1000 items reaches the threshold", DenseDrop.shouldAlert(1000, 1000));
        assertTrue("20000 items is far above the threshold", DenseDrop.shouldAlert(20000, 1000));
    }

    @Test
    public void disabledThresholdNeverAlerts() {
        assertFalse(DenseDrop.shouldAlert(5000, 0));
        assertFalse(DenseDrop.shouldAlert(5000, -1));
    }

    @Test
    public void cooldownSuppressesRepeatedAlerts() {
        long last = 1000000L;
        assertTrue("59s after the last alert is still inside a 60s cooldown",
                DenseDrop.isCoolingDown(last + 59000L, last, 60));
        assertFalse("exactly 60s later the cooldown is over",
                DenseDrop.isCoolingDown(last + 60000L, last, 60));
        assertFalse(DenseDrop.isCoolingDown(last + 120000L, last, 60));
    }

    @Test
    public void neverAlertedIsNotCoolingDown() {
        assertFalse(DenseDrop.isCoolingDown(System.currentTimeMillis(), 0L, 60));
    }

    @Test
    public void zeroCooldownDisablesSuppression() {
        assertFalse(DenseDrop.isCoolingDown(1000L, 999L, 0));
    }

    @Test
    public void estimateAddsNewItemsToMeasuredCount() {
        assertEquals("no new spawn keeps the measured count",
                900, DenseDrop.estimate(900, 0));
        assertEquals("new spawns are added on top of the measured count",
                1000, DenseDrop.estimate(900, 100));
        assertEquals("unknown measured count starts from zero",
                5, DenseDrop.estimate(-1, 5));
    }

    @Test
    public void estimateSaturatesInsteadOfOverflowing() {
        assertEquals(Integer.MAX_VALUE, DenseDrop.estimate(Integer.MAX_VALUE - 1, 10));
    }

    @Test
    public void recheckStartsAtThreshold() {
        assertFalse("999 estimated items are below the 1000 threshold",
                DenseDrop.needsRecheck(999, 1000));
        assertTrue("1000 estimated items reach the threshold",
                DenseDrop.needsRecheck(1000, 1000));
        assertFalse("a disabled threshold never rechecks",
                DenseDrop.needsRecheck(20000, 0));
    }

    /**
     * 旧版按「新增数量」判定复核，实测只有 900 时要把新增量重新攒满一整档
     * （到 1900）才会复核；改按估算存量判定后，再新增 100 件即应复核。
     */
    @Test
    public void rechecksAfterMeasured900Plus100() {
        int measured = 900;
        int spawned = 100;
        int estimated = DenseDrop.estimate(measured, spawned);
        assertTrue("900 measured plus 100 new items must recheck", DenseDrop.needsRecheck(estimated, 1000));
    }

    @Test
    public void recheckKeepsWorkingBelowThreshold() {
        int estimated = DenseDrop.estimate(900, 99);
        assertFalse("999 estimated items still wait", DenseDrop.needsRecheck(estimated, 1000));
        assertTrue("one more item rechecks", DenseDrop.needsRecheck(DenseDrop.estimate(900, 100), 1000));
    }

    @Test
    public void recheckUsesAlertThresholdAndClearThresholdSeparately() {
        int estimated = DenseDrop.estimate(13, 5);
        assertTrue("18 estimated items reach the alert threshold of 10", DenseDrop.needsRecheck(estimated, 10));
        assertFalse("18 estimated items stay below the clear threshold of 20", DenseDrop.needsRecheck(estimated, 20));
    }

    @Test
    public void chunkKeyIsStable() {
        assertEquals("world:3:-7", DenseDrop.chunkKey("world", 3, -7));
    }
}

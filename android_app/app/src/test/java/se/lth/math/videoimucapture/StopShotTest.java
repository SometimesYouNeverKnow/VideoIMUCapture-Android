package se.lth.math.videoimucapture;

import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertTrue;

import org.junit.Test;

/**
 * The door's steadiness only advises (Josh, 2026-12-03: "the person should trigger the shot, not
 * auto on that"): these check when the line says steady, never that anything fires.
 */
public class StopShotTest {
    private static final long MS = 1_000_000L;

    /** Feeds readings every 10 ms at one rate; returns whether it was steady at the end. */
    private static boolean run(StopShot.Steadiness s, long fromMs, long toMs, float omega) {
        boolean steady = false;
        for (long t = fromMs; t <= toMs; t += 10) {
            steady = s.feed(t * MS, omega, 0f, 0f);
        }
        return steady;
    }

    @Test
    public void restingIsSteadyAfterTheWait() {
        StopShot.Steadiness s = new StopShot.Steadiness();
        assertFalse(run(s, 0, 1400, 0.004f));
        assertTrue(run(s, 1410, 1600, 0.004f));
        assertTrue(run(s, 1610, 6000, 0.004f));
    }

    @Test
    public void aHandHoldingStillIsNeverSteady() {
        StopShot.Steadiness s = new StopShot.Steadiness();
        assertFalse(run(s, 0, 10_000, 0.05f));
    }

    @Test
    public void aJoltMakesItUnsteadyAndStartsTheCountAgain() {
        StopShot.Steadiness s = new StopShot.Steadiness();
        assertTrue(run(s, 0, 2000, 0.004f));
        assertFalse(s.feed(2010 * MS, 0.3f, 0f, 0f));
        // Quiet again from 2020 ms: steady at 3520 ms, not before.
        assertFalse(run(s, 2020, 3510, 0.004f));
        assertTrue(s.feed(3520 * MS, 0.004f, 0f, 0f));
    }

    @Test
    public void allThreeAxesCount() {
        StopShot.Steadiness s = new StopShot.Steadiness();
        for (long t = 0; t <= 3000; t += 10) {
            assertFalse(s.feed(t * MS, 0.012f, 0.012f, 0.012f));   // 0.0208 rad/s together
        }
    }
}

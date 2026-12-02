package se.lth.math.videoimucapture;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertTrue;

import org.junit.Test;

public class StopShotTest {
    private static final long MS = 1_000_000L;

    /** Feeds readings every 10 ms at a steady rate; returns how many fired. */
    private static int run(StopShot.Steadiness s, long fromMs, long toMs, float omega) {
        int fired = 0;
        for (long t = fromMs; t <= toMs; t += 10) {
            if (s.feed(t * MS, omega, 0f, 0f)) {
                fired++;
            }
        }
        return fired;
    }

    @Test
    public void restingFiresOnceAfterTheWait() {
        StopShot.Steadiness s = new StopShot.Steadiness();
        assertEquals(0, run(s, 0, 1400, 0.004f));
        assertEquals(1, run(s, 1410, 3000, 0.004f));
        assertEquals(0, run(s, 3010, 6000, 0.004f));
    }

    @Test
    public void aHandHoldingStillNeverFires() {
        StopShot.Steadiness s = new StopShot.Steadiness();
        assertEquals(0, run(s, 0, 10_000, 0.05f));
    }

    @Test
    public void oneJoltStartsTheCountAgain() {
        StopShot.Steadiness s = new StopShot.Steadiness();
        assertEquals(0, run(s, 0, 1000, 0.004f));
        assertFalse(s.feed(1010 * MS, 0.3f, 0f, 0f));
        // Quiet again from 1020 ms: 1.5 s later is 2520 ms, not 1500.
        assertEquals(0, run(s, 1020, 2500, 0.004f));
        assertTrue(s.feed(2520 * MS, 0.004f, 0f, 0f));
    }

    @Test
    public void allThreeAxesCount() {
        StopShot.Steadiness s = new StopShot.Steadiness();
        for (long t = 0; t <= 3000; t += 10) {
            assertFalse(s.feed(t * MS, 0.012f, 0.012f, 0.012f));   // 0.0208 rad/s together
        }
    }
}

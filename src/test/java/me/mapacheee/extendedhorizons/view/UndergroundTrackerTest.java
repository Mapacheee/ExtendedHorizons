package me.mapacheee.extendedhorizons.view;

import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

class UndergroundTrackerTest {

  @Test
  void throttlesOnlyAfterContinuousEnclosureAndRecoversImmediately() {
    UndergroundTracker tracker = new UndergroundTracker();
    long delay = 5_000_000_000L;

    assertFalse(tracker.update(false, 1_000_000_000L, delay));
    assertFalse(tracker.update(true, 2_000_000_000L, delay));
    assertFalse(tracker.update(true, 6_999_999_999L, delay));
    assertTrue(tracker.update(true, 7_000_000_000L, delay));
    assertTrue(tracker.throttled());

    // Exposure to sky light immediately restores full extended view distance.
    assertFalse(tracker.update(false, 7_100_000_000L, delay));
    assertFalse(tracker.throttled());

    // Re-entering underground restarts the full hysteresis timer.
    assertFalse(tracker.update(true, 8_000_000_000L, delay));
    assertFalse(tracker.update(true, 12_000_000_000L, delay));
    assertTrue(tracker.update(true, 13_000_000_000L, delay));

    tracker.reset();
    assertFalse(tracker.throttled());
  }
}

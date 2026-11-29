package me.mapacheee.extendedhorizons.view;

/**
 * Hysteresis state machine for strictly enclosed underground throttling.
 * Throttles only after continuous enclosure for delayNanos; recovers immediately on exposure.
 */
final class UndergroundTracker {

  private long enclosedSince;
  private boolean throttled;

  boolean update(boolean enclosed, long nowNanos, long delayNanos) {
    if (!enclosed) {
      this.enclosedSince = 0L;
      this.throttled = false;
      return false;
    }
    if (this.enclosedSince == 0L) {
      this.enclosedSince = nowNanos;
    }
    if (nowNanos - this.enclosedSince >= delayNanos) {
      this.throttled = true;
    }
    return this.throttled;
  }

  boolean throttled() {
    return this.throttled;
  }

  void reset() {
    this.enclosedSince = 0L;
    this.throttled = false;
  }
}

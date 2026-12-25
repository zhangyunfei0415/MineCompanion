package dev.mibao.companion;

/** One bounded recovery episode; never resumes an interrupted task. */
public final class RecoveryWindow {
  public enum Step {
    NONE,
    RECOVERED,
    EAT,
    WAIT,
    HELP
  }

  private boolean active, attempted;
  private long started, until;
  private Step lastStep = Step.NONE;

  public boolean active() {
    return active;
  }

  public long elapsedSeconds(long now) {
    return started == 0 ? 0L : Math.max(0L, (now - started) / 1000L);
  }

  public boolean expired(long now) {
    return active && started > 0 && now >= until;
  }

  public String lastStepName() {
    return lastStep.name();
  }

  public void reset() {
    active = false;
    attempted = false;
    started = 0;
    until = 0;
    lastStep = Step.NONE;
  }

  public Step step(
      long now, double health, double maximum, int food, boolean ordinaryFood, boolean safeMenu) {
    if (!active) {
      if (health >= SurvivalPolicy.critical(maximum)) {
        lastStep = Step.NONE;
        return Step.NONE;
      }
      active = true;
      started = now;
      until = now + 45_000;
    }
    if (health >= Math.min(maximum, SurvivalPolicy.work(maximum))) {
      reset();
      lastStep = Step.RECOVERED;
      return Step.RECOVERED;
    }
    if (now >= until) {
      lastStep = Step.HELP;
      return Step.HELP;
    }
    if (food < 18 && !attempted && ordinaryFood && safeMenu) {
      attempted = true;
      lastStep = Step.EAT;
      return Step.EAT;
    }
    if (food < 18 && (!ordinaryFood || !safeMenu)) {
      lastStep = Step.HELP;
      return Step.HELP;
    }
    lastStep = Step.WAIT;
    return Step.WAIT;
  }
}

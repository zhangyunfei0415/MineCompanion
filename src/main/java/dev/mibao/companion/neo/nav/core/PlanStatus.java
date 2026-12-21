package dev.mibao.companion.neo.nav.core;

/** Outcome status of a {@link NavPlanner} search invocation. */
public enum PlanStatus {
  REACHED_GOAL,
  PARTIAL_CHUNK_BORDER,
  PARTIAL_TIMEOUT,
  FAILED,
  CANCELLED
}

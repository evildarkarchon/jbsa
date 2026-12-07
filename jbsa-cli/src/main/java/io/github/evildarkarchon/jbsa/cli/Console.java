package io.github.evildarkarchon.jbsa.cli;

import java.util.concurrent.atomic.AtomicBoolean;

/** Internal host console port for interactive stderr detection, Ctrl+C scoping, and clock reads. */
interface Console {
  /** Reports whether standard error is attached to an interactive console. */
  boolean stderrAttached();

  /**
   * Registers cooperative Ctrl+C cancellation for the lifetime of the returned handle.
   *
   * @param cancellationRequested flag set idempotently when Ctrl+C arrives
   * @return scoped handle that clears and detaches cancellation on close
   * @throws ConsoleCapabilityException when host cancellation registration is unavailable
   */
  AutoCloseable registerCancellation(AtomicBoolean cancellationRequested);

  /** Returns a monotonic nanosecond timestamp for progress coalescing. */
  long nanoTime();

  /** Signals that host Ctrl+C cancellation registration is unavailable before mutation. */
  final class ConsoleCapabilityException extends RuntimeException {
    private static final long serialVersionUID = 1L;
  }
}

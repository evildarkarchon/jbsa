package io.github.evildarkarchon.jbsa.cli;

import java.util.Objects;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicLong;
import java.util.concurrent.atomic.AtomicReference;

/** Deterministic in-process {@link Console} adapter for CLI behavioral and observation tests. */
final class TestConsole implements Console {
  private volatile boolean stderrAttached;
  private volatile boolean cancellationUnavailable;
  private final AtomicLong clockNanos = new AtomicLong();
  private final AtomicReference<AtomicBoolean> activeCancellation = new AtomicReference<>();
  private final AtomicInteger registrations = new AtomicInteger();
  private final AtomicInteger closes = new AtomicInteger();
  private final AtomicInteger nanoTimeCalls = new AtomicInteger();
  private volatile Runnable onRegister;
  private volatile Runnable onNanoTime;

  /** Creates a test console with detached stderr and zeroed fake clock. */
  static TestConsole detached() {
    return new TestConsole();
  }

  /** Creates a test console with interactive stderr attached and zeroed fake clock. */
  static TestConsole attached() {
    return new TestConsole().stderrAttached(true);
  }

  /** Configures whether stderr reports as attached to an interactive console. */
  TestConsole stderrAttached(boolean attached) {
    this.stderrAttached = attached;
    return this;
  }

  /**
   * Configures whether {@link #registerCancellation} fails with {@link ConsoleCapabilityException}.
   */
  TestConsole cancellationUnavailable(boolean unavailable) {
    this.cancellationUnavailable = unavailable;
    return this;
  }

  /** Sets the fake monotonic clock to an exact nanosecond reading. */
  TestConsole setNanos(long nanos) {
    clockNanos.set(nanos);
    return this;
  }

  /** Advances the fake monotonic clock by the given nanoseconds. */
  TestConsole advanceNanos(long deltaNanos) {
    clockNanos.addAndGet(deltaNanos);
    return this;
  }

  /** Advances the fake monotonic clock by the given milliseconds. */
  TestConsole advanceMillis(long deltaMillis) {
    return advanceNanos(Math.multiplyExact(deltaMillis, 1_000_000L));
  }

  /** Installs an optional hook invoked immediately after a cancellation registration activates. */
  TestConsole onRegister(Runnable action) {
    this.onRegister = action;
    return this;
  }

  /**
   * Installs an optional hook invoked on every {@link #nanoTime()} call before reading the clock.
   */
  TestConsole onNanoTime(Runnable action) {
    this.onNanoTime = action;
    return this;
  }

  /**
   * Simulates Ctrl+C against the currently active registration, mirroring {@code
   * WindowsConsole.handleControl(0)}.
   *
   * @return {@code true} if an active registration received cancellation; {@code false} if no
   *     registration is active
   */
  boolean triggerCtrlC() {
    AtomicBoolean active = activeCancellation.get();
    if (active == null) return false;
    active.set(true);
    return true;
  }

  /** Reports whether a cancellation registration is currently active. */
  boolean hasActiveRegistration() {
    return activeCancellation.get() != null;
  }

  /** Returns the total number of successful cancellation registrations opened. */
  int registrationCount() {
    return registrations.get();
  }

  /** Returns the total number of distinct cancellation registrations closed. */
  int closeCount() {
    return closes.get();
  }

  /** Returns the total number of {@link #nanoTime()} invocations. */
  int nanoTimeCount() {
    return nanoTimeCalls.get();
  }

  @Override
  public boolean stderrAttached() {
    return stderrAttached;
  }

  @Override
  public AutoCloseable registerCancellation(AtomicBoolean cancellationRequested) {
    Objects.requireNonNull(cancellationRequested, "cancellationRequested");
    if (cancellationUnavailable) {
      throw new ConsoleCapabilityException();
    }
    if (!activeCancellation.compareAndSet(null, cancellationRequested)) {
      throw new IllegalStateException("A console cancellation registration is already active");
    }
    registrations.incrementAndGet();
    Runnable hook = onRegister;
    if (hook != null) {
      try {
        hook.run();
      } catch (Throwable failure) {
        activeCancellation.compareAndSet(cancellationRequested, null);
        throw failure;
      }
    }
    AtomicBoolean closed = new AtomicBoolean();
    return () -> {
      if (!closed.compareAndSet(false, true)) return;
      activeCancellation.compareAndSet(cancellationRequested, null);
      closes.incrementAndGet();
    };
  }

  @Override
  public long nanoTime() {
    nanoTimeCalls.incrementAndGet();
    Runnable hook = onNanoTime;
    if (hook != null) {
      hook.run();
    }
    return clockNanos.get();
  }
}

package io.github.evildarkarchon.jbsa.cli;

import static org.junit.jupiter.api.Assertions.assertDoesNotThrow;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.condition.DisabledOnOs;
import org.junit.jupiter.api.condition.OS;

/** Verifies the internal Console port and scoped WindowsConsole Ctrl+C lifecycle. */
final class WindowsConsoleTest {
  /** Non-Windows console behavior is a portable no-op with detached stderr and monotonic time. */
  @Test
  void portableConsoleIsNoOpAndLeavesControlSlotCleared() throws Exception {
    Console console = WindowsConsole.portable();
    assertFalse(console.stderrAttached());
    long before = console.nanoTime();
    AtomicBoolean requested = new AtomicBoolean();
    try (AutoCloseable registration = console.registerCancellation(requested)) {
      assertNotNull(registration);
      assertEquals(0, WindowsConsole.handleControl(0));
      assertFalse(requested.get());
    }
    assertTrue(console.nanoTime() >= before);
  }

  /**
   * Only Ctrl+C requests idempotent cancellation while registered; non-Ctrl+C passes through and
   * cleared-slot callbacks after teardown return 0 without mutating the flag.
   */
  @Test
  void onlyCtrlCRequestsIdempotentCooperativeCancellation() throws Exception {
    List<Boolean> handlerCalls = new ArrayList<>();
    Console console =
        new WindowsConsole(
            true,
            new WindowsConsole.NativeConsole() {
              @Override
              public boolean stderrAttached() {
                return true;
              }

              @Override
              public boolean setControlHandler(boolean add) {
                handlerCalls.add(add);
                return true;
              }
            });

    assertTrue(console.stderrAttached());
    assertEquals(0, WindowsConsole.handleControl(0));

    AtomicBoolean first = new AtomicBoolean();
    try (AutoCloseable registration = console.registerCancellation(first)) {
      assertNotNull(registration);
      assertEquals(List.of(true), handlerCalls);
      assertEquals(0, WindowsConsole.handleControl(1));
      assertFalse(first.get());
      assertEquals(1, WindowsConsole.handleControl(0));
      assertTrue(first.get());
      assertEquals(1, WindowsConsole.handleControl(0));
      assertTrue(first.get());
    }
    assertEquals(List.of(true, false), handlerCalls);
    assertEquals(0, WindowsConsole.handleControl(0));

    // A second registration can safely reuse the slot, and closing without Ctrl+C leaves it clear.
    AtomicBoolean second = new AtomicBoolean();
    try (AutoCloseable registration = console.registerCancellation(second)) {
      assertNotNull(registration);
    }
    assertEquals(0, WindowsConsole.handleControl(0));
    assertFalse(second.get());
    assertEquals(List.of(true, false, true, false), handlerCalls);
  }

  /**
   * Failed Win32 handler attachment clears the active slot and throws ConsoleCapabilityException.
   */
  @Test
  void failedRegistrationClearsSlotAndThrowsCapabilityException() {
    Console falseResult =
        new WindowsConsole(
            true,
            new WindowsConsole.NativeConsole() {
              @Override
              public boolean stderrAttached() {
                return false;
              }

              @Override
              public boolean setControlHandler(boolean add) {
                return false;
              }
            });
    AtomicBoolean first = new AtomicBoolean();
    assertThrows(
        Console.ConsoleCapabilityException.class, () -> falseResult.registerCancellation(first));
    assertEquals(0, WindowsConsole.handleControl(0));
    assertFalse(first.get());

    Console throwingAttach =
        new WindowsConsole(
            true,
            new WindowsConsole.NativeConsole() {
              @Override
              public boolean stderrAttached() {
                return false;
              }

              @Override
              public boolean setControlHandler(boolean add) {
                throw new IllegalCallerException("native access denied");
              }
            });
    AtomicBoolean second = new AtomicBoolean();
    assertThrows(
        Console.ConsoleCapabilityException.class,
        () -> throwingAttach.registerCancellation(second));
    assertEquals(0, WindowsConsole.handleControl(0));
    assertFalse(second.get());
  }

  /**
   * Teardown unconditionally clears the active slot before detaching, swallows non-fatal unregister
   * failures, and stays idempotent on repeated close calls.
   */
  @Test
  void closeClearsSlotBeforeDetachSwallowsUnregisterFailureAndIsIdempotent() throws Exception {
    AtomicInteger detachCalls = new AtomicInteger();
    AtomicInteger observedDuringDetach = new AtomicInteger(-1);
    Console failingDetach =
        new WindowsConsole(
            true,
            new WindowsConsole.NativeConsole() {
              @Override
              public boolean stderrAttached() {
                return false;
              }

              @Override
              public boolean setControlHandler(boolean add) {
                if (add) return true;
                detachCalls.incrementAndGet();
                observedDuringDetach.set(WindowsConsole.handleControl(0));
                throw new UnsatisfiedLinkError("simulated unregister failure");
              }
            });

    AtomicBoolean requested = new AtomicBoolean();
    AutoCloseable registration = failingDetach.registerCancellation(requested);
    assertDoesNotThrow(registration::close);
    assertDoesNotThrow(registration::close);
    assertEquals(1, detachCalls.get());
    assertEquals(0, observedDuringDetach.get());
    assertEquals(0, WindowsConsole.handleControl(0));
    assertFalse(requested.get());

    // A false return from SetConsoleCtrlHandler(stub, 0) is also swallowed after clearing the slot.
    Console falseDetach =
        new WindowsConsole(
            true,
            new WindowsConsole.NativeConsole() {
              @Override
              public boolean stderrAttached() {
                return false;
              }

              @Override
              public boolean setControlHandler(boolean add) {
                return add;
              }
            });
    AtomicBoolean second = new AtomicBoolean();
    try (AutoCloseable secondRegistration = falseDetach.registerCancellation(second)) {
      assertNotNull(secondRegistration);
    }
    assertEquals(0, WindowsConsole.handleControl(0));
    assertFalse(second.get());
  }

  /** Verifies that the production adapter behaves as a portable no-op on non-Windows hosts. */
  @Test
  @DisabledOnOs(OS.WINDOWS)
  void systemConsoleOnNonWindowsIsPortableNoOp() throws Exception {
    Console console = WindowsConsole.system();
    assertFalse(console.stderrAttached());
    AtomicBoolean requested = new AtomicBoolean();
    try (AutoCloseable registration = console.registerCancellation(requested)) {
      assertNotNull(registration);
      assertEquals(0, WindowsConsole.handleControl(0));
      assertFalse(requested.get());
    }
  }
}

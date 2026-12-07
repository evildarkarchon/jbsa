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
import org.junit.jupiter.api.condition.EnabledOnOs;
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

    assertEquals(0, WindowsConsole.handleControl(0));

    AtomicBoolean first = new AtomicBoolean();
    try (AutoCloseable registration =
        WindowsConsole.registerCancellation(
            first,
            add -> {
              handlerCalls.add(add);
              return true;
            })) {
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
    try (AutoCloseable registration =
        WindowsConsole.registerCancellation(
            second,
            add -> {
              handlerCalls.add(add);
              return true;
            })) {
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
    AtomicBoolean first = new AtomicBoolean();
    assertThrows(
        Console.ConsoleCapabilityException.class,
        () -> WindowsConsole.registerCancellation(first, add -> false));
    assertEquals(0, WindowsConsole.handleControl(0));
    assertFalse(first.get());

    AtomicBoolean second = new AtomicBoolean();
    assertThrows(
        Console.ConsoleCapabilityException.class,
        () ->
            WindowsConsole.registerCancellation(
                second,
                add -> {
                  throw new IllegalCallerException("native access denied");
                }));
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

    AtomicBoolean requested = new AtomicBoolean();
    AutoCloseable registration =
        WindowsConsole.registerCancellation(
            requested,
            add -> {
              if (add) return true;
              detachCalls.incrementAndGet();
              observedDuringDetach.set(WindowsConsole.handleControl(0));
              throw new UnsatisfiedLinkError("simulated unregister failure");
            });
    assertDoesNotThrow(registration::close);
    assertDoesNotThrow(registration::close);
    assertEquals(1, detachCalls.get());
    assertEquals(0, observedDuringDetach.get());
    assertEquals(0, WindowsConsole.handleControl(0));
    assertFalse(requested.get());

    // A false return from SetConsoleCtrlHandler(stub, 0) is also swallowed after clearing the slot.
    AtomicBoolean second = new AtomicBoolean();
    try (AutoCloseable secondRegistration =
        WindowsConsole.registerCancellation(second, add -> add)) {
      assertNotNull(secondRegistration);
    }
    assertEquals(0, WindowsConsole.handleControl(0));
    assertFalse(second.get());
  }

  // Win32 console detection and SetConsoleCtrlHandler FFM lifecycle require Windows kernel32.
  @Test
  @EnabledOnOs(OS.WINDOWS)
  void systemConsoleExercisesWin32FfmStderrDetectionAndRepeatedControlHandlerLifecycle()
      throws Exception {
    Console console = WindowsConsole.system();
    assertDoesNotThrow(console::stderrAttached);

    AtomicBoolean first = new AtomicBoolean();
    try (AutoCloseable registration = console.registerCancellation(first)) {
      assertNotNull(registration);
      assertEquals(0, WindowsConsole.handleControl(1));
      assertFalse(first.get());
      assertEquals(1, WindowsConsole.handleControl(0));
      assertTrue(first.get());
    }
    assertEquals(0, WindowsConsole.handleControl(0));

    // A second sequential registration reuses the single immortal Arena.global() upcall stub
    // and attaches/detaches cleanly via real SetConsoleCtrlHandler calls.
    AtomicBoolean second = new AtomicBoolean();
    try (AutoCloseable registration = console.registerCancellation(second)) {
      assertNotNull(registration);
      assertFalse(second.get());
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

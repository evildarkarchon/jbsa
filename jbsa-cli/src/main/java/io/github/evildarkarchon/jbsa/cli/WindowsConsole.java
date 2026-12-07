package io.github.evildarkarchon.jbsa.cli;

import java.lang.foreign.Arena;
import java.lang.foreign.FunctionDescriptor;
import java.lang.foreign.Linker;
import java.lang.foreign.MemorySegment;
import java.lang.foreign.SymbolLookup;
import java.lang.foreign.ValueLayout;
import java.lang.invoke.MethodHandle;
import java.lang.invoke.MethodHandles;
import java.lang.invoke.MethodType;
import java.util.Objects;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicReference;
import java.util.function.Predicate;

/**
 * Production {@link Console} adapters for Windows and portable non-Windows hosts.
 *
 * <p>On Windows, at most one process-lifetime native upcall stub is lazily allocated in {@link
 * Arena#global()} and never freed, because a Win32 console control thread may already be in flight
 * when {@code SetConsoleCtrlHandler(stub, 0)} detaches or if detachment fails. The immortal stub
 * dispatches through {@link #ACTIVE_CANCELLATION}, which {@link AutoCloseable#close()} clears
 * unconditionally before detaching so any in-flight or late callback observes an empty slot and
 * returns {@code 0} without touching a settled invocation.
 */
final class WindowsConsole implements Console {
  private static final int STD_ERROR_HANDLE = -12;
  private static final int CTRL_C_EVENT = 0;
  private static final AutoCloseable NO_OP_REGISTRATION = () -> {};
  private static final Object CONTROL_LOCK = new Object();
  private static final AtomicReference<AtomicBoolean> ACTIVE_CANCELLATION = new AtomicReference<>();

  private static final Console PORTABLE =
      new Console() {
        @Override
        public boolean stderrAttached() {
          return false;
        }

        @Override
        public AutoCloseable registerCancellation(AtomicBoolean cancellationRequested) {
          Objects.requireNonNull(cancellationRequested, "cancellationRequested");
          return NO_OP_REGISTRATION;
        }

        @Override
        public long nanoTime() {
          return System.nanoTime();
        }
      };

  private static final WindowsConsole WINDOWS = new WindowsConsole();

  private static MethodHandle setHandler;
  private static MemorySegment upcallStub;

  private WindowsConsole() {}

  /** Returns the production host console adapter for the current operating system. */
  static Console system() {
    return isWindows() ? WINDOWS : PORTABLE;
  }

  /** Returns the portable non-Windows no-op console adapter. */
  static Console portable() {
    return PORTABLE;
  }

  @Override
  public boolean stderrAttached() {
    if (!available()) return false;
    try (Arena arena = Arena.ofConfined()) {
      SymbolLookup kernel = SymbolLookup.libraryLookup("kernel32", arena);
      Linker linker = Linker.nativeLinker();
      MethodHandle standardHandle =
          linker.downcallHandle(
              kernel.find("GetStdHandle").orElseThrow(),
              FunctionDescriptor.of(ValueLayout.ADDRESS, ValueLayout.JAVA_INT));
      MethodHandle consoleMode =
          linker.downcallHandle(
              kernel.find("GetConsoleMode").orElseThrow(),
              FunctionDescriptor.of(
                  ValueLayout.JAVA_INT, ValueLayout.ADDRESS, ValueLayout.ADDRESS));
      MemorySegment stderr = (MemorySegment) standardHandle.invokeExact(STD_ERROR_HANDLE);
      if (stderr.address() == 0 || stderr.address() == -1L) return false;
      MemorySegment mode = arena.allocate(ValueLayout.JAVA_INT);
      return (int) consoleMode.invokeExact(stderr, mode) != 0;
    } catch (VirtualMachineError | ThreadDeath fatal) {
      throw fatal;
    } catch (Throwable unavailable) {
      // Progress is presentation-only; an unproven handle must remain silent.
      return false;
    }
  }

  @Override
  public AutoCloseable registerCancellation(AtomicBoolean cancellationRequested) {
    return registerCancellation(cancellationRequested, WindowsConsole::setControlHandler);
  }

  @Override
  public long nanoTime() {
    return System.nanoTime();
  }

  /**
   * Registers a scoped cancellation flag using the supplied control-handler toggle callback.
   * Package-private so tests can deterministically exercise attach-failure and detach-failure
   * teardown without introducing a second console abstraction.
   */
  static AutoCloseable registerCancellation(
      AtomicBoolean cancellationRequested, Predicate<Boolean> controlHandlerToggle) {
    Objects.requireNonNull(cancellationRequested, "cancellationRequested");
    Objects.requireNonNull(controlHandlerToggle, "controlHandlerToggle");
    synchronized (CONTROL_LOCK) {
      if (!ACTIVE_CANCELLATION.compareAndSet(null, cancellationRequested)) {
        throw new IllegalStateException("A console cancellation registration is already active");
      }
      boolean registered;
      try {
        registered = controlHandlerToggle.test(true);
      } catch (VirtualMachineError | ThreadDeath fatal) {
        ACTIVE_CANCELLATION.compareAndSet(cancellationRequested, null);
        throw fatal;
      } catch (ConsoleCapabilityException unavailable) {
        ACTIVE_CANCELLATION.compareAndSet(cancellationRequested, null);
        throw unavailable;
      } catch (Throwable unavailable) {
        ACTIVE_CANCELLATION.compareAndSet(cancellationRequested, null);
        throw new ConsoleCapabilityException();
      }
      if (!registered) {
        ACTIVE_CANCELLATION.compareAndSet(cancellationRequested, null);
        throw new ConsoleCapabilityException();
      }
      AtomicBoolean closed = new AtomicBoolean();
      return () -> {
        if (!closed.compareAndSet(false, true)) return;
        synchronized (CONTROL_LOCK) {
          // Clear the active slot first so late or in-flight callbacks return 0 even if detach
          // fails.
          ACTIVE_CANCELLATION.compareAndSet(cancellationRequested, null);
          try {
            controlHandlerToggle.test(false);
          } catch (VirtualMachineError | ThreadDeath fatal) {
            throw fatal;
          } catch (Throwable ignored) {
            // Non-fatal unregister failures must never overwrite an already-settled archive
            // outcome.
          }
        }
      };
    }
  }

  /** Handles only Ctrl+C while a scoped cancellation slot is active; returns 0 otherwise. */
  static int handleControl(int event) {
    if (event != CTRL_C_EVENT) return 0;
    try {
      AtomicBoolean active = ACTIVE_CANCELLATION.get();
      if (active == null) return 0;
      active.set(true);
      return 1;
    } catch (Throwable failure) {
      // A foreign callback cannot unwind through Win32; let the next handler see the event.
      return 0;
    }
  }

  private static boolean setControlHandler(boolean add) {
    if (!available()) throw new ConsoleCapabilityException();
    synchronized (CONTROL_LOCK) {
      try {
        if (upcallStub == null) {
          SymbolLookup kernel = SymbolLookup.libraryLookup("kernel32", Arena.global());
          Linker linker = Linker.nativeLinker();
          MethodHandle handle =
              linker.downcallHandle(
                  kernel.find("SetConsoleCtrlHandler").orElseThrow(),
                  FunctionDescriptor.of(
                      ValueLayout.JAVA_INT, ValueLayout.ADDRESS, ValueLayout.JAVA_INT));
          MethodHandle callback =
              MethodHandles.lookup()
                  .findStatic(
                      WindowsConsole.class,
                      "handleControl",
                      MethodType.methodType(int.class, int.class));
          MemorySegment stub =
              linker.upcallStub(
                  callback,
                  FunctionDescriptor.of(ValueLayout.JAVA_INT, ValueLayout.JAVA_INT),
                  Arena.global());
          setHandler = handle;
          upcallStub = stub;
        }
        return (int) setHandler.invokeExact(upcallStub, add ? 1 : 0) != 0;
      } catch (VirtualMachineError | ThreadDeath fatal) {
        throw fatal;
      } catch (Throwable unavailable) {
        throw new ConsoleCapabilityException();
      }
    }
  }

  private static boolean isWindows() {
    return System.getProperty("os.name", "").startsWith("Windows");
  }

  /** Requires native access only where Windows console behavior is qualified. */
  private static boolean available() {
    return isWindows() && WindowsConsole.class.getModule().isNativeAccessEnabled();
  }
}

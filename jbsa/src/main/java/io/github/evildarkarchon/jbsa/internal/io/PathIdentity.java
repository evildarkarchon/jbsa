package io.github.evildarkarchon.jbsa.internal.io;

import io.github.evildarkarchon.jbsa.ArchiveException;
import io.github.evildarkarchon.jbsa.FailureKind;
import java.io.IOException;
import java.nio.file.FileSystems;
import java.nio.file.Files;
import java.nio.file.LinkOption;
import java.nio.file.NoSuchFileException;
import java.nio.file.Path;
import java.nio.file.attribute.BasicFileAttributes;
import java.nio.file.attribute.FileTime;
import java.util.Objects;

/**
 * No-follow file identity and destination pins, selected by host platform.
 *
 * <p>On the qualified Windows baseline every observation comes from {@link WindowsPathIdentity},
 * whose pins deny deletion and rename until closed. Elsewhere the portable provider reads NIO
 * no-follow attributes and their provider file key in one call. It cannot deny namespace changes,
 * so its pins only record the observed identity; replacement is detected by the callers' existing
 * revalidation instead of being prevented. A provider without a stable file key fails closed with
 * {@link UnsupportedOperationException}, and timestamps or paths never substitute for identity; a
 * regular file's birth time only disambiguates a reused key.
 *
 * <p>Observations are split into two detached value types: {@link Entry} holds only stable file
 * identity and no-follow classification flags, whereas {@link Snapshot} pairs that {@link Entry}
 * with the byte length and last-modified timestamp captured in the same operating-system call.
 * Destination containment and publication rollback compare {@link Entry} values so creating or
 * removing children in a directory (which mutates its modification time and POSIX size) never
 * appears as destination replacement. Loose-source stability tracking compares full {@link
 * Snapshot} values so in-place content or timestamp mutations are detected alongside replacement.
 */
public final class PathIdentity {
  private PathIdentity() {}

  /**
   * Reads the named entry itself, returning null only when it or a parent does not exist.
   *
   * @throws IOException if the entry cannot be opened or inspected
   * @throws UnsupportedOperationException if the provider cannot establish a stable identity
   */
  public static Snapshot inspect(Path path) throws IOException {
    return windows() ? WindowsPathIdentity.inspect(path) : portableInspect(path);
  }

  /**
   * Reads the named entry itself and structures provider faults according to {@code context}'s role
   * (ADR-0006).
   *
   * @return the entry's snapshot, or null only when it or a parent does not exist
   * @throws ArchiveException for unavailable identity, access denial, or I/O failures
   * @throws IOException only a {@link StopSignal}, rethrown unchanged
   */
  public static Snapshot inspect(Path path, IoContext context) throws IOException {
    return inspect(PathIdentity::inspect, path, context);
  }

  /**
   * Reads the named entry through an injected {@link Inspector} and structures provider faults
   * according to {@code context}'s role (ADR-0006).
   *
   * @return the entry's snapshot, or null only when it or a parent does not exist
   * @throws ArchiveException for unavailable identity, access denial, or I/O failures
   * @throws IOException only a {@link StopSignal}, rethrown unchanged
   */
  public static Snapshot inspect(Inspector inspector, Path path, IoContext context)
      throws IOException {
    Objects.requireNonNull(inspector, "inspector");
    Objects.requireNonNull(path, "path");
    return call(() -> inspector.inspect(path), context);
  }

  /**
   * Pins the entry without following its final component. On Windows the pin denies deletion and
   * rename until closed; the portable pin only records the identity observed now. Callers must
   * inspect the snapshot before accepting the entry as a directory.
   *
   * @throws IOException if the entry is absent or cannot be inspected
   * @throws UnsupportedOperationException if the provider cannot establish a stable identity
   */
  public static Pin pin(Path path) throws IOException {
    if (windows()) return WindowsPathIdentity.pin(path);
    Snapshot snapshot = portableInspect(path);
    if (snapshot == null) {
      throw new IOException(
          "The entry to pin does not exist", new NoSuchFileException(path.toString()));
    }
    return new ObservedPin(snapshot);
  }

  /**
   * Pins the entry through an injected {@link Pinner} and structures provider faults according to
   * {@code context}'s role (ADR-0006).
   *
   * @throws ArchiveException for unavailable identity, access denial, or I/O failures
   * @throws IOException only a {@link StopSignal}, rethrown unchanged
   */
  public static Pin pin(Pinner pinner, Path path, IoContext context) throws IOException {
    Objects.requireNonNull(pinner, "pinner");
    Objects.requireNonNull(path, "path");
    return call(() -> pinner.pin(path), context);
  }

  /** Single-path no-follow inspection function, injectable for fault testing. */
  @FunctionalInterface
  public interface Inspector {
    /** Reads the named entry without following links, returning null only when absent. */
    Snapshot inspect(Path path) throws IOException;
  }

  /** Single-path no-follow pinning function, injectable for fault testing. */
  @FunctionalInterface
  public interface Pinner {
    /** Pins the named entry without following links. */
    Pin pin(Path path) throws IOException;
  }

  /**
   * Stable no-follow entry identity and classification; unaffected by modification-time or size
   * changes (such as creating children inside a directory).
   */
  public record Entry(Object identity, boolean directory, boolean regular, boolean indirection) {
    /** Enforces that every entry carries a non-null provider identity. */
    public Entry {
      Objects.requireNonNull(identity, "identity");
    }
  }

  /**
   * A detached no-follow observation combining stable {@link Entry} identity with the byte length
   * and last-modified timestamp read in the same operating-system call; no handle is retained.
   */
  public record Snapshot(Entry entry, long size, FileTime lastModified) {
    /** Enforces non-null entry and timestamp and a nonnegative byte length. */
    public Snapshot {
      Objects.requireNonNull(entry, "entry");
      Objects.requireNonNull(lastModified, "lastModified");
      if (size < 0) {
        throw new IllegalArgumentException("Snapshot size must be nonnegative");
      }
    }

    /** Returns the entry's stable provider identity. */
    public Object identity() {
      return entry.identity();
    }

    /** Returns whether the observed entry is a directory. */
    public boolean directory() {
      return entry.directory();
    }

    /** Returns whether the observed entry is a regular file. */
    public boolean regular() {
      return entry.regular();
    }

    /** Returns whether the observed entry is a symlink, junction, or other reparse indirection. */
    public boolean indirection() {
      return entry.indirection();
    }
  }

  /** An owned destination pin. Closing is idempotent. */
  public interface Pin extends AutoCloseable {
    /** Returns the detached no-follow attributes captured when the pin was taken. */
    Snapshot snapshot();

    /** Releases whatever the pin holds; a failed close is reported and may be retried. */
    @Override
    void close() throws IOException;
  }

  /** Returns {@code snapshot}'s detached {@link Entry}, or {@code null} when absent. */
  public static Entry entryOf(Snapshot snapshot) {
    return snapshot == null ? null : snapshot.entry();
  }

  /**
   * Returns whether the Windows native provider owns identity. It is chosen by host alone and never
   * falls back: the Windows NIO provider has no file key, so a portable read would only fail later.
   */
  private static boolean windows() {
    return System.getProperty("os.name", "").startsWith("Windows");
  }

  /**
   * Maps identity-provider faults once according to {@code context}'s role while obeying ADR-0006:
   * {@link StopSignal} rethrows unchanged, {@link ArchiveException} passes through unchanged, and
   * non-operational {@link RuntimeException}s and {@link Error}s propagate untouched.
   */
  private static <T> T call(ProviderCall<T> action, IoContext context) throws IOException {
    Objects.requireNonNull(context, "context");
    FaultIds ids =
        switch (context.role()) {
          case SOURCE -> new FaultIds("source.identity-unavailable", "source.attributes");
          case DESTINATION ->
              new FaultIds("extraction.identity-unavailable", "extraction.destination-io");
        };
    try {
      return action.call();
    } catch (UnsupportedOperationException failure) {
      throw context.failure(FailureKind.CAPABILITY, ids.capabilityId(), failure);
    } catch (SecurityException failure) {
      throw context.roleFailure(ids.ioId(), failure);
    } catch (IOException failure) {
      throw context.structure(failure, ids.ioId());
    }
  }

  /** Role-derived diagnostic identifiers for identity-provider capability and I/O faults. */
  private record FaultIds(String capabilityId, String ioId) {}

  /** Checked provider action wrapped by {@link #call(ProviderCall, IoContext)}. */
  @FunctionalInterface
  private interface ProviderCall<T> {
    T call() throws IOException;
  }

  /**
   * Reads type and file key from one no-follow attribute snapshot, so both describe the same entry.
   */
  private static Snapshot portableInspect(Path path) throws IOException {
    // Only the default provider's file keys are known to be stable, as on Windows.
    if (path.getFileSystem() != FileSystems.getDefault()) {
      throw new UnsupportedOperationException("Stable file identity is unavailable");
    }
    BasicFileAttributes attributes;
    try {
      attributes = Files.readAttributes(path, BasicFileAttributes.class, LinkOption.NOFOLLOW_LINKS);
    } catch (NoSuchFileException absent) {
      // A missing entry or missing parent is an observation, as it is on Windows.
      return null;
    }
    Object key = attributes.fileKey();
    if (key == null) {
      throw new UnsupportedOperationException("Stable file identity is unavailable");
    }
    // POSIX reuses a deleted file's inode at once, so delete-and-recreate can reproduce the key;
    // the birth time tells the two files apart. Directories keep the bare key: a provider without
    // birth time reports the modification time, which changes whenever a directory's entries do.
    Object identity =
        attributes.isRegularFile() ? new FileIdentity(key, attributes.creationTime()) : key;
    return new Snapshot(
        new Entry(
            identity,
            attributes.isDirectory(),
            attributes.isRegularFile(),
            attributes.isSymbolicLink()),
        attributes.size(),
        attributes.lastModifiedTime());
  }

  /** A portable regular-file identity: the provider file key plus its birth time. */
  private record FileIdentity(Object key, FileTime created) {}

  /**
   * A portable pin: holds no handle, so it cannot deny replacement and closing releases nothing.
   */
  private record ObservedPin(Snapshot snapshot) implements Pin {
    @Override
    public void close() {
      // Nothing is held; revalidation against the snapshot is the portable protection.
    }
  }
}

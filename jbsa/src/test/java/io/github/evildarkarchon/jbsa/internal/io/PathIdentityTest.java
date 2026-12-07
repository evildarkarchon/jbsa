package io.github.evildarkarchon.jbsa.internal.io;

import static org.junit.jupiter.api.Assertions.*;

import io.github.evildarkarchon.jbsa.ArchiveException;
import io.github.evildarkarchon.jbsa.FailureKind;
import io.github.evildarkarchon.jbsa.Operation;
import io.github.evildarkarchon.jbsa.OperationPhase;
import java.io.IOException;
import java.net.URI;
import java.nio.file.FileSystem;
import java.nio.file.FileSystems;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.attribute.FileTime;
import java.time.Instant;
import java.util.Map;
import java.util.Optional;
import java.util.OptionalLong;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

/** Exercises portable {@link PathIdentity} value invariants, atomic attributes, and fault rules. */
final class PathIdentityTest {
  @TempDir Path directory;

  /** Entry and Snapshot reject missing identity/entry/timestamp and negative byte lengths. */
  @Test
  void enforcesEntryAndSnapshotInvariants() {
    FileTime epoch = FileTime.from(Instant.EPOCH);
    PathIdentity.Entry entry = new PathIdentity.Entry("key", false, true, false);

    assertThrows(
        NullPointerException.class, () -> new PathIdentity.Entry(null, false, true, false));
    assertThrows(NullPointerException.class, () -> new PathIdentity.Snapshot(null, 0L, epoch));
    assertThrows(NullPointerException.class, () -> new PathIdentity.Snapshot(entry, 0L, null));
    assertThrows(
        IllegalArgumentException.class, () -> new PathIdentity.Snapshot(entry, -1L, epoch));

    PathIdentity.Snapshot snapshot = new PathIdentity.Snapshot(entry, 42L, epoch);
    assertSame(entry, snapshot.entry());
    assertEquals("key", snapshot.identity());
    assertFalse(snapshot.directory());
    assertTrue(snapshot.regular());
    assertFalse(snapshot.indirection());
    assertEquals(42L, snapshot.size());
    assertEquals(epoch, snapshot.lastModified());
  }

  /**
   * Inspecting a regular file captures exact byte length and last-modified time alongside identity.
   */
  @Test
  void capturesRegularFileSizeAndLastModifiedParityWithNio() throws Exception {
    Path file = directory.resolve("payload.bin");
    byte[] payload = "atomic-attributes-payload".getBytes(java.nio.charset.StandardCharsets.UTF_8);
    Files.write(file, payload);
    FileTime timestamp = FileTime.from(Instant.ofEpochSecond(1_700_000_123L, 456_000_000L));
    Files.setLastModifiedTime(file, timestamp);

    PathIdentity.Snapshot snapshot = PathIdentity.inspect(file);
    assertNotNull(snapshot);
    assertTrue(snapshot.regular());
    assertFalse(snapshot.directory());
    assertFalse(snapshot.indirection());
    assertEquals(Files.size(file), snapshot.size());
    assertEquals(payload.length, snapshot.size());
    assertEquals(Files.getLastModifiedTime(file), snapshot.lastModified());
  }

  /** Creating children in a directory mutates its timestamp without changing its Entry identity. */
  @Test
  void directoryEntrySurvivesChildCreationAndTimestampMutation() throws Exception {
    Path folder = Files.createDirectory(directory.resolve("folder"));
    FileTime earlier = FileTime.from(Instant.ofEpochSecond(1_600_000_000L));
    Files.setLastModifiedTime(folder, earlier);
    PathIdentity.Snapshot before = PathIdentity.inspect(folder);
    assertNotNull(before);
    assertTrue(before.directory());

    Files.writeString(folder.resolve("child.txt"), "content");
    FileTime later = FileTime.from(Instant.ofEpochSecond(1_700_000_000L));
    Files.setLastModifiedTime(folder, later);
    PathIdentity.Snapshot after = PathIdentity.inspect(folder);
    assertNotNull(after);

    assertEquals(before.entry(), after.entry());
    assertNotEquals(before.lastModified(), after.lastModified());
    assertNotEquals(before, after);
  }

  /** A non-default filesystem provider without stable identity fails closed as unsupported. */
  @Test
  void rejectsNonDefaultFilesystemProvider() throws Exception {
    Path zip = directory.resolve("archive.zip");
    URI uri = URI.create("jar:" + zip.toUri());
    try (FileSystem zipFs = FileSystems.newFileSystem(uri, Map.of("create", "true"))) {
      Path entry = zipFs.getPath("/entry.txt");
      Files.writeString(entry, "inside-zip");
      assertThrows(UnsupportedOperationException.class, () -> PathIdentity.inspect(entry));
      assertThrows(UnsupportedOperationException.class, () -> PathIdentity.pin(entry));

      IoContext source = IoContext.source(entry, Operation.PACK);
      ArchiveException sourceFailure =
          assertThrows(ArchiveException.class, () -> PathIdentity.inspect(entry, source));
      assertEquals(FailureKind.CAPABILITY, sourceFailure.kind());
      assertEquals(
          "source.identity-unavailable",
          sourceFailure.primaryFailure().diagnosticIdentifier().orElseThrow());
      assertEquals(
          Optional.of(entry), sourceFailure.primaryFailure().location().orElseThrow().archive());
      assertInstanceOf(
          UnsupportedOperationException.class,
          sourceFailure.primaryFailure().cause().orElseThrow());

      IoContext destination = IoContext.destination(entry, Operation.EXTRACT);
      ArchiveException destinationFailure =
          assertThrows(ArchiveException.class, () -> PathIdentity.inspect(entry, destination));
      assertEquals(FailureKind.CAPABILITY, destinationFailure.kind());
      assertEquals(
          "extraction.identity-unavailable",
          destinationFailure.primaryFailure().diagnosticIdentifier().orElseThrow());
      assertEquals(
          Optional.of(entry),
          destinationFailure.primaryFailure().location().orElseThrow().artifact());
      assertInstanceOf(
          UnsupportedOperationException.class,
          destinationFailure.primaryFailure().cause().orElseThrow());
    }
  }

  /**
   * Role-derived fault mapping translates provider faults identically for inspect and pin while
   * obeying ADR-0006 for StopSignal, ArchiveException, RuntimeException, and Error.
   */
  @Test
  void mapsProviderFaultsByRoleAndPreservesSignalsAndNonOperationalThrowables() throws Exception {
    Path target = Files.writeString(directory.resolve("item.bin"), "data");
    IoContext source =
        IoContext.source(target, Operation.PACK).at(OperationPhase.PROCESSING, OptionalLong.of(7));
    IoContext destination =
        IoContext.destination(target, Operation.EXTRACT)
            .at(OperationPhase.PUBLISHING, OptionalLong.of(3));

    assertNotNull(PathIdentity.inspect(target, source));
    assertNull(PathIdentity.inspect(directory.resolve("missing.bin"), source));

    assertFaultMapping(
        source,
        target,
        FailureKind.SOURCE,
        "source.identity-unavailable",
        "source.attributes",
        true);
    assertFaultMapping(
        destination,
        target,
        FailureKind.DESTINATION,
        "extraction.identity-unavailable",
        "extraction.destination-io",
        false);
  }

  private static void assertFaultMapping(
      IoContext context,
      Path path,
      FailureKind roleKind,
      String capabilityId,
      String ioId,
      boolean sourceRole) {
    // UnsupportedOperationException -> CAPABILITY
    var unsupported = new UnsupportedOperationException("no file key");
    ArchiveException capInspect =
        assertThrows(
            ArchiveException.class,
            () ->
                PathIdentity.inspect(
                    p -> {
                      throw unsupported;
                    },
                    path,
                    context));
    assertMapped(
        capInspect, FailureKind.CAPABILITY, capabilityId, context, sourceRole, unsupported);
    ArchiveException capPin =
        assertThrows(
            ArchiveException.class,
            () ->
                PathIdentity.pin(
                    p -> {
                      throw unsupported;
                    },
                    path,
                    context));
    assertMapped(capPin, FailureKind.CAPABILITY, capabilityId, context, sourceRole, unsupported);

    // SecurityException -> role failure
    var security = new SecurityException("denied");
    ArchiveException secInspect =
        assertThrows(
            ArchiveException.class,
            () ->
                PathIdentity.inspect(
                    p -> {
                      throw security;
                    },
                    path,
                    context));
    assertMapped(secInspect, roleKind, ioId, context, sourceRole, security);
    ArchiveException secPin =
        assertThrows(
            ArchiveException.class,
            () ->
                PathIdentity.pin(
                    p -> {
                      throw security;
                    },
                    path,
                    context));
    assertMapped(secPin, roleKind, ioId, context, sourceRole, security);

    // Raw IOException -> role failure via IoContext.structure
    var io = new IOException("disk fault");
    ArchiveException ioInspect =
        assertThrows(
            ArchiveException.class,
            () ->
                PathIdentity.inspect(
                    p -> {
                      throw io;
                    },
                    path,
                    context));
    assertMapped(ioInspect, roleKind, ioId, context, sourceRole, io);
    ArchiveException ioPin =
        assertThrows(
            ArchiveException.class,
            () ->
                PathIdentity.pin(
                    p -> {
                      throw io;
                    },
                    path,
                    context));
    assertMapped(ioPin, roleKind, ioId, context, sourceRole, io);

    // StopSignal (both OperationStopped and WorkerStopped) rethrows unchanged
    OperationStopped opStopped = new OperationStopped();
    assertSame(
        opStopped,
        assertThrows(
            OperationStopped.class,
            () ->
                PathIdentity.inspect(
                    p -> {
                      throw opStopped;
                    },
                    path,
                    context)));
    assertSame(
        opStopped,
        assertThrows(
            OperationStopped.class,
            () ->
                PathIdentity.pin(
                    p -> {
                      throw opStopped;
                    },
                    path,
                    context)));

    WorkerStopped workerStopped = new WorkerStopped();
    assertSame(
        workerStopped,
        assertThrows(
            WorkerStopped.class,
            () ->
                PathIdentity.inspect(
                    p -> {
                      throw workerStopped;
                    },
                    path,
                    context)));
    assertSame(
        workerStopped,
        assertThrows(
            WorkerStopped.class,
            () ->
                PathIdentity.pin(
                    p -> {
                      throw workerStopped;
                    },
                    path,
                    context)));

    // ArchiveException passes through unchanged
    ArchiveException existing = context.failure(FailureKind.POLICY, "custom.policy-failure", null);
    assertSame(
        existing,
        assertThrows(
            ArchiveException.class,
            () ->
                PathIdentity.inspect(
                    p -> {
                      throw existing;
                    },
                    path,
                    context)));
    assertSame(
        existing,
        assertThrows(
            ArchiveException.class,
            () ->
                PathIdentity.pin(
                    p -> {
                      throw existing;
                    },
                    path,
                    context)));

    // Non-operational RuntimeException and Error propagate untouched
    var bug = new IllegalStateException("programming bug");
    assertSame(
        bug,
        assertThrows(
            IllegalStateException.class,
            () ->
                PathIdentity.inspect(
                    p -> {
                      throw bug;
                    },
                    path,
                    context)));
    assertSame(
        bug,
        assertThrows(
            IllegalStateException.class,
            () ->
                PathIdentity.pin(
                    p -> {
                      throw bug;
                    },
                    path,
                    context)));

    var error = new AssertionError("invariant violated");
    assertSame(
        error,
        assertThrows(
            AssertionError.class,
            () ->
                PathIdentity.inspect(
                    p -> {
                      throw error;
                    },
                    path,
                    context)));
    assertSame(
        error,
        assertThrows(
            AssertionError.class,
            () ->
                PathIdentity.pin(
                    p -> {
                      throw error;
                    },
                    path,
                    context)));
  }

  private static void assertMapped(
      ArchiveException failure,
      FailureKind expectedKind,
      String expectedId,
      IoContext context,
      boolean sourceRole,
      Throwable expectedCause) {
    var primary = failure.primaryFailure();
    assertEquals(expectedKind, primary.kind());
    assertEquals(expectedId, primary.diagnosticIdentifier().orElseThrow());
    assertEquals(context.phase(), primary.phase());
    assertEquals(context.ordinal(), primary.ordinal());
    assertSame(expectedCause, primary.cause().orElseThrow());
    var location = primary.location().orElseThrow();
    if (sourceRole) {
      assertEquals(context.path(), location.archive());
      assertTrue(location.artifact().isEmpty());
    } else {
      assertEquals(context.path(), location.artifact());
      assertTrue(location.archive().isEmpty());
    }
  }
}

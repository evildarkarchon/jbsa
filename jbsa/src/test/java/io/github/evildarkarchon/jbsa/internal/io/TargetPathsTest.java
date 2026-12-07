package io.github.evildarkarchon.jbsa.internal.io;

import static org.junit.jupiter.api.Assertions.*;

import io.github.evildarkarchon.jbsa.ArchiveException;
import io.github.evildarkarchon.jbsa.FailureKind;
import io.github.evildarkarchon.jbsa.Operation;
import io.github.evildarkarchon.jbsa.OperationPhase;
import io.github.evildarkarchon.jbsa.TargetPolicy;
import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.attribute.FileTime;
import java.time.Instant;
import java.util.List;
import java.util.OptionalLong;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.condition.EnabledOnOs;
import org.junit.jupiter.api.condition.OS;
import org.junit.jupiter.api.io.TempDir;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

/**
 * Exercises target containment preflight and identity rechecks on the host filesystem, through
 * extraction-shaped target sets.
 */
final class TargetPathsTest {
  @TempDir Path directory;

  /** Unsafe names fail as policy before any missing root or valid preceding entry is created. */
  @ParameterizedTest
  @ValueSource(
      strings = {
        "",
        "../escape",
        "/absolute",
        "C:stream",
        "a//b",
        "a/./b",
        "a/../b",
        "a. ",
        "a.",
        "a/CON.txt",
        "prn",
        "aux.bin",
        "NUL",
        "COM1",
        "lpt9.txt",
        "COM\u00b9",
        "LPT\u00b2.ext",
        "com\u00b3",
        "a?b",
        "a*b",
        "a|b",
        "a<b",
        "a>b",
        "a\"b",
        "a\u0001b",
        "a\u001fb",
        "a\u0000b",
        "\ud800"
      })
  void rejectsUnsafeNamesBeforeDestinationEffects(String name) throws Exception {
    assertUnsafeNameRejected(name);
  }

  /** Exercises stable representatives of every unsafe-name category used by Assurance v2. */
  @Test
  void rejectsRepresentativeUnsafeNamesBeforeDestinationEffects() throws Exception {
    for (String name : List.of("../escape", "C:stream", "a/CON.txt", "a?b")) {
      assertUnsafeNameRejected(name);
    }
  }

  /** Requires one unsafe name to fail before the extraction root receives any effects. */
  private void assertUnsafeNameRejected(String name) throws Exception {
    Path root = directory.resolve("missing");
    ArchiveException failure =
        assertThrows(
            ArchiveException.class,
            () -> preflight(root, List.of("valid.bin", name), TargetPolicy.FAIL));
    assertEquals(FailureKind.POLICY, failure.kind());
    assertFalse(Files.exists(root));
    try (var contents = Files.list(directory)) {
      assertEquals(0, contents.count());
    }
  }

  /** Distinct safe names retain display spelling and produce a detached ordered target list. */
  @Test
  void plansMissingRootWithoutCreatingIt() throws Exception {
    Path root = directory.resolve("new-root");
    try (TargetPaths plan =
        preflight(root, List.of("Textures/Mixed.DDS", "COM10.bin"), TargetPolicy.FAIL)) {
      assertFalse(plan.existingRoot());
      assertEquals(root, plan.root());
      assertEquals(
          List.of(root.resolve("Textures/Mixed.DDS"), root.resolve("COM10.bin")), plan.targets());
      plan.recheckRoot(caller());
      assertFalse(Files.exists(root));
    }
  }

  /**
   * Both archive identity duplicates and Windows Unicode case collisions reject the complete set.
   */
  @Test
  void rejectsNameCollisionsAndFileDirectoryConflicts() throws Exception {
    for (List<String> names :
        List.of(
            List.of("A/x", "a\\X"),
            List.of("\u00c4.bin", "\u00e4.bin"),
            List.of("parent", "PARENT/file"))) {
      ArchiveException failure =
          assertThrows(
              ArchiveException.class, () -> preflight(directory, names, TargetPolicy.FAIL));
      assertEquals(FailureKind.POLICY, failure.kind());
    }
  }

  /** Different host spellings cannot schedule the same existing file identity twice. */
  @Test
  void rejectsExistingTargetIdentityAliases() throws Exception {
    Path original = Files.writeString(directory.resolve("original.bin"), "unchanged");
    Files.createLink(directory.resolve("alias.bin"), original);
    ArchiveException failure =
        assertThrows(
            ArchiveException.class,
            () -> {
              try (TargetPaths plan =
                  preflight(
                      directory, List.of("original.bin", "alias.bin"), TargetPolicy.REPLACE)) {
                plan.recheckRoot(caller());
              }
            });
    assertEquals(FailureKind.POLICY, failure.kind());
    assertEquals("unchanged", Files.readString(original));
  }

  /**
   * Missing outputs must collide before publication even through distinct existing-directory
   * aliases.
   */
  @Test
  void rejectsMissingTargetsAndPrefixConflictsUnderDirectoryAliases() throws Exception {
    Path first = Files.createDirectory(directory.resolve("first"));
    Path second = Files.createDirectory(directory.resolve("second"));
    PathIdentity.Snapshot common = PathIdentity.inspect(first);
    for (List<String> names :
        List.of(
            List.of("first/missing/entry.bin", "second/MISSING/ENTRY.bin"),
            List.of("first/missing", "second/missing/entry.bin"),
            List.of("first/missing/entry.bin", "second/missing"))) {
      ArchiveException failure =
          assertThrows(
              ArchiveException.class,
              () -> {
                try (TargetPaths plan =
                    TargetPaths.preflight(
                        directory,
                        names,
                        TargetPolicy.FAIL,
                        IoContext.destination(directory, Operation.EXTRACT),
                        new PublicationTransaction.FileActions() {
                          /** Reports the second directory as the first one's alias. */
                          @Override
                          PathIdentity.Snapshot inspect(Path path) throws java.io.IOException {
                            return path.equals(second) ? common : super.inspect(path);
                          }
                        })) {
                  plan.recheckRoot(caller());
                }
              });
      assertEquals(FailureKind.POLICY, failure.kind());
      assertEquals(
          "extraction.name-collision",
          failure.primaryFailure().diagnosticIdentifier().orElseThrow());
    }
    assertFalse(Files.exists(first.resolve("missing")));
    assertFalse(Files.exists(second.resolve("missing")));
  }

  /** Sharing an existing parent through aliases is safe when the future output names diverge. */
  @Test
  void acceptsDivergingMissingOutputsUnderDirectoryAliases() throws Exception {
    Path first = Files.createDirectory(directory.resolve("first"));
    Path second = Files.createDirectory(directory.resolve("second"));
    try (TargetPaths plan =
        TargetPaths.preflight(
            directory,
            List.of("first/missing/one.bin", "second/missing/two.bin"),
            TargetPolicy.FAIL,
            IoContext.destination(directory, Operation.EXTRACT),
            new PublicationTransaction.FileActions() {
              /** Observes everything beneath the second directory through the first one. */
              @Override
              PathIdentity.Snapshot inspect(Path path) throws java.io.IOException {
                return super.inspect(
                    path.startsWith(second) ? first.resolve(second.relativize(path)) : path);
              }
            })) {
      assertEquals(2, plan.targets().size());
      plan.recheckRoot(caller());
      Path created = Files.createDirectory(first.resolve("missing"));
      plan.createdDirectory(created, caller());
      plan.recheck(second.resolve("missing/two.bin"), caller());
    }
  }

  /**
   * Qualifies absent-target collision checks against real NTFS short-directory names when enabled.
   */
  @Test
  // Needs NTFS 8.3 short names, read through cmd.
  @EnabledOnOs(OS.WINDOWS)
  void rejectsMissingOutputUnderRealShortDirectoryAlias() throws Exception {
    Path longParent =
        Files.createDirectory(directory.resolve("Long directory for archive extraction"));
    Process process =
        new ProcessBuilder("cmd", "/c", "for %I in (\"" + longParent + "\") do @echo %~sI")
            .redirectErrorStream(true)
            .start();
    String output =
        new String(process.getInputStream().readAllBytes(), java.nio.charset.StandardCharsets.UTF_8)
            .strip();
    assertEquals(0, process.waitFor(), output);
    String shortName = Path.of(output).getFileName().toString();
    org.junit.jupiter.api.Assumptions.assumeFalse(
        shortName.equalsIgnoreCase(longParent.getFileName().toString()),
        "This volume does not generate short directory aliases");
    assertEquals(
        WindowsPathIdentity.inspect(longParent).identity(),
        WindowsPathIdentity.inspect(directory.resolve(shortName)).identity());
    ArchiveException failure =
        assertThrows(
            ArchiveException.class,
            () -> {
              try (TargetPaths plan =
                  preflight(
                      directory,
                      List.of(
                          longParent.getFileName() + "/new/entry.bin",
                          shortName + "/NEW/ENTRY.bin"),
                      TargetPolicy.FAIL)) {
                plan.recheckRoot(caller());
              }
            });
    assertEquals(FailureKind.POLICY, failure.kind());
    assertFalse(Files.exists(longParent.resolve("new")));
  }

  /**
   * Cleanup failures stay structured, retaining policy as primary without duplicate suppression.
   */
  @Test
  void preservesPreflightPinCleanupAsSecondary() throws Exception {
    Files.writeString(directory.resolve("existing.bin"), "untouched");
    var cleanup = new java.io.IOException("injected close failure after release");
    ArchiveException failure =
        assertThrows(
            ArchiveException.class,
            () ->
                TargetPaths.preflight(
                    directory,
                    List.of("existing.bin"),
                    TargetPolicy.FAIL,
                    IoContext.destination(directory, Operation.EXTRACT),
                    new PublicationTransaction.FileActions() {
                      /** Pins for real, but reports a failure after releasing the pin. */
                      @Override
                      PathIdentity.Pin pin(Path path) throws java.io.IOException {
                        PathIdentity.Pin pinned = super.pin(path);
                        return new PathIdentity.Pin() {
                          @Override
                          public PathIdentity.Snapshot snapshot() {
                            return pinned.snapshot();
                          }

                          @Override
                          public void close() throws java.io.IOException {
                            pinned.close();
                            throw cleanup;
                          }
                        };
                      }
                    }));
    assertEquals(FailureKind.POLICY, failure.kind());
    assertEquals(1, failure.secondaryFailures().size());
    assertEquals(
        io.github.evildarkarchon.jbsa.OperationPhase.CLEANUP,
        failure.secondaryFailures().getFirst().phase());
    assertSame(cleanup, failure.secondaryFailures().getFirst().cause().orElseThrow());
    assertEquals(0, failure.getSuppressed().length);
  }

  /** Existing predecessors are admitted only by REPLACE and their later replacement is detected. */
  @Test
  void rechecksTargetIdentityAndHonorsTargetPolicy() throws Exception {
    Path target = Files.writeString(directory.resolve("entry.bin"), "old");
    ArchiveException failure =
        assertThrows(
            ArchiveException.class,
            () -> preflight(directory, List.of("entry.bin"), TargetPolicy.FAIL));
    assertEquals(FailureKind.POLICY, failure.kind());
    try (TargetPaths plan = preflight(directory, List.of("entry.bin"), TargetPolicy.REPLACE)) {
      plan.recheck(target, caller());
      Files.move(target, directory.resolve("moved.bin"));
      Files.writeString(target, "new");
      ArchiveException changed =
          assertThrows(ArchiveException.class, () -> plan.recheck(target, caller()));
      assertEquals(FailureKind.DESTINATION, changed.kind());
    }
  }

  /**
   * A root handle prevents rename until closed, without locking descendant files against writes.
   */
  @Test
  // Only the Windows pin denies deletion; the portable pin detects replacement instead.
  @EnabledOnOs(OS.WINDOWS)
  void pinsRootAndReleasesHandle() throws Exception {
    Path root = Files.createDirectory(directory.resolve("root"));
    try (TargetPaths plan = preflight(root, List.of("entry.bin"), TargetPolicy.FAIL)) {
      assertTrue(plan.existingRoot());
      assertThrows(java.io.IOException.class, () -> Files.move(root, directory.resolve("renamed")));
      Files.writeString(root.resolve("unrelated"), "allowed");
      plan.recheck(root.resolve("entry.bin"), caller());
    }
    Files.move(root, directory.resolve("renamed"));
  }

  /** Parent identities are checked again even if a replacement has the same pathname. */
  @Test
  void detectsChangedAncestorAndUnexpectedTarget() throws Exception {
    Path ancestor = Files.createDirectory(directory.resolve("folder"));
    try (TargetPaths plan = preflight(directory, List.of("folder/entry.bin"), TargetPolicy.FAIL)) {
      Files.move(ancestor, directory.resolve("previous-folder"));
      Files.createDirectory(ancestor);
      ArchiveException changed =
          assertThrows(
              ArchiveException.class,
              () -> plan.recheckParents(ancestor.resolve("entry.bin"), caller()));
      assertEquals(FailureKind.DESTINATION, changed.kind());
    }
    try (TargetPaths plan = preflight(directory, List.of("unexpected.bin"), TargetPolicy.FAIL)) {
      Files.writeString(directory.resolve("unexpected.bin"), "racer");
      assertEquals(
          FailureKind.DESTINATION,
          assertThrows(
                  ArchiveException.class,
                  () -> plan.recheck(directory.resolve("unexpected.bin"), caller()))
              .kind());
    }
  }

  /**
   * Only explicitly recorded operation-created directories advance the expected destination state.
   */
  @Test
  void acceptsRecordedDirectoriesAndRechecksParentsAfterBackup() throws Exception {
    Path predecessor = Files.writeString(directory.resolve("old.bin"), "old");
    try (TargetPaths plan =
        preflight(directory, List.of("new/deep/file.bin", "old.bin"), TargetPolicy.REPLACE)) {
      Path first = Files.createDirectory(directory.resolve("new"));
      plan.createdDirectory(first, caller());
      Path second = Files.createDirectory(first.resolve("deep"));
      plan.createdDirectory(second, caller());
      plan.recheck(second.resolve("file.bin"), caller());
      plan.recheck(predecessor, caller());
      Files.move(predecessor, directory.resolve("backup.bin"));
      plan.recheckParents(predecessor, caller());
    }
  }

  /**
   * A junction is classified without traversing it, including when a normal directory is swapped.
   */
  @Test
  // Creates an NTFS junction through cmd.
  @EnabledOnOs(OS.WINDOWS)
  void rejectsJunctionsDuringPreflightAndRecheck() throws Exception {
    Path outside = Files.createDirectory(directory.resolve("outside"));
    Path root = Files.createDirectory(directory.resolve("root"));
    Path link = root.resolve("folder");
    createJunction(link, outside);
    try {
      assertEquals(
          FailureKind.POLICY,
          assertThrows(
                  ArchiveException.class,
                  () -> preflight(root, List.of("folder/file.bin"), TargetPolicy.FAIL))
              .kind());
    } finally {
      Files.delete(link);
    }
    Files.createDirectory(link);
    try (TargetPaths plan = preflight(root, List.of("folder/file.bin"), TargetPolicy.FAIL)) {
      Files.delete(link);
      createJunction(link, outside);
      assertEquals(
          FailureKind.DESTINATION,
          assertThrows(
                  ArchiveException.class,
                  () -> plan.recheck(root.resolve("folder/file.bin"), caller()))
              .kind());
    } finally {
      Files.delete(link);
    }
    assertFalse(Files.exists(outside.resolve("file.bin")));
  }

  /**
   * Every check after preflight is located where its caller observed it, not at the preflight
   * context: the root, a target, and a created directory each report the caller's phase and
   * ordinal.
   */
  @Test
  void recheckFailuresAreLocatedByTheirCaller() throws Exception {
    Path target = Files.writeString(directory.resolve("entry.bin"), "old");
    try (TargetPaths plan =
        preflight(directory, List.of("entry.bin", "new/file.bin"), TargetPolicy.REPLACE)) {
      // Moving the predecessor aside keeps its identity alive, so the replacement cannot reuse it.
      Files.move(target, directory.resolve("moved.bin"));
      Files.writeString(target, "replacement");
      assertCallerLocation(
          assertThrows(ArchiveException.class, () -> plan.recheck(target, caller())));
      Path created = Files.writeString(directory.resolve("new"), "not a directory");
      assertCallerLocation(
          assertThrows(ArchiveException.class, () -> plan.createdDirectory(created, caller())));
    }
    Path root = directory.resolve("missing");
    try (TargetPaths plan = preflight(root, List.of("entry.bin"), TargetPolicy.FAIL)) {
      Files.createDirectory(root);
      assertCallerLocation(assertThrows(ArchiveException.class, () -> plan.recheckRoot(caller())));
    }
  }

  /**
   * Creating children or updating timestamps on the destination root or ancestor directories must
   * not look like destination replacement during preflight or subsequent rechecks.
   */
  @Test
  void directoryTimestampAndChildMutationsDoNotBreakContainment() throws Exception {
    Path root = Files.createDirectory(directory.resolve("root"));
    Path folder = Files.createDirectory(root.resolve("folder"));
    Files.setLastModifiedTime(root, FileTime.from(Instant.ofEpochSecond(1_600_000_000L)));
    Files.setLastModifiedTime(folder, FileTime.from(Instant.ofEpochSecond(1_600_000_000L)));

    var actions =
        new PublicationTransaction.FileActions() {
          @Override
          PathIdentity.Pin pin(Path path) throws IOException {
            // Mutate root's children and mtime between root inspection and pinning.
            Files.writeString(root.resolve("between-inspect-and-pin.txt"), "child");
            Files.setLastModifiedTime(root, FileTime.from(Instant.ofEpochSecond(1_650_000_000L)));
            return super.pin(path);
          }
        };

    try (TargetPaths plan =
        TargetPaths.preflight(
            root,
            List.of("folder/entry.bin"),
            TargetPolicy.FAIL,
            IoContext.destination(root, Operation.EXTRACT),
            actions)) {
      Files.writeString(folder.resolve("sibling.txt"), "created after preflight");
      Files.setLastModifiedTime(folder, FileTime.from(Instant.ofEpochSecond(1_700_000_000L)));
      Files.setLastModifiedTime(root, FileTime.from(Instant.ofEpochSecond(1_700_000_000L)));

      plan.recheckRoot(caller());
      plan.recheck(folder.resolve("entry.bin"), caller());
    }
  }

  /**
   * Preflight structures provider faults through PathIdentity, folds pin cleanup onto structured
   * ArchiveExceptions as CLEANUP secondaries, and attaches pin cleanup via addSuppressed on
   * propagating StopSignals and RuntimeExceptions.
   */
  @Test
  void preflightMapsProviderFaultsAndHandlesPinCleanupOnStructuredAndPropagatingFailures()
      throws Exception {
    Path entry = directory.resolve("entry.bin");

    // 1. UnsupportedOperationException -> CAPABILITY (extraction.identity-unavailable) + CLEANUP
    // secondary
    var capabilityCleanup = new IOException("pin cleanup after capability failure");
    var unsupported = new UnsupportedOperationException("no identity");
    ArchiveException capability =
        assertThrows(
            ArchiveException.class,
            () ->
                TargetPaths.preflight(
                    directory,
                    List.of("entry.bin"),
                    TargetPolicy.FAIL,
                    IoContext.destination(directory, Operation.EXTRACT),
                    failingPinCloseActions(
                        entry,
                        () -> {
                          throw unsupported;
                        },
                        capabilityCleanup)));
    assertEquals(FailureKind.CAPABILITY, capability.kind());
    assertEquals(
        "extraction.identity-unavailable",
        capability.primaryFailure().diagnosticIdentifier().orElseThrow());
    assertSame(unsupported, capability.primaryFailure().cause().orElseThrow());
    assertEquals(1, capability.secondaryFailures().size());
    assertEquals(OperationPhase.CLEANUP, capability.secondaryFailures().getFirst().phase());
    assertEquals(
        "extraction.pin-cleanup",
        capability.secondaryFailures().getFirst().diagnosticIdentifier().orElseThrow());
    assertSame(capabilityCleanup, capability.secondaryFailures().getFirst().cause().orElseThrow());
    assertEquals(0, capability.getSuppressed().length);

    // 2. SecurityException -> DESTINATION (extraction.destination-io) + CLEANUP secondary
    var securityCleanup = new IOException("pin cleanup after security failure");
    var security = new SecurityException("denied");
    ArchiveException denied =
        assertThrows(
            ArchiveException.class,
            () ->
                TargetPaths.preflight(
                    directory,
                    List.of("entry.bin"),
                    TargetPolicy.FAIL,
                    IoContext.destination(directory, Operation.EXTRACT),
                    failingPinCloseActions(
                        entry,
                        () -> {
                          throw security;
                        },
                        securityCleanup)));
    assertEquals(FailureKind.DESTINATION, denied.kind());
    assertEquals(
        "extraction.destination-io", denied.primaryFailure().diagnosticIdentifier().orElseThrow());
    assertSame(security, denied.primaryFailure().cause().orElseThrow());
    assertEquals(1, denied.secondaryFailures().size());
    assertSame(securityCleanup, denied.secondaryFailures().getFirst().cause().orElseThrow());
    assertEquals(0, denied.getSuppressed().length);

    // 3. StopSignal propagates unchanged with pin cleanup attached via addSuppressed
    var stopCleanup = new IOException("pin cleanup after stop signal");
    var stopped = new OperationStopped();
    OperationStopped rethrownStop =
        assertThrows(
            OperationStopped.class,
            () ->
                TargetPaths.preflight(
                    directory,
                    List.of("entry.bin"),
                    TargetPolicy.FAIL,
                    IoContext.destination(directory, Operation.EXTRACT),
                    failingPinCloseActions(
                        entry,
                        () -> {
                          throw stopped;
                        },
                        stopCleanup)));
    assertSame(stopped, rethrownStop);
    assertArrayEquals(new Throwable[] {stopCleanup}, rethrownStop.getSuppressed());

    // 4. Non-operational RuntimeException propagates unchanged with pin cleanup via addSuppressed
    var runtimeCleanup = new IOException("pin cleanup after runtime bug");
    var bug = new IllegalStateException("unexpected bug");
    IllegalStateException rethrownBug =
        assertThrows(
            IllegalStateException.class,
            () ->
                TargetPaths.preflight(
                    directory,
                    List.of("entry.bin"),
                    TargetPolicy.FAIL,
                    IoContext.destination(directory, Operation.EXTRACT),
                    failingPinCloseActions(
                        entry,
                        () -> {
                          throw bug;
                        },
                        runtimeCleanup)));
    assertSame(bug, rethrownBug);
    assertArrayEquals(new Throwable[] {runtimeCleanup}, rethrownBug.getSuppressed());
  }

  @FunctionalInterface
  private interface ThrowingInspect {
    PathIdentity.Snapshot run() throws IOException;
  }

  private static PublicationTransaction.FileActions failingPinCloseActions(
      Path failingTarget, ThrowingInspect onTargetInspect, IOException closeFailure) {
    return new PublicationTransaction.FileActions() {
      @Override
      PathIdentity.Snapshot inspect(Path path) throws IOException {
        if (path.equals(failingTarget)) return onTargetInspect.run();
        return super.inspect(path);
      }

      @Override
      PathIdentity.Pin pin(Path path) throws IOException {
        PathIdentity.Pin pinned = super.pin(path);
        return new PathIdentity.Pin() {
          @Override
          public PathIdentity.Snapshot snapshot() {
            return pinned.snapshot();
          }

          @Override
          public void close() throws IOException {
            pinned.close();
            throw closeFailure;
          }
        };
      }
    };
  }

  /** Requires a changed destination located exactly at {@link #caller()}. */
  private void assertCallerLocation(ArchiveException failure) {
    var primary = failure.primaryFailure();
    assertEquals(FailureKind.DESTINATION, primary.kind());
    assertEquals(OperationPhase.PUBLISHING, primary.phase());
    assertEquals(OptionalLong.of(3), primary.ordinal());
    assertEquals("extraction.destination-changed", primary.diagnosticIdentifier().orElseThrow());
  }

  /**
   * A publication caller's current location, deliberately unlike the PREFLIGHT context every plan
   * here is built with.
   */
  private IoContext caller() {
    return IoContext.destination(directory, Operation.EXTRACT)
        .at(OperationPhase.PUBLISHING, OptionalLong.of(3));
  }

  /**
   * Builds the plan using the same semantic location as the operation coordinator, through the
   * production filesystem actions publication passes.
   */
  private static TargetPaths preflight(Path root, List<String> names, TargetPolicy policy)
      throws Exception {
    return TargetPaths.preflight(
        root,
        names,
        policy,
        IoContext.destination(root, Operation.EXTRACT),
        new PublicationTransaction.FileActions());
  }

  /** Creates a directory junction without requiring the Windows symbolic-link privilege. */
  private static void createJunction(Path link, Path target) throws Exception {
    Process process =
        new ProcessBuilder("cmd", "/c", "mklink", "/J", link.toString(), target.toString())
            .redirectErrorStream(true)
            .start();
    String output =
        new String(
            process.getInputStream().readAllBytes(), java.nio.charset.StandardCharsets.UTF_8);
    assertEquals(0, process.waitFor(), output);
  }
}

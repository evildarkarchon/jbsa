package io.github.evildarkarchon.jbsa;

import static org.junit.jupiter.api.Assertions.*;
import static org.junit.jupiter.api.Assumptions.assumeTrue;

import java.io.ByteArrayInputStream;
import java.io.IOException;
import java.nio.ByteBuffer;
import java.nio.channels.Channels;
import java.nio.channels.FileChannel;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardOpenOption;
import java.nio.file.attribute.AclEntry;
import java.nio.file.attribute.AclEntryPermission;
import java.nio.file.attribute.AclEntryType;
import java.nio.file.attribute.AclFileAttributeView;
import java.nio.file.attribute.FileTime;
import java.nio.file.attribute.PosixFilePermissions;
import java.nio.file.attribute.UserPrincipal;
import java.util.ArrayList;
import java.util.List;
import java.util.Optional;
import java.util.OptionalLong;
import java.util.Set;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

/**
 * Pack's source-side failures are located at the source they read (ADR-0006): a source in the
 * location's {@code archive} field, and a generated source, which has no path, by its entry ordinal
 * and name alone. Neither is ever located at the pack's destination.
 */
class PackSourceLocationTest {
  private static final ArchiveEncoding GENERAL =
      new ArchiveEncoding(
          Optional.of(new WireVersion(1)), Optional.of(Ba2Subtype.GNRL), OptionalLong.empty());

  /** A generated source's read fault carries its ordinal and entry name, with no path at all. */
  @Test
  void generatedSourceFailureIsLocatedByOrdinalAndEntryName(@TempDir Path directory) {
    Path destination = directory.resolve("generated.ba2");
    var request =
        PackRequest.standard(
            destination,
            ArchiveFamily.FO4_GENERAL_BA2,
            GENERAL,
            List.of(
                new PackSource.GeneratedEntry(
                    "Data/Generated.bin",
                    4,
                    () -> {
                      throw new IOException("factory");
                    })),
            Optional.empty());

    var failure =
        assertThrows(
            ArchiveException.class,
            () -> BethesdaArchives.standard().pack(request, OperationControl.standard()));

    assertEquals(FailureKind.SOURCE, failure.kind());
    assertEquals(OperationPhase.PROCESSING, failure.primaryFailure().phase());
    assertEquals(OptionalLong.of(0), failure.primaryFailure().ordinal());
    var location = failure.primaryFailure().location().orElseThrow();
    assertEquals(Optional.empty(), location.archive());
    assertEquals(Optional.empty(), location.artifact());
    assertEquals(OptionalLong.of(0), location.entryOrdinal());
    assertEquals(Optional.of("Data/Generated.bin"), location.entryName());
    assertFalse(Files.exists(destination));
  }

  /**
   * A loose-file consumption failure during PROCESSING carries PROCESSING and the entry ordinal on
   * both Failure and DiagnosticLocation directly.
   */
  @Test
  void looseSourceConsumptionFailureCarriesProcessingPhaseAndEntryOrdinal(@TempDir Path directory)
      throws Exception {
    Path loose = directory.resolve("second.bin").toAbsolutePath().normalize();
    Files.write(loose, new byte[] {1, 2, 3});
    Path destination = directory.resolve("loose-changed.ba2");
    var planned =
        PackRequest.standard(
            destination,
            ArchiveFamily.FO4_GENERAL_BA2,
            GENERAL,
            List.of(
                new PackSource.GeneratedEntry(
                    "Data/a.bin",
                    2,
                    () -> {
                      Files.write(loose, new byte[] {1, 2, 3, 4});
                      return Channels.newChannel(new ByteArrayInputStream(new byte[] {1, 2}));
                    }),
                new PackSource.NamedFile("Data/b.bin", loose)),
            Optional.empty());
    var sequential = PackTestSupport.withWorkers(planned, new WorkerSelection.UpTo(1));

    var failure =
        assertThrows(
            ArchiveException.class,
            () -> BethesdaArchives.standard().pack(sequential, OperationControl.standard()));

    assertSourceProcessingFailure(failure, loose, 1, FailureKind.SOURCE, "source.changed");
    assertFalse(Files.exists(destination));
  }

  /**
   * A repacked-archive consumption failure during PROCESSING carries PROCESSING and the entry
   * ordinal on both Failure and DiagnosticLocation directly.
   */
  @Test
  void repackedSourceConsumptionFailureCarriesProcessingPhaseAndEntryOrdinal(
      @TempDir Path directory) throws Exception {
    Path sourceArchive = directory.resolve("source.ba2").toAbsolutePath().normalize();
    seedSingleEntryArchive(sourceArchive);

    Path destination = directory.resolve("repacked.ba2");
    var planned =
        PackRequest.standard(
            destination,
            ArchiveFamily.FO4_GENERAL_BA2,
            GENERAL,
            List.of(
                new PackSource.GeneratedEntry(
                    "Data/a.bin",
                    2,
                    () -> {
                      Files.write(sourceArchive, new byte[] {9, 9, 9, 9});
                      return Channels.newChannel(new ByteArrayInputStream(new byte[] {1, 2}));
                    }),
                new PackSource.DetectedPath(sourceArchive)),
            Optional.empty());
    var sequential = PackTestSupport.withWorkers(planned, new WorkerSelection.UpTo(1));

    var failure =
        assertThrows(
            ArchiveException.class,
            () -> BethesdaArchives.standard().pack(sequential, OperationControl.standard()));

    assertSourceProcessingFailure(failure, sourceArchive, 1, FailureKind.SOURCE, "source.changed");
    assertFalse(Files.exists(destination));
  }

  /**
   * A repacked-archive reopen failure during PROCESSING (after source revalidation passes) carries
   * PROCESSING and the entry ordinal on both Failure and DiagnosticLocation directly.
   */
  @Test
  void repackedSourceReopenFailureCarriesProcessingPhaseAndEntryOrdinal(@TempDir Path directory)
      throws Exception {
    Path sourceArchive = directory.resolve("source-corrupt.ba2").toAbsolutePath().normalize();
    seedSingleEntryArchive(sourceArchive);
    FileTime originalModified = Files.getLastModifiedTime(sourceArchive);

    Path destination = directory.resolve("repacked-corrupt.ba2");
    var planned =
        PackRequest.standard(
            destination,
            ArchiveFamily.FO4_GENERAL_BA2,
            GENERAL,
            List.of(
                new PackSource.GeneratedEntry(
                    "Data/a.bin",
                    2,
                    () -> {
                      // Overwrite header magic bytes in place while preserving file identity,
                      // length, and modification time so SourceFile.revalidate passes and
                      // PackSources reaches ArchiveReaders.open(processing, ...).
                      try (FileChannel channel =
                          FileChannel.open(sourceArchive, StandardOpenOption.WRITE)) {
                        ByteBuffer corrupt = ByteBuffer.wrap(new byte[] {0, 0, 0, 0});
                        while (corrupt.hasRemaining()) channel.write(corrupt);
                      }
                      Files.setLastModifiedTime(sourceArchive, originalModified);
                      return Channels.newChannel(new ByteArrayInputStream(new byte[] {1, 2}));
                    }),
                new PackSource.DetectedPath(sourceArchive)),
            Optional.empty());
    var sequential = PackTestSupport.withWorkers(planned, new WorkerSelection.UpTo(1));

    var failure =
        assertThrows(
            ArchiveException.class,
            () -> BethesdaArchives.standard().pack(sequential, OperationControl.standard()));

    assertSourceProcessingFailure(
        failure, sourceArchive, 1, FailureKind.FORMAT, "archive.unrecognized");
    assertFalse(Files.exists(destination));
  }

  /** Packs a single-entry General BA2 archive to use as a repacked pack source. */
  private static void seedSingleEntryArchive(Path sourceArchive) throws Exception {
    var seed =
        PackRequest.standard(
            sourceArchive,
            ArchiveFamily.FO4_GENERAL_BA2,
            GENERAL,
            List.of(
                new PackSource.GeneratedEntry(
                    "Data/b.bin",
                    3,
                    () -> Channels.newChannel(new ByteArrayInputStream(new byte[] {4, 5, 6})))),
            Optional.empty());
    BethesdaArchives.standard().pack(seed, OperationControl.standard());
  }

  /** Pins PROCESSING phase, entry ordinal, and source path on both Failure and Diagnostic. */
  private static void assertSourceProcessingFailure(
      ArchiveException failure, Path source, long ordinal, FailureKind kind, String identifier) {
    assertEquals(kind, failure.kind());
    assertEquals(Optional.of(identifier), failure.primaryFailure().diagnosticIdentifier());
    assertEquals(OperationPhase.PROCESSING, failure.primaryFailure().phase());
    assertEquals(OptionalLong.of(ordinal), failure.primaryFailure().ordinal());
    var location = failure.primaryFailure().location().orElseThrow();
    assertEquals(Optional.of(source), location.archive());
    assertEquals(Optional.empty(), location.artifact());
    assertEquals(OptionalLong.of(ordinal), location.entryOrdinal());
    var diagnostic = failure.diagnostics().getFirst();
    assertEquals(OperationPhase.PROCESSING, diagnostic.phase());
    assertEquals(Optional.of(source), diagnostic.location().archive());
    assertEquals(Optional.empty(), diagnostic.location().artifact());
    assertEquals(OptionalLong.of(ordinal), diagnostic.location().entryOrdinal());
  }

  /**
   * A raw fault while planning walks a detected directory, here a subdirectory it may not list, is
   * structured where it happens: SOURCE at the walked root, never an unstructured fault for the
   * operation template.
   */
  @Test
  void treeWalkFaultIsSourceAtTheWalkedRoot(@TempDir Path directory) throws Exception {
    Path root = directory.resolve("Data");
    Path locked = root.resolve("locked");
    Files.createDirectories(locked);
    Files.write(root.resolve("visible.bin"), new byte[] {1});
    Files.write(locked.resolve("hidden.bin"), new byte[] {2});
    Runnable restore = denyListing(locked);
    try {
      boolean denied;
      try (var listing = Files.newDirectoryStream(locked)) {
        denied = false;
      } catch (IOException expected) {
        denied = true;
      }
      // A superuser lists anything, so the fault cannot be provoked there.
      assumeTrue(denied, "The host lists a directory this test denied");
      var request =
          PackRequest.standard(
              directory.resolve("walked.ba2"),
              ArchiveFamily.FO4_GENERAL_BA2,
              GENERAL,
              List.of(new PackSource.DetectedPath(root)),
              Optional.empty());

      var failure =
          assertThrows(
              ArchiveException.class,
              () -> BethesdaArchives.standard().pack(request, OperationControl.standard()));

      assertEquals(FailureKind.SOURCE, failure.kind());
      assertEquals(
          Optional.of("operation.source-io"), failure.primaryFailure().diagnosticIdentifier());
      assertEquals(OperationPhase.PREFLIGHT, failure.primaryFailure().phase());
      var location = failure.primaryFailure().location().orElseThrow();
      assertEquals(Optional.of(root.toAbsolutePath().normalize()), location.archive());
      assertEquals(Optional.empty(), location.artifact());
    } finally {
      restore.run();
    }
  }

  /**
   * Denies listing one directory until the returned action runs: an ACL deny entry for the current
   * user on Windows, or no permissions at all on a POSIX host.
   */
  private static Runnable denyListing(Path directory) throws IOException {
    var posix =
        Files.getFileStore(directory).supportsFileAttributeView("posix")
            ? Files.getPosixFilePermissions(directory)
            : null;
    if (posix != null) {
      Files.setPosixFilePermissions(directory, PosixFilePermissions.fromString("---------"));
      return () -> {
        try {
          Files.setPosixFilePermissions(directory, posix);
        } catch (IOException failure) {
          throw new java.io.UncheckedIOException(failure);
        }
      };
    }
    AclFileAttributeView view = Files.getFileAttributeView(directory, AclFileAttributeView.class);
    UserPrincipal user =
        directory
            .getFileSystem()
            .getUserPrincipalLookupService()
            .lookupPrincipalByName(System.getProperty("user.name"));
    List<AclEntry> original = view.getAcl();
    List<AclEntry> denied = new ArrayList<>();
    denied.add(
        AclEntry.newBuilder()
            .setType(AclEntryType.DENY)
            .setPrincipal(user)
            .setPermissions(Set.of(AclEntryPermission.LIST_DIRECTORY))
            .build());
    denied.addAll(original);
    view.setAcl(denied);
    return () -> {
      try {
        view.setAcl(original);
      } catch (IOException failure) {
        throw new java.io.UncheckedIOException(failure);
      }
    };
  }
}

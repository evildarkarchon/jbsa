package io.github.evildarkarchon.jbsa.internal.pack;

import static org.junit.jupiter.api.Assertions.*;
import static org.junit.jupiter.api.Assumptions.assumeTrue;

import io.github.evildarkarchon.jbsa.*;
import io.github.evildarkarchon.jbsa.internal.io.IoContext;
import io.github.evildarkarchon.jbsa.internal.io.OperationSession;
import io.github.evildarkarchon.jbsa.internal.io.ResourceBudget;
import java.io.IOException;
import java.io.UncheckedIOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.FileSystem;
import java.nio.file.FileSystems;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.attribute.AclEntry;
import java.nio.file.attribute.AclEntryPermission;
import java.nio.file.attribute.AclEntryType;
import java.nio.file.attribute.AclFileAttributeView;
import java.nio.file.attribute.PosixFilePermissions;
import java.nio.file.attribute.UserPrincipal;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.zip.ZipEntry;
import java.util.zip.ZipOutputStream;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.condition.EnabledOnOs;
import org.junit.jupiter.api.condition.OS;
import org.junit.jupiter.api.io.TempDir;

/**
 * Portable tests for {@link PackSources#plan} under {@link PackOptions.UnusableSources#OMIT},
 * bypassing Windows-only active ANSI lookup so POSIX unreadable-root, unreadable-descendant,
 * symlink, FIFO, output-overlap, and zip-filesystem capability rules are verified on Linux/WSL as
 * well as Windows.
 */
class PackSourcesTest {
  @TempDir Path temporary;

  /**
   * Omits missing, unreadable root file/dir, indeterminate/unsupported archive, and preserves valid
   * sources.
   */
  @Test
  void omitsUnusableRootsOnBothPosixAndWindows() throws Exception {
    Path missing = temporary.resolve("missing");
    Path unreadableFile = Files.writeString(temporary.resolve("locked.txt"), "secret");
    Path unreadableDir = Files.createDirectory(temporary.resolve("locked-dir"));
    Files.writeString(unreadableDir.resolve("hidden.txt"), "hidden");
    Path indeterminate = Files.write(temporary.resolve("indet.bsa"), new byte[] {'B', 'S'});
    Path unsupported =
        Files.write(
            temporary.resolve("unsup.bsa"),
            new byte[] {'B', 'S', 'A', 0, 0x66, 0, 0, 0, 36, 0, 0, 0});
    Path valid = Files.createDirectory(temporary.resolve("valid"));
    Files.writeString(valid.resolve("kept.txt"), "kept");

    Runnable restoreFile = denyPermission(unreadableFile, AclEntryPermission.READ_DATA);
    Runnable restoreDir = denyPermission(unreadableDir, AclEntryPermission.LIST_DIRECTORY);
    try {
      assumeTrue(isReadDenied(unreadableFile), "Host reads a file this test denied");
      assumeTrue(isListingDenied(unreadableDir), "Host lists a directory this test denied");

      List<PackSources.Entry> entries =
          planOmit(
              temporary.resolve("out.bsa"),
              List.of(
                  new PackSource.DetectedPath(missing),
                  new PackSource.DetectedPath(unreadableFile),
                  new PackSource.DetectedPath(unreadableDir),
                  new PackSource.DetectedPath(indeterminate),
                  new PackSource.DetectedPath(unsupported),
                  new PackSource.DetectedPath(valid)));

      assertEquals(1, entries.size());
      assertEquals("kept.txt", entries.getFirst().displayName());
    } finally {
      restoreDir.run();
      restoreFile.run();
    }
  }

  /**
   * Omits symlinks and POSIX FIFOs (non-regular/non-directory roots) under UnusableSources.OMIT.
   */
  @Test
  @EnabledOnOs(OS.LINUX)
  void omitsPosixSymlinksAndFifosUnderOmit() throws Exception {
    Path targetDir = Files.createDirectory(temporary.resolve("target-dir"));
    Files.writeString(targetDir.resolve("from-link.txt"), "linked");
    Path dirLink = Files.createSymbolicLink(temporary.resolve("dir-link"), targetDir);

    Path targetFile = Files.writeString(temporary.resolve("target-file.txt"), "linked-file");
    Path fileLink = Files.createSymbolicLink(temporary.resolve("file-link.txt"), targetFile);

    Path fifo = temporary.resolve("named-pipe");
    Process mkfifo =
        new ProcessBuilder("mkfifo", fifo.toString()).redirectErrorStream(true).start();
    String output = new String(mkfifo.getInputStream().readAllBytes(), StandardCharsets.UTF_8);
    assertEquals(0, mkfifo.waitFor(), output);

    Path valid = Files.createDirectory(temporary.resolve("valid"));
    Files.writeString(valid.resolve("real.txt"), "real");

    List<PackSources.Entry> entries =
        planOmit(
            temporary.resolve("posix-out.bsa"),
            List.of(
                new PackSource.DetectedPath(dirLink),
                new PackSource.DetectedPath(fileLink),
                new PackSource.DetectedPath(fifo),
                new PackSource.DetectedPath(valid)));

    assertEquals(1, entries.size());
    assertEquals("real.txt", entries.getFirst().displayName());
  }

  /**
   * An unreadable descendant directory inside a readable root fails with SOURCE and is not omitted.
   */
  @Test
  void unreadableDescendantDirectoryInsideReadableRootFailsWithSource() throws Exception {
    Path root = Files.createDirectory(temporary.resolve("root"));
    Files.writeString(root.resolve("visible.txt"), "visible");
    Path lockedChild = Files.createDirectory(root.resolve("locked-child"));
    Files.writeString(lockedChild.resolve("nested.txt"), "nested");
    Path valid = Files.createDirectory(temporary.resolve("valid"));
    Files.writeString(valid.resolve("ok.txt"), "ok");

    Runnable restore = denyPermission(lockedChild, AclEntryPermission.LIST_DIRECTORY);
    try {
      assumeTrue(isListingDenied(lockedChild), "Host lists a directory this test denied");
      ArchiveException failure =
          assertThrows(
              ArchiveException.class,
              () ->
                  planOmit(
                      temporary.resolve("descendant.bsa"),
                      List.of(
                          new PackSource.DetectedPath(root), new PackSource.DetectedPath(valid))));
      assertEquals(FailureKind.SOURCE, failure.kind());
    } finally {
      restore.run();
    }
  }

  /**
   * Output overlap, zip: FS capability, missing NamedFile, and unmappable loose names are never
   * swallowed.
   */
  @Test
  void neverSwallowsOverlapCapabilityNamedFileOrInvalidEncodeName() throws Exception {
    Path valid = Files.createDirectory(temporary.resolve("valid"));
    Files.writeString(valid.resolve("ok.txt"), "ok");

    // Destination and Archive Part sibling overlap.
    Path target = temporary.resolve("overlap.bsa");
    for (Path alias : List.of(target, temporary.resolve("overlap2.bsa"))) {
      ArchiveException overlap =
          assertThrows(
              ArchiveException.class,
              () ->
                  planOmit(
                      target,
                      List.of(
                          new PackSource.DetectedPath(alias), new PackSource.DetectedPath(valid))));
      assertEquals(FailureKind.POLICY, overlap.kind());
      assertEquals(
          Optional.of("source.output-overlap"), overlap.primaryFailure().diagnosticIdentifier());
    }

    // zip: FS DetectedPath throws CAPABILITY.
    Path zipFile = temporary.resolve("virtual.zip");
    try (ZipOutputStream zip = new ZipOutputStream(Files.newOutputStream(zipFile))) {
      zip.putNextEntry(new ZipEntry("entry.txt"));
      zip.write("zip".getBytes(StandardCharsets.UTF_8));
      zip.closeEntry();
    }
    try (FileSystem zipFs = FileSystems.newFileSystem(zipFile)) {
      ArchiveException capability =
          assertThrows(
              ArchiveException.class,
              () ->
                  planOmit(
                      temporary.resolve("zip.bsa"),
                      List.of(
                          new PackSource.DetectedPath(zipFs.getPath("/entry.txt")),
                          new PackSource.DetectedPath(valid))));
      assertEquals(FailureKind.CAPABILITY, capability.kind());
      assertEquals(
          Optional.of("source.identity-unavailable"),
          capability.primaryFailure().diagnosticIdentifier());
    }

    // Missing NamedFile is never omitted.
    ArchiveException named =
        assertThrows(
            ArchiveException.class,
            () ->
                planOmit(
                    temporary.resolve("named.bsa"),
                    List.of(
                        new PackSource.NamedFile("a.txt", temporary.resolve("absent.txt")),
                        new PackSource.DetectedPath(valid))));
    assertEquals(FailureKind.SOURCE, named.kind());

    // Loose file with unmappable name in US-ASCII fails with POLICY pack.invalid-encode-name.
    Path nonAscii = Files.writeString(temporary.resolve("caf\u00e9.txt"), "hi");
    ArchiveException invalidName =
        assertThrows(
            ArchiveException.class,
            () ->
                planOmitWithCharset(
                    temporary.resolve("non-ascii.bsa"),
                    List.of(
                        new PackSource.DetectedPath(nonAscii), new PackSource.DetectedPath(valid)),
                    StandardCharsets.US_ASCII));
    assertEquals(FailureKind.POLICY, invalidName.kind());
    assertEquals(
        Optional.of("pack.invalid-encode-name"),
        invalidName.primaryFailure().diagnosticIdentifier());
  }

  private List<PackSources.Entry> planOmit(Path destination, List<PackSource> sources)
      throws IOException {
    return planOmitWithCharset(destination, sources, StandardCharsets.ISO_8859_1);
  }

  private List<PackSources.Entry> planOmitWithCharset(
      Path destination, List<PackSource> sources, java.nio.charset.Charset charset)
      throws IOException {
    PackOptions omit =
        new PackOptions(
            List.of(),
            PackOptions.Compression.FAMILY_DEFAULT,
            true,
            new PackOptions.Splitting.FamilyDefault(),
            FlagSelection.AUTOMATIC,
            FlagSelection.AUTOMATIC,
            Map.of(),
            PackOptions.UnusableSources.OMIT);
    PackRequest request =
        new PackRequest(
            destination,
            ArchiveFamily.TES3_BSA,
            ArchiveEncoding.tes3(),
            Optional.of(CompatibilityProfile.BSARCH_1_0_V1),
            sources,
            TargetPolicy.FAIL,
            DiagnosticPolicy.standard(),
            ResourceLimits.standard(),
            WorkerSelection.AUTOMATIC,
            omit,
            Optional.empty());
    OperationSession session =
        new OperationSession(
            Operation.PACK,
            request.resourceLimits(),
            request.diagnosticPolicy(),
            OperationControl.standard());
    IoContext context = IoContext.destination(destination, Operation.PACK);
    try (ResourceBudget budget = ResourceBudget.forMutation(request.resourceLimits(), context)) {
      session.begin();
      return PackSources.plan(request, session, budget, charset);
    }
  }

  private static boolean isListingDenied(Path directory) {
    try (var listing = Files.newDirectoryStream(directory)) {
      listing.iterator().hasNext();
      return false;
    } catch (IOException expected) {
      return true;
    }
  }

  private static boolean isReadDenied(Path file) {
    try (var input = Files.newInputStream(file)) {
      input.read();
      return false;
    } catch (IOException expected) {
      return true;
    }
  }

  private static Runnable denyPermission(Path path, AclEntryPermission windowsPermission)
      throws IOException {
    var posix =
        Files.getFileStore(path).supportsFileAttributeView("posix")
            ? Files.getPosixFilePermissions(path)
            : null;
    if (posix != null) {
      Files.setPosixFilePermissions(path, PosixFilePermissions.fromString("---------"));
      return () -> {
        try {
          Files.setPosixFilePermissions(path, posix);
        } catch (IOException failure) {
          throw new UncheckedIOException(failure);
        }
      };
    }
    AclFileAttributeView view = Files.getFileAttributeView(path, AclFileAttributeView.class);
    UserPrincipal user =
        path.getFileSystem()
            .getUserPrincipalLookupService()
            .lookupPrincipalByName(System.getProperty("user.name"));
    List<AclEntry> original = view.getAcl();
    List<AclEntry> denied = new ArrayList<>();
    denied.add(
        AclEntry.newBuilder()
            .setType(AclEntryType.DENY)
            .setPrincipal(user)
            .setPermissions(Set.of(windowsPermission))
            .build());
    denied.addAll(original);
    view.setAcl(denied);
    return () -> {
      try {
        view.setAcl(original);
      } catch (IOException failure) {
        throw new UncheckedIOException(failure);
      }
    };
  }
}

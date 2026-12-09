package io.github.evildarkarchon.jbsa;

import static org.junit.jupiter.api.Assertions.*;
import static org.junit.jupiter.api.Assumptions.assumeTrue;

import java.nio.channels.Channels;
import java.nio.charset.StandardCharsets;
import java.nio.file.FileSystem;
import java.nio.file.FileSystemException;
import java.nio.file.FileSystems;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.HexFormat;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.zip.ZipEntry;
import java.util.zip.ZipOutputStream;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.condition.EnabledOnOs;
import org.junit.jupiter.api.condition.OS;
import org.junit.jupiter.api.io.TempDir;

/** Public pack seam tests for profile-gated {@link PackOptions.UnusableSources} behavior. */
class PackUnusableSourcesTest {
  private static final String STARFIELD_V3_ZLIB_FALLBACK =
      "42544458 03000000 474e524c 01000000 5400000000000000 0100000000000000 02000000 "
          + "7400bca3 74787400 ce51b53a 00011000 4800000000000000 0c000000 01000000 0df0adba "
          + "78da010100feff0700080008 0700 612f622e747874";

  private static final String ZERO_ENTRY_NONCANONICAL_BA2 =
      "42544458 01000000 474e524c 00000000 0000000000000000 ff";

  private static final String MISSING_NAME_TABLE_BA2 =
      "42544458 01000000 474e524c 01000000 0000000000000000 "
          + "7400bca3 74787400 ce51b53a 00011000 3c00000000000000 00000000 01000000 0df0adba "
          + "07";

  /**
   * Conforming Fallout 4 General BA2 containing one entry named {@code a/caf<C3><A9>.txt}, which
   * decodes to non-ASCII text with a valid NormalizedNameIdentity under active Windows ANSI code
   * pages (including CP1252 and UTF-8) but is unmappable in TES3 US-ASCII target encoding.
   */
  private static final String NON_ASCII_NAMED_BA2 =
      "42544458 01000000 474e524c 01000000 3d00000000000000 "
          + "00000000 74787400 00000000 00011000 3c00000000000000 00000000 01000000 0df0adba "
          + "07 0b00 612f636166c3a92e747874";

  @TempDir Path temporary;

  /**
   * Under strict admission, an unreadable regular-file DetectedPath fails as SOURCE under
   * Operation.PACK rather than leaking Operation.DETECT.
   */
  @Test
  void unreadableRegularFileUnderStrictModeReportsPackOperation() throws Exception {
    Path unreadable = Files.writeString(temporary.resolve("locked.txt"), "secret");
    Runnable restore = TestFilePermissions.denyRead(unreadable);
    try {
      assumeTrue(
          TestFilePermissions.isReadDenied(unreadable), "Host reads a file this test denied");
      PackRequest request =
          PackRequest.standard(
              temporary.resolve("strict.bsa"),
              ArchiveFamily.TES3_BSA,
              ArchiveEncoding.tes3(),
              List.of(new PackSource.DetectedPath(unreadable)),
              Optional.empty());

      ArchiveException failure =
          assertThrows(
              ArchiveException.class,
              () -> BethesdaArchives.standard().pack(request, OperationControl.standard()));

      assertEquals(FailureKind.SOURCE, failure.kind());
      assertFalse(failure.diagnostics().isEmpty());
      assertEquals(Operation.PACK, failure.diagnostics().getFirst().operation());
      assertEquals(OperationPhase.PREFLIGHT, failure.primaryFailure().phase());
    } finally {
      restore.run();
    }
  }

  /**
   * Under BSARCH_1_0_V1 + UnusableSources.OMIT, unusable DetectedPath roots are omitted while
   * surviving sources pack in operand order; strict mode under BSARCH_1_0_V1 still fails, and
   * omitting every source fails with empty-entry-set.
   */
  @Test
  // The compatibility profile reads the Windows active ANSI code page (GetACP).
  @EnabledOnOs(OS.WINDOWS)
  void omitsUnusableDetectedPathRootsAndPreservesOperandOrder() throws Exception {
    Path missing = temporary.resolve("missing-root");
    Path junctionTarget = Files.createDirectory(temporary.resolve("junction-target"));
    Files.writeString(junctionTarget.resolve("from-junction.txt"), "junction");
    Path junction = temporary.resolve("junction-root");
    createWindowsJunction(junction, junctionTarget);

    Path unreadableFile = Files.writeString(temporary.resolve("locked-root.txt"), "locked");
    Path unreadableDir = Files.createDirectory(temporary.resolve("locked-dir"));
    Files.writeString(unreadableDir.resolve("hidden.txt"), "hidden");

    Path indeterminate = Files.write(temporary.resolve("indeterminate.bsa"), new byte[] {'B', 'S'});
    Path unsupported =
        Files.write(
            temporary.resolve("unsupported.bsa"),
            new byte[] {'B', 'S', 'A', 0, 0x66, 0, 0, 0, 36, 0, 0, 0});
    Path malformed =
        Files.write(
            temporary.resolve("malformed.bsa"), new byte[] {'B', 'S', 'A', 0, 0x68, 0, 0, 0});

    Path firstValid = Files.createDirectory(temporary.resolve("first-valid"));
    Files.writeString(firstValid.resolve("common.txt"), "first");
    Files.writeString(firstValid.resolve("only-first.txt"), "one");

    Path secondValid = Files.createDirectory(temporary.resolve("second-valid"));
    Files.writeString(secondValid.resolve("common.txt"), "second");
    Files.writeString(secondValid.resolve("only-second.txt"), "two");

    Runnable restoreFile = TestFilePermissions.denyRead(unreadableFile);
    Runnable restoreDir = TestFilePermissions.denyListing(unreadableDir);
    try {
      assumeTrue(
          TestFilePermissions.isReadDenied(unreadableFile), "Host reads a file this test denied");
      assumeTrue(
          TestFilePermissions.isListingDenied(unreadableDir),
          "Host lists a directory this test denied");

      List<PackSource> sources =
          List.of(
              new PackSource.DetectedPath(missing),
              new PackSource.DetectedPath(junction),
              new PackSource.DetectedPath(unreadableFile),
              new PackSource.DetectedPath(unreadableDir),
              new PackSource.DetectedPath(indeterminate),
              new PackSource.DetectedPath(unsupported),
              new PackSource.DetectedPath(malformed),
              new PackSource.DetectedPath(firstValid),
              new PackSource.DetectedPath(secondValid));

      // BSARCH_1_0_V1 without UnusableSources.OMIT keeps strict admission.
      Path strictOut = temporary.resolve("profile-strict.bsa");
      PackRequest strictProfiled =
          profiledTes3Request(
              strictOut,
              sources,
              PackOptions.standard(),
              DiagnosticPolicy.standard(),
              ResourceLimits.standard());
      ArchiveException strictFailure =
          assertThrows(
              ArchiveException.class,
              () -> BethesdaArchives.standard().pack(strictProfiled, OperationControl.standard()));
      assertEquals(FailureKind.SOURCE, strictFailure.kind());
      assertFalse(Files.exists(strictOut));

      // With UnusableSources.OMIT, unusable roots are dropped and surviving sources overlay in
      // order.
      Path packedOut = temporary.resolve("profile-omit.bsa");
      PackRequest omitRequest =
          profiledTes3Request(
              packedOut,
              sources,
              omitOptions(),
              DiagnosticPolicy.standard(),
              ResourceLimits.standard());
      OperationReport report =
          BethesdaArchives.standard().pack(omitRequest, OperationControl.standard());
      assertEquals(1, report.archiveParts().size());
      assertEquals(3, report.archiveParts().getFirst().entryCount());

      try (OpenArchive archive =
          BethesdaArchives.standard().open(packedOut, OpenOptions.standard())) {
        assertEquals("second", readEntry(archive, "common.txt"));
        assertEquals("one", readEntry(archive, "only-first.txt"));
        assertEquals("two", readEntry(archive, "only-second.txt"));
      }

      // If nothing survives omission, pack fails with the family's empty-entry-set policy failure.
      Path emptyOut = temporary.resolve("all-omitted.bsa");
      PackRequest emptyRequest =
          profiledTes3Request(
              emptyOut,
              List.of(
                  new PackSource.DetectedPath(missing),
                  new PackSource.DetectedPath(junction),
                  new PackSource.DetectedPath(malformed)),
              omitOptions(),
              DiagnosticPolicy.standard(),
              ResourceLimits.standard());
      ArchiveException emptyFailure =
          assertThrows(
              ArchiveException.class,
              () -> BethesdaArchives.standard().pack(emptyRequest, OperationControl.standard()));
      assertEquals(FailureKind.POLICY, emptyFailure.kind());
      assertEquals(
          Optional.of("tes3.empty-entry-set"),
          emptyFailure.primaryFailure().diagnosticIdentifier());
      assertFalse(Files.exists(emptyOut));
    } finally {
      restoreDir.run();
      restoreFile.run();
      Files.deleteIfExists(junction);
    }
  }

  /**
   * Under BSARCH_1_0_V1 + UnusableSources.OMIT, file and directory symbolic links declared as
   * DetectedPath roots are omitted while strict mode rejects them.
   */
  @Test
  // The compatibility profile reads the Windows active ANSI code page (GetACP).
  @EnabledOnOs(OS.WINDOWS)
  void omitsSymbolicLinkDetectedPathRootsUnderOmit() throws Exception {
    Path targetFile = Files.writeString(temporary.resolve("symlink-target.txt"), "from-file-link");
    Path targetDir = Files.createDirectory(temporary.resolve("symlink-target-dir"));
    Files.writeString(targetDir.resolve("from-dir-link.txt"), "from-dir-link");

    Path fileLink = temporary.resolve("file-symlink.txt");
    Path dirLink = temporary.resolve("dir-symlink");
    try {
      Files.createSymbolicLink(fileLink, targetFile);
      Files.createSymbolicLink(dirLink, targetDir);
    } catch (FileSystemException | UnsupportedOperationException unsupported) {
      Files.deleteIfExists(fileLink);
      Files.deleteIfExists(dirLink);
      assumeTrue(false, "Host does not permit symbolic link creation: " + unsupported.getMessage());
    }

    Path valid = Files.createDirectory(temporary.resolve("symlink-valid"));
    Files.writeString(valid.resolve("kept.txt"), "kept");
    try {
      for (Path link : List.of(fileLink, dirLink)) {
        Path strictOut = temporary.resolve("strict-" + link.getFileName() + ".bsa");
        ArchiveException strictFailure =
            assertThrows(
                ArchiveException.class,
                () ->
                    BethesdaArchives.standard()
                        .pack(
                            profiledTes3Request(
                                strictOut,
                                List.of(
                                    new PackSource.DetectedPath(link),
                                    new PackSource.DetectedPath(valid)),
                                PackOptions.standard(),
                                DiagnosticPolicy.standard(),
                                ResourceLimits.standard()),
                            OperationControl.standard()));
        assertEquals(FailureKind.SOURCE, strictFailure.kind());
        assertEquals(
            Optional.of("source.not-regular"),
            strictFailure.primaryFailure().diagnosticIdentifier());
        assertFalse(Files.exists(strictOut));
      }

      Path packedOut = temporary.resolve("omit-symlinks.bsa");
      OperationReport report =
          BethesdaArchives.standard()
              .pack(
                  profiledTes3Request(
                      packedOut,
                      List.of(
                          new PackSource.DetectedPath(fileLink),
                          new PackSource.DetectedPath(dirLink),
                          new PackSource.DetectedPath(valid)),
                      omitOptions(),
                      DiagnosticPolicy.standard(),
                      ResourceLimits.standard()),
                  OperationControl.standard());
      assertEquals(1, report.archiveParts().getFirst().entryCount());
      try (OpenArchive archive =
          BethesdaArchives.standard().open(packedOut, OpenOptions.standard())) {
        assertEquals("kept", readEntry(archive, "kept.txt"));
      }
    } finally {
      Files.deleteIfExists(dirLink);
      Files.deleteIfExists(fileLink);
    }
  }

  /**
   * Under BSARCH_1_0_V1 + UnusableSources.OMIT, a non-regular/non-directory Windows device root
   * ({@code \\.\NUL}) is omitted while strict mode rejects it as SOURCE.
   */
  @Test
  // The compatibility profile reads the Windows active ANSI code page (GetACP).
  @EnabledOnOs(OS.WINDOWS)
  void omitsNonRegularDeviceDetectedPathRootUnderOmit() throws Exception {
    Path device = Path.of("\\\\.\\NUL");
    Path valid = Files.createDirectory(temporary.resolve("device-valid"));
    Files.writeString(valid.resolve("kept.txt"), "kept");

    Path strictOut = temporary.resolve("strict-device.bsa");
    ArchiveException strictFailure =
        assertThrows(
            ArchiveException.class,
            () ->
                BethesdaArchives.standard()
                    .pack(
                        profiledTes3Request(
                            strictOut,
                            List.of(
                                new PackSource.DetectedPath(device),
                                new PackSource.DetectedPath(valid)),
                            PackOptions.standard(),
                            DiagnosticPolicy.standard(),
                            ResourceLimits.standard()),
                        OperationControl.standard()));
    assertEquals(FailureKind.SOURCE, strictFailure.kind());
    assertFalse(Files.exists(strictOut));

    Path packedOut = temporary.resolve("omit-device.bsa");
    OperationReport report =
        BethesdaArchives.standard()
            .pack(
                profiledTes3Request(
                    packedOut,
                    List.of(
                        new PackSource.DetectedPath(device), new PackSource.DetectedPath(valid)),
                    omitOptions(),
                    DiagnosticPolicy.standard(),
                    ResourceLimits.standard()),
                OperationControl.standard());
    assertEquals(1, report.archiveParts().getFirst().entryCount());
    try (OpenArchive archive =
        BethesdaArchives.standard().open(packedOut, OpenOptions.standard())) {
      assertEquals("kept", readEntry(archive, "kept.txt"));
    }
  }

  /**
   * Under BSARCH_1_0_V1 + UnusableSources.OMIT, a readable source archive whose entry has a valid
   * NormalizedNameIdentity under the source encoding but is unmappable in the target family's
   * encoding fails with POLICY pack.invalid-encode-name rather than being omitted.
   */
  @Test
  // The compatibility profile reads the Windows active ANSI code page (GetACP).
  @EnabledOnOs(OS.WINDOWS)
  void failsWithInvalidEncodeNameWhenSourceArchiveEntryIsUnmappableInTargetEncoding()
      throws Exception {
    Path nonAsciiArchive =
        Files.write(temporary.resolve("non-ascii-entry.ba2"), hex(NON_ASCII_NAMED_BA2));
    ArchiveInspection inspection =
        BethesdaArchives.standard()
            .inspect(
                nonAsciiArchive,
                new OpenOptions(
                    Optional.of(CompatibilityProfile.BSARCH_1_0_V1),
                    ResourceLimits.standard(),
                    Optional.empty()));
    assertEquals(ArchiveDisposition.CONFORMING, inspection.assessment().disposition());
    assertEquals(1, inspection.entries().size());
    assertTrue(
        inspection.entries().getFirst().normalizedNameIdentity().isPresent(),
        "Source archive entry must carry a NormalizedNameIdentity before target encoding");

    Path valid = Files.createDirectory(temporary.resolve("unmappable-valid"));
    Files.writeString(valid.resolve("ok.txt"), "ok");
    Path destination = temporary.resolve("unmappable-archive-entry.bsa");
    ArchiveException failure =
        assertThrows(
            ArchiveException.class,
            () ->
                BethesdaArchives.standard()
                    .pack(
                        profiledTes3Request(
                            destination,
                            List.of(
                                new PackSource.DetectedPath(nonAsciiArchive),
                                new PackSource.DetectedPath(valid)),
                            omitOptions(),
                            DiagnosticPolicy.standard(),
                            ResourceLimits.standard()),
                        OperationControl.standard()));
    assertEquals(FailureKind.POLICY, failure.kind());
    assertEquals(
        Optional.of("pack.invalid-encode-name"), failure.primaryFailure().diagnosticIdentifier());
    assertFalse(Files.exists(destination));
  }

  /**
   * Under UnusableSources.OMIT, output-overlap, policy, capability, cancellation, unreadable
   * descendants inside a readable root, and missing NamedFile sources are never swallowed.
   */
  @Test
  // The compatibility profile reads the Windows active ANSI code page (GetACP).
  @EnabledOnOs(OS.WINDOWS)
  void neverSwallowsOutputOverlapPolicyCapabilityCancellationDescendantOrNamedFile()
      throws Exception {
    Path valid = Files.createDirectory(temporary.resolve("valid-non-swallow"));
    Files.writeString(valid.resolve("ok.txt"), "ok");

    // 1. Output-overlap (requested destination and numbered Archive Part sibling, even absent).
    Path overlapTarget = temporary.resolve("overlap.bsa");
    for (Path alias : List.of(overlapTarget, temporary.resolve("overlap2.bsa"))) {
      PackRequest request =
          profiledTes3Request(
              overlapTarget,
              List.of(new PackSource.DetectedPath(alias), new PackSource.DetectedPath(valid)),
              omitOptions(),
              DiagnosticPolicy.standard(),
              ResourceLimits.standard());
      ArchiveException failure =
          assertThrows(
              ArchiveException.class,
              () -> BethesdaArchives.standard().pack(request, OperationControl.standard()));
      assertEquals(FailureKind.POLICY, failure.kind());
      assertEquals(
          Optional.of("source.output-overlap"), failure.primaryFailure().diagnosticIdentifier());
      assertFalse(Files.exists(overlapTarget));
    }

    // 2. ResourceLimits breach on a source archive is POLICY, never swallowed.
    Path smallArchive = temporary.resolve("small-source.bsa");
    BethesdaArchives.standard()
        .pack(
            PackRequest.standard(
                smallArchive,
                ArchiveFamily.TES3_BSA,
                ArchiveEncoding.tes3(),
                List.of(new PackSource.DetectedPath(valid)),
                Optional.empty()),
            OperationControl.standard());
    ResourceLimits zeroEntries = new ResourceLimits(0, 1_000_000, 1_000_000, 1_000_000, 10, 10, 10);
    PackRequest limited =
        profiledTes3Request(
            temporary.resolve("limited.bsa"),
            List.of(new PackSource.DetectedPath(smallArchive), new PackSource.DetectedPath(valid)),
            omitOptions(),
            DiagnosticPolicy.standard(),
            zeroEntries);
    ArchiveException limitFailure =
        assertThrows(
            ArchiveException.class,
            () -> BethesdaArchives.standard().pack(limited, OperationControl.standard()));
    assertEquals(FailureKind.POLICY, limitFailure.kind());
    assertEquals(
        Optional.of("operation.resource-limit"),
        limitFailure.primaryFailure().diagnosticIdentifier());

    // 3. DiagnosticPolicy rejecting a source archive warning is POLICY, never swallowed.
    Path noncanonicalZero =
        Files.write(temporary.resolve("zero-trailing.ba2"), hex(ZERO_ENTRY_NONCANONICAL_BA2));
    DiagnosticPolicy rejectTrailing = new DiagnosticPolicy(Set.of("ba2.trailing-data"));
    PackRequest rejectedWarning =
        profiledTes3Request(
            temporary.resolve("rejected-warning.bsa"),
            List.of(
                new PackSource.DetectedPath(noncanonicalZero), new PackSource.DetectedPath(valid)),
            omitOptions(),
            rejectTrailing,
            ResourceLimits.standard());
    ArchiveException warningFailure =
        assertThrows(
            ArchiveException.class,
            () -> BethesdaArchives.standard().pack(rejectedWarning, OperationControl.standard()));
    assertEquals(FailureKind.POLICY, warningFailure.kind());

    // 4. Source archive entry without NormalizedNameIdentity fails with POLICY
    // pack.invalid-encode-name.
    Path missingNames =
        Files.write(temporary.resolve("missing-names.ba2"), hex(MISSING_NAME_TABLE_BA2));
    PackRequest badArchiveName =
        profiledTes3Request(
            temporary.resolve("bad-archive-name.bsa"),
            List.of(new PackSource.DetectedPath(missingNames), new PackSource.DetectedPath(valid)),
            omitOptions(),
            DiagnosticPolicy.standard(),
            ResourceLimits.standard());
    ArchiveException badNameFailure =
        assertThrows(
            ArchiveException.class,
            () -> BethesdaArchives.standard().pack(badArchiveName, OperationControl.standard()));
    assertEquals(FailureKind.POLICY, badNameFailure.kind());
    assertEquals(
        Optional.of("pack.invalid-encode-name"),
        badNameFailure.primaryFailure().diagnosticIdentifier());

    // 5. CAPABILITY: DetectedPath on a zip: filesystem without stable file identity is never
    // swallowed.
    Path zipFile = temporary.resolve("virtual.zip");
    try (ZipOutputStream zip = new ZipOutputStream(Files.newOutputStream(zipFile))) {
      zip.putNextEntry(new ZipEntry("entry.txt"));
      zip.write("zip-bytes".getBytes(StandardCharsets.UTF_8));
      zip.closeEntry();
    }
    try (FileSystem zipFs = FileSystems.newFileSystem(zipFile)) {
      Path zipEntry = zipFs.getPath("/entry.txt");
      PackRequest zipRequest =
          profiledTes3Request(
              temporary.resolve("zip-cap.bsa"),
              List.of(new PackSource.DetectedPath(zipEntry), new PackSource.DetectedPath(valid)),
              omitOptions(),
              DiagnosticPolicy.standard(),
              ResourceLimits.standard());
      ArchiveException capFailure =
          assertThrows(
              ArchiveException.class,
              () -> BethesdaArchives.standard().pack(zipRequest, OperationControl.standard()));
      assertEquals(FailureKind.CAPABILITY, capFailure.kind());
      assertEquals(
          Optional.of("source.identity-unavailable"),
          capFailure.primaryFailure().diagnosticIdentifier());
    }

    // 6. CANCELLED: Cooperative Cancellation during preflight is never swallowed.
    AtomicBoolean cancelled = new AtomicBoolean(true);
    PackRequest cancelRequest =
        profiledTes3Request(
            temporary.resolve("cancelled.bsa"),
            List.of(
                new PackSource.DetectedPath(temporary.resolve("absent")),
                new PackSource.DetectedPath(valid)),
            omitOptions(),
            DiagnosticPolicy.standard(),
            ResourceLimits.standard());
    ArchiveCancelledException cancelFailure =
        assertThrows(
            ArchiveCancelledException.class,
            () ->
                BethesdaArchives.standard()
                    .pack(cancelRequest, new OperationControl(snapshot -> {}, cancelled::get)));
    assertEquals(FailureKind.CANCELLED, cancelFailure.kind());

    // 7. Unreadable descendant directory inside a readable directory root fails with SOURCE.
    Path parentRoot = Files.createDirectory(temporary.resolve("readable-root"));
    Files.writeString(parentRoot.resolve("visible.txt"), "visible");
    Path lockedChildDir = Files.createDirectory(parentRoot.resolve("locked-child"));
    Files.writeString(lockedChildDir.resolve("nested.txt"), "nested");
    Runnable restoreChildDir = TestFilePermissions.denyListing(lockedChildDir);
    try {
      assumeTrue(
          TestFilePermissions.isListingDenied(lockedChildDir),
          "Host lists a directory this test denied");
      PackRequest descendantDirRequest =
          profiledTes3Request(
              temporary.resolve("descendant-dir.bsa"),
              List.of(new PackSource.DetectedPath(parentRoot), new PackSource.DetectedPath(valid)),
              omitOptions(),
              DiagnosticPolicy.standard(),
              ResourceLimits.standard());
      ArchiveException descendantFailure =
          assertThrows(
              ArchiveException.class,
              () ->
                  BethesdaArchives.standard()
                      .pack(descendantDirRequest, OperationControl.standard()));
      assertEquals(FailureKind.SOURCE, descendantFailure.kind());
    } finally {
      restoreChildDir.run();
    }

    // 8. Unreadable descendant regular file inside a readable directory root fails with SOURCE.
    Path lockedChildFile = Files.writeString(parentRoot.resolve("locked-file.txt"), "secret");
    Runnable restoreChildFile = TestFilePermissions.denyRead(lockedChildFile);
    try {
      assumeTrue(
          TestFilePermissions.isReadDenied(lockedChildFile), "Host reads a file this test denied");
      PackRequest descendantFileRequest =
          profiledTes3Request(
              temporary.resolve("descendant-file.bsa"),
              List.of(new PackSource.DetectedPath(parentRoot), new PackSource.DetectedPath(valid)),
              omitOptions(),
              DiagnosticPolicy.standard(),
              ResourceLimits.standard());
      ArchiveException descendantFileFailure =
          assertThrows(
              ArchiveException.class,
              () ->
                  BethesdaArchives.standard()
                      .pack(descendantFileRequest, OperationControl.standard()));
      assertEquals(FailureKind.SOURCE, descendantFileFailure.kind());
    } finally {
      restoreChildFile.run();
    }

    // 9. Missing PackSource.NamedFile keeps strict admission even under UnusableSources.OMIT.
    PackRequest missingNamed =
        profiledTes3Request(
            temporary.resolve("missing-named.bsa"),
            List.of(
                new PackSource.NamedFile("data/missing.txt", temporary.resolve("no-such-file.txt")),
                new PackSource.DetectedPath(valid)),
            omitOptions(),
            DiagnosticPolicy.standard(),
            ResourceLimits.standard());
    ArchiveException namedFailure =
        assertThrows(
            ArchiveException.class,
            () -> BethesdaArchives.standard().pack(missingNamed, OperationControl.standard()));
    assertEquals(FailureKind.SOURCE, namedFailure.kind());
  }

  /**
   * Under BSARCH_1_0_V1 + UnusableSources.OMIT, Starfield v3 zlib-fallback archives are admitted
   * and repacked in a single pass, and readable 0-entry (including noncanonical) archives are
   * treated as usable empty sources retaining their assessment and diagnostics.
   */
  @Test
  // The compatibility profile reads the Windows active ANSI code page (GetACP).
  @EnabledOnOs(OS.WINDOWS)
  void admitsStarfieldV3ZlibFallbackAndTreatsReadableZeroEntryArchivesAsUsableEmpty()
      throws Exception {
    Path sf3Fallback =
        Files.write(temporary.resolve("sf3-fallback.ba2"), hex(STARFIELD_V3_ZLIB_FALLBACK));
    Path repackedOut = temporary.resolve("repacked-sf3.bsa");
    PackRequest repackRequest =
        profiledTes3Request(
            repackedOut,
            List.of(new PackSource.DetectedPath(sf3Fallback)),
            omitOptions(),
            DiagnosticPolicy.standard(),
            ResourceLimits.standard());
    OperationReport repackReport =
        BethesdaArchives.standard().pack(repackRequest, OperationControl.standard());
    assertEquals(1, repackReport.archiveParts().size());
    assertEquals(1, repackReport.archiveParts().getFirst().entryCount());
    assertTrue(
        repackReport.diagnostics().stream()
            .anyMatch(d -> d.identifier().equals("ba2.sf3-zlib-fallback")),
        repackReport.diagnostics().toString());
    try (OpenArchive archive =
        BethesdaArchives.standard().open(repackedOut, OpenOptions.standard())) {
      assertEquals(1, archive.entryCount());
      try (EntryContent content = archive.entry(0).openContent()) {
        assertArrayEquals(new byte[] {7}, Channels.newInputStream(content).readAllBytes());
      }
    }

    // Readable 0-entry Tolerated Noncanonical Archive paired with a usable source retains its
    // assessment and trailing-data diagnostic.
    Path zeroNoncanonical =
        Files.write(temporary.resolve("zero-noncanonical.ba2"), hex(ZERO_ENTRY_NONCANONICAL_BA2));
    Path valid = Files.createDirectory(temporary.resolve("paired-valid"));
    Files.writeString(valid.resolve("kept.txt"), "kept");
    Path pairedOut = temporary.resolve("paired-zero.bsa");
    OperationReport pairedReport =
        BethesdaArchives.standard()
            .pack(
                profiledTes3Request(
                    pairedOut,
                    List.of(
                        new PackSource.DetectedPath(zeroNoncanonical),
                        new PackSource.DetectedPath(valid)),
                    omitOptions(),
                    DiagnosticPolicy.standard(),
                    ResourceLimits.standard()),
                OperationControl.standard());
    assertEquals(1, pairedReport.archiveParts().getFirst().entryCount());
    assertEquals(
        ArchiveDisposition.TOLERATED_NONCANONICAL,
        pairedReport.assessment().orElseThrow().disposition());
    assertTrue(
        pairedReport.diagnostics().stream()
            .anyMatch(d -> d.identifier().equals("ba2.trailing-data")),
        pairedReport.diagnostics().toString());

    // Alone, the readable 0-entry archive contributes zero entries and fails with empty-entry-set.
    Path aloneOut = temporary.resolve("alone-zero.bsa");
    ArchiveException aloneFailure =
        assertThrows(
            ArchiveException.class,
            () ->
                BethesdaArchives.standard()
                    .pack(
                        profiledTes3Request(
                            aloneOut,
                            List.of(new PackSource.DetectedPath(zeroNoncanonical)),
                            omitOptions(),
                            DiagnosticPolicy.standard(),
                            ResourceLimits.standard()),
                        OperationControl.standard()));
    assertEquals(FailureKind.POLICY, aloneFailure.kind());
    assertEquals(
        Optional.of("tes3.empty-entry-set"), aloneFailure.primaryFailure().diagnosticIdentifier());
    assertFalse(Files.exists(aloneOut));
  }

  private static PackRequest profiledTes3Request(
      Path destination,
      List<PackSource> sources,
      PackOptions options,
      DiagnosticPolicy diagnosticPolicy,
      ResourceLimits resourceLimits) {
    return new PackRequest(
        destination,
        ArchiveFamily.TES3_BSA,
        ArchiveEncoding.tes3(),
        Optional.of(CompatibilityProfile.BSARCH_1_0_V1),
        sources,
        TargetPolicy.FAIL,
        diagnosticPolicy,
        resourceLimits,
        WorkerSelection.AUTOMATIC,
        options,
        Optional.empty());
  }

  private static PackOptions omitOptions() {
    return new PackOptions(
        List.of(),
        PackOptions.Compression.FAMILY_DEFAULT,
        true,
        new PackOptions.Splitting.FamilyDefault(),
        FlagSelection.AUTOMATIC,
        FlagSelection.AUTOMATIC,
        Map.of(),
        PackOptions.UnusableSources.OMIT);
  }

  private static String readEntry(OpenArchive archive, String name) throws Exception {
    for (long i = 0; i < archive.entryCount(); i++) {
      if (archive.entry(i).metadata().displayName().equalsIgnoreCase(name)) {
        try (EntryContent content = archive.entry(i).openContent()) {
          return new String(
              Channels.newInputStream(content).readAllBytes(), StandardCharsets.UTF_8);
        }
      }
    }
    throw new AssertionError("Missing entry: " + name);
  }

  private static byte[] hex(String value) {
    return HexFormat.of().parseHex(value.replace(" ", ""));
  }

  private static void createWindowsJunction(Path junction, Path target) throws Exception {
    Process process =
        new ProcessBuilder("cmd.exe", "/c", "mklink", "/J", junction.toString(), target.toString())
            .redirectErrorStream(true)
            .start();
    String output = new String(process.getInputStream().readAllBytes(), StandardCharsets.UTF_8);
    assertEquals(0, process.waitFor(), output);
  }
}

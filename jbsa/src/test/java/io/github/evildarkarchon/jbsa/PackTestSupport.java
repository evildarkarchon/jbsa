package io.github.evildarkarchon.jbsa;

import static org.junit.jupiter.api.Assertions.*;

import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;

/** Shared package-private builders and assertions for public-seam pack tests. */
final class PackTestSupport {
  private PackTestSupport() {}

  /** Sets only the metadata ceiling on the standard public resource limits. */
  static ResourceLimits metadataLimit(long metadataBytes) {
    ResourceLimits standard = ResourceLimits.standard();
    return new ResourceLimits(
        standard.maxEntries(),
        metadataBytes,
        standard.maxDecodedBytes(),
        standard.maxScratchBytes(),
        standard.maxOutputs(),
        standard.maxDiagnostics(),
        standard.maxSecondaryFailures());
  }

  /** Asserts exact maxMetadataBytes rejection and acceptance for one archive repack pair. */
  static void assertRepackMetadataLimit(PackRequest rejected, PackRequest accepted)
      throws Exception {
    ArchiveException failure =
        assertThrows(
            ArchiveException.class,
            () -> BethesdaArchives.standard().pack(rejected, OperationControl.standard()));
    assertEquals(FailureKind.POLICY, failure.kind());
    assertEquals("maxMetadataBytes", failure.diagnostics().getFirst().values().get("field"));
    assertFalse(Files.exists(rejected.destination()));
    BethesdaArchives.standard().pack(accepted, OperationControl.standard());
    assertTrue(Files.isRegularFile(accepted.destination()));
  }

  /** Replaces only the resource limits on an otherwise configured public pack request. */
  static PackRequest withLimits(PackRequest base, ResourceLimits limits) {
    return new PackRequest(
        base.destination(),
        base.family(),
        base.encoding(),
        base.compatibilityProfile(),
        base.sources(),
        base.targetPolicy(),
        base.diagnosticPolicy(),
        limits,
        base.workerSelection(),
        base.options(),
        base.ddsTarget());
  }

  /** Replaces only the pack options on an otherwise configured public pack request. */
  static PackRequest withOptions(PackRequest base, PackOptions options) {
    return new PackRequest(
        base.destination(),
        base.family(),
        base.encoding(),
        base.compatibilityProfile(),
        base.sources(),
        base.targetPolicy(),
        base.diagnosticPolicy(),
        base.resourceLimits(),
        base.workerSelection(),
        options,
        base.ddsTarget());
  }

  /** Replaces only the worker selection on an otherwise configured public pack request. */
  static PackRequest withWorkers(PackRequest base, WorkerSelection workers) {
    return new PackRequest(
        base.destination(),
        base.family(),
        base.encoding(),
        base.compatibilityProfile(),
        base.sources(),
        base.targetPolicy(),
        base.diagnosticPolicy(),
        base.resourceLimits(),
        workers,
        base.options(),
        base.ddsTarget());
  }

  /** Rewrites a pack template to repack one archive source under explicit resource limits. */
  static PackRequest repackRequest(PackRequest base, Path source, ResourceLimits limits) {
    return new PackRequest(
        base.destination(),
        base.family(),
        base.encoding(),
        base.compatibilityProfile(),
        List.of(new PackSource.DetectedPath(source)),
        base.targetPolicy(),
        base.diagnosticPolicy(),
        limits,
        base.workerSelection(),
        base.options(),
        base.ddsTarget());
  }
}

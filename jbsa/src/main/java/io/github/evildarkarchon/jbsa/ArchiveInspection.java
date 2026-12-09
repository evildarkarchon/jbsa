package io.github.evildarkarchon.jbsa;

import java.util.List;
import java.util.Objects;
import java.util.Optional;

/**
 * Immutable archive inspection that remains usable after its source archive closes. Carries the
 * resolved reconstruction {@link DdsTarget} if and only if {@code metadata} is {@link
 * ArchiveMetadata.DdsBa2}.
 *
 * @param detection detached prefix detection evidence for the archive
 * @param metadata detached family-typed wire header facts
 * @param assessment structural validation disposition and retained diagnostics
 * @param entries detached entry metadata in decoded archive order
 * @param ddsTarget resolved reconstruction DDS target, present if and only if {@code metadata} is
 *     {@link ArchiveMetadata.DdsBa2}
 */
public record ArchiveInspection(
    ArchiveDetection detection,
    ArchiveMetadata metadata,
    ArchiveAssessment assessment,
    List<EntryMetadata> entries,
    Optional<DdsTarget> ddsTarget) {
  /**
   * Preserves the 3-argument constructor for non-DDS callers constructing header-only evidence.
   *
   * @param detection detached prefix detection evidence for the archive
   * @param metadata detached family-typed wire header facts (must not be {@link
   *     ArchiveMetadata.DdsBa2})
   * @param assessment structural validation disposition and retained diagnostics
   */
  public ArchiveInspection(
      ArchiveDetection detection, ArchiveMetadata metadata, ArchiveAssessment assessment) {
    this(detection, metadata, assessment, List.of(), Optional.empty());
  }

  /**
   * Preserves the 4-argument constructor for non-DDS callers without a reconstruction target.
   *
   * @param detection detached prefix detection evidence for the archive
   * @param metadata detached family-typed wire header facts (must not be {@link
   *     ArchiveMetadata.DdsBa2})
   * @param assessment structural validation disposition and retained diagnostics
   * @param entries detached entry metadata in decoded archive order
   */
  public ArchiveInspection(
      ArchiveDetection detection,
      ArchiveMetadata metadata,
      ArchiveAssessment assessment,
      List<EntryMetadata> entries) {
    this(detection, metadata, assessment, entries, Optional.empty());
  }

  /**
   * Requires all detached evidence and enforces that a resolved reconstruction DDS target is
   * present if and only if the archive metadata is {@link ArchiveMetadata.DdsBa2}.
   */
  public ArchiveInspection {
    Objects.requireNonNull(detection, "detection");
    Objects.requireNonNull(metadata, "metadata");
    Objects.requireNonNull(assessment, "assessment");
    entries = List.copyOf(entries);
    Objects.requireNonNull(ddsTarget, "ddsTarget");
    if ((metadata instanceof ArchiveMetadata.DdsBa2) != ddsTarget.isPresent()) {
      throw new IllegalArgumentException(
          "Exactly DDS BA2 inspections require a resolved reconstruction DDS target");
    }
  }
}

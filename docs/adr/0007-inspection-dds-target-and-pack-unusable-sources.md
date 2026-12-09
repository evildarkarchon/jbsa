# Resolved DDS Target on ArchiveInspection and explicit profile-gated unusable-source omission

To keep the **BSArch-compatible CLI** a thin consumer of `BethesdaArchives.standard()` without duplicating archive rules, JBSA exposes the resolved reconstruction **DDS Target** on `ArchiveInspection` (as `Optional<DdsTarget> ddsTarget`, present if and only if the archive metadata is `ArchiveMetadata.DdsBa2`) and adds an explicit `PackOptions.UnusableSources` choice (`FAIL` or `OMIT`) gated in `PackRequest` on `CompatibilityProfile.BSARCH_1_0_V1`, moving output-overlap checks, `PathIdentity` indirection checks, and single-pass unusable-source omission into `PackSources`.

## Considered Options

- **Putting `DdsTarget` directly on `ArchiveMetadata.DdsBa2`.** Rejected because `ArchiveMetadata` represents pure wire envelope facts independent of `OpenOptions` (`JBSA-DX10-001`). `ArchiveInspection` already varies with `OpenOptions` (such as **Archive Name Encoding** and reconstructed DDS header lengths in entry metadata), so carrying `Optional<DdsTarget> ddsTarget` there with a compact-constructor invariant keeps wire facts and operation-scoped reconstruction results separated.
- **Activating unusable-source omission automatically whenever `PackRequest.compatibilityProfile()` is `BSARCH_1_0_V1`.** Rejected because `BSARCH-1.0-V1-CLI-UNUSABLE-SOURCE` is registered as a CLI **Compatibility Deviation** (`JBSA-COMPAT-005`), not an archive-library deviation (`JBSA-COMPAT-006`). Activating it automatically would silently weaken strict source admission for direct library callers who pass `BSARCH_1_0_V1` only for active ANSI names or Starfield version 3 fallback repacking, and changing the deviation's classification would alter the immutable `bsarch-1.0/v1` profile payload digest. An explicit `BSARCH_1_0_V1`-gated option on `PackOptions` mirrors `PackOptions.Splitting.LegacyPerEntry`.

## Consequences

- Existing non-DDS callers constructing `ArchiveInspection` via its 3- or 4-argument constructors and existing callers constructing `PackOptions` via its 6- or 7-argument constructors remain source-compatible and default safely (`Optional.empty()` and `UnusableSources.FAIL`).
- Under `UnusableSources.OMIT`, `PackSources` omits only unusable declared `PackSource.DetectedPath` roots (absent paths, `PathIdentity` indirections including Windows junctions, non-regular/non-directory roots, root `SOURCE` access failures, and `FORMAT` / `UNSUPPORTED` archive opens) and never swallows `POLICY` (`source.output-overlap`, **Resource Limits**, **Diagnostic Policy**, `pack.invalid-encode-name`), `CAPABILITY`, `CANCELLED`, `INTERNAL`, or mid-walk unreadable descendants inside a readable directory root.
- Readable 0-entry source archives are treated as usable empty sources (retaining their **Archive Assessment** and diagnostics, matching empty directories), and Starfield version 3 zlib-fallback source archives are admitted and repacked in a single index pass under `BSARCH_1_0_V1`.

_Decision source: [#140](https://github.com/evildarkarchon/jbsa/issues/140), from candidate 6 of the second JBSA architecture review, settled in a design grilling session._

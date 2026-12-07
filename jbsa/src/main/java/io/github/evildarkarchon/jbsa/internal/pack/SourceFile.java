package io.github.evildarkarchon.jbsa.internal.pack;

import io.github.evildarkarchon.jbsa.ArchiveException;
import io.github.evildarkarchon.jbsa.FailureKind;
import io.github.evildarkarchon.jbsa.Operation;
import io.github.evildarkarchon.jbsa.internal.io.ArchiveInput;
import io.github.evildarkarchon.jbsa.internal.io.IoContext;
import io.github.evildarkarchon.jbsa.internal.io.PathIdentity;
import java.io.IOException;
import java.nio.file.Path;
import java.util.Objects;
import java.util.Optional;

/**
 * A no-handle loose-source plan, consumed under a revalidated deny-write/delete lifetime.
 *
 * <p>Observations come from a single atomic {@link PathIdentity.Snapshot} read: native no-follow
 * identity and metadata on the qualified Windows baseline, and portable no-follow attributes plus
 * birth-time-disambiguated file keys elsewhere. Providers without stable identity fail closed;
 * timestamps never substitute for identity.
 */
final class SourceFile {
  private final Path path;
  private final PathIdentity.Snapshot snapshot;
  private final PathIdentity.Inspector inspector;

  /** Retains only detached source identity and expected metadata, never a backing handle. */
  private SourceFile(Path path, PathIdentity.Snapshot snapshot, PathIdentity.Inspector inspector) {
    this.path = path;
    this.snapshot = snapshot;
    this.inspector = inspector;
  }

  /**
   * Plans a regular loose input without following its final path component.
   *
   * @throws ArchiveException with SOURCE for invalid input or CAPABILITY for unavailable identity
   * @throws IOException only a stop signal, which the structuring entry hands back unchanged
   */
  static SourceFile plan(Path path) throws IOException {
    return plan(path, PathIdentity::inspect);
  }

  /** Supplies an internal no-follow identity provider for deterministic validation fault tests. */
  static SourceFile plan(Path path, PathIdentity.Inspector inspector) throws IOException {
    Path absolute = Objects.requireNonNull(path, "path").toAbsolutePath().normalize();
    Objects.requireNonNull(inspector, "inspector");
    IoContext context = IoContext.source(absolute, Operation.PACK);
    PathIdentity.Snapshot snapshot = PathIdentity.inspect(inspector, absolute, context);
    if (snapshot == null) {
      throw context.roleFailure("source.attributes", null);
    }
    if (snapshot.indirection() || !snapshot.regular()) {
      throw context.roleFailure("source.not-regular", null);
    }
    return new SourceFile(absolute, snapshot, inspector);
  }

  /**
   * Creates a source plan from a regular, non-indirection snapshot already observed during
   * preflight without re-inspecting the filesystem.
   *
   * @throws IllegalArgumentException if {@code snapshot} is not a regular file or is an indirection
   */
  static SourceFile fromSnapshot(Path path, PathIdentity.Snapshot snapshot) {
    Path absolute = Objects.requireNonNull(path, "path").toAbsolutePath().normalize();
    Objects.requireNonNull(snapshot, "snapshot");
    if (snapshot.indirection() || !snapshot.regular()) {
      throw new IllegalArgumentException(
          "Source snapshot must describe a regular file without indirection");
    }
    return new SourceFile(absolute, snapshot, PathIdentity::inspect);
  }

  /** Returns the normalized absolute source path recorded during planning. */
  Path path() {
    return path;
  }

  /** Returns the expected byte length recorded during planning. */
  long size() {
    return snapshot.size();
  }

  /**
   * Revalidates the plan, consumes it synchronously, and verifies consistency before closing. The
   * reader must not retain or close the borrowed input. The denial lasts through final checking.
   *
   * @param reader synchronous consumption step borrowing one source handle
   * @param context the entry's PROCESSING location, at its source (ADR-0006)
   * @throws IllegalArgumentException if {@code context} does not carry this planned source's path
   * @throws ArchiveException on changed input, source I/O, or owned-handle cleanup failure; raw
   *     consumption I/O failures remain the original cause of a structured SOURCE failure
   */
  <T> T consume(Reader<T> reader, IoContext context) throws IOException {
    Objects.requireNonNull(reader, "reader");
    Objects.requireNonNull(context, "context");
    if (!context.path().equals(Optional.of(path))) {
      throw new IllegalArgumentException("Source context path must match planned source path");
    }
    revalidate(context);
    try (ArchiveInput input = ArchiveInput.openSource(context)) {
      // Rechecking under the denial closes the metadata-check/open race without following links.
      revalidate(context);
      if (input.size() != snapshot.size()) {
        throw context.roleFailure("source.changed", null);
      }
      T result = reader.read(input);
      revalidate(context);
      return result;
    } catch (ArchiveException cause) {
      String identifier = cause.primaryFailure().diagnosticIdentifier().orElse("");
      // Shared exact I/O reports malformed archive spans as FORMAT. For a loose input, the same
      // evidence means the source failed its expected-length contract, not archive decoding.
      if (cause.kind() == FailureKind.FORMAT
          && (identifier.equals("io.invalid-span")
              || identifier.equals("io.span-overflow")
              || identifier.equals("io.unexpected-eof"))) {
        throw context.roleFailure("source.length-mismatch", cause);
      }
      throw cause;
    } catch (IOException cause) {
      // PACK owns this read, so interruption is an operational source failure, never cancellation.
      // A reader's session checkpoint stop comes back unchanged from the entry.
      throw context.structure(cause);
    }
  }

  /** Rejects vanishing, replacement, size changes, or modified content before the next phase. */
  private void revalidate(IoContext context) throws IOException {
    PathIdentity.Snapshot current = PathIdentity.inspect(inspector, path, context);
    if (current == null) {
      throw context.roleFailure("source.changed", null);
    }
    if (current.indirection() || !current.regular()) {
      throw context.roleFailure("source.not-regular", null);
    }
    if (!snapshot.equals(current)) {
      throw context.roleFailure("source.changed", null);
    }
  }

  /** A synchronous bounded consumption step borrowing one source handle. */
  @FunctionalInterface
  interface Reader<T> {
    /** Returns the consumption result without retaining the input beyond this invocation. */
    T read(ArchiveInput input) throws IOException;
  }
}

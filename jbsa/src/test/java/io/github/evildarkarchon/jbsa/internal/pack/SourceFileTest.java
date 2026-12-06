package io.github.evildarkarchon.jbsa.internal.pack;

import static org.junit.jupiter.api.Assertions.*;

import io.github.evildarkarchon.jbsa.ArchiveException;
import io.github.evildarkarchon.jbsa.Diagnostic;
import io.github.evildarkarchon.jbsa.DiagnosticLocation;
import io.github.evildarkarchon.jbsa.FailureKind;
import io.github.evildarkarchon.jbsa.Operation;
import io.github.evildarkarchon.jbsa.OperationPhase;
import io.github.evildarkarchon.jbsa.internal.io.IoContext;
import java.io.EOFException;
import java.io.IOException;
import java.nio.ByteBuffer;
import java.nio.channels.ClosedByInterruptException;
import java.nio.channels.FileChannel;
import java.nio.file.FileSystems;
import java.nio.file.Files;
import java.nio.file.LinkOption;
import java.nio.file.Path;
import java.nio.file.StandardOpenOption;
import java.nio.file.attribute.BasicFileAttributes;
import java.nio.file.attribute.FileTime;
import java.util.Map;
import java.util.Optional;
import java.util.OptionalLong;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicReference;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.condition.EnabledOnOs;
import org.junit.jupiter.api.condition.OS;
import org.junit.jupiter.api.io.TempDir;

/** Exercises the real I/O lifetime with an explicitly simulated stable-identity provider. */
final class SourceFileTest {
  @TempDir Path directory;

  /** Planning retains metadata only; consuming an unchanged file reads its expected bytes. */
  @Test
  void consumesUnchangedSourceAndReleasesItsHandle() throws Exception {
    Path source = directory.resolve("input.bin");
    Files.write(source, new byte[] {4, 5, 6});
    SourceFile planned = knownPlan(source);
    assertEquals(3, planned.size());
    byte[] actual =
        planned.consume(
            input -> {
              ByteBuffer bytes = ByteBuffer.allocate(3);
              input.readExact(0, bytes);
              return bytes.array();
            },
            processing(source, 0));
    assertArrayEquals(new byte[] {4, 5, 6}, actual);
    Files.delete(source);
    assertFalse(Files.exists(source));
  }

  /** Planning must not pin the source, and changed contents must fail before invoking a reader. */
  @Test
  void rejectsChangedSizeBeforeConsumption() throws Exception {
    Path source = directory.resolve("changed.bin");
    Files.write(source, new byte[] {1});
    SourceFile planned = knownPlan(source);
    Files.write(source, new byte[] {1, 2});
    ArchiveException failure =
        assertThrows(
            ArchiveException.class,
            () -> planned.consume(input -> fail("Must not read"), processing(source, 2)));
    assertProcessing(failure, source, 2, FailureKind.SOURCE, "source.changed");
  }

  /** A new file at the same path cannot reuse a plan even when size and timestamp match. */
  @Test
  void rejectsReplacementWithMatchingMetadata() throws Exception {
    Path source = directory.resolve("replaced.bin");
    Files.write(source, new byte[] {1});
    FileTime modified = Files.getLastModifiedTime(source);
    AtomicReference<Object> identity = new AtomicReference<>("original");
    SourceFile planned =
        SourceFile.plan(source, (path, context) -> attributes(path, identity.get()));
    Files.move(source, directory.resolve("original.bin"));
    Files.write(source, new byte[] {2});
    Files.setLastModifiedTime(source, modified);
    identity.set("replacement");
    ArchiveException failure =
        assertThrows(
            ArchiveException.class,
            () -> planned.consume(input -> fail("Must not read"), processing(source, 3)));
    assertProcessing(failure, source, 3, FailureKind.SOURCE, "source.changed");
  }

  /** A timestamp change is significant even when the source's size remains unchanged. */
  @Test
  void rejectsModifiedMetadataBeforeConsumption() throws Exception {
    Path source = directory.resolve("modified.bin");
    Files.write(source, new byte[] {1});
    SourceFile planned = knownPlan(source);
    Files.setLastModifiedTime(source, FileTime.fromMillis(1_000));
    ArchiveException failure =
        assertThrows(
            ArchiveException.class,
            () -> planned.consume(input -> fail("Must not read"), processing(source, 4)));
    assertProcessing(failure, source, 4, FailureKind.SOURCE, "source.changed");
  }

  /** The consumed handle permits compatible readers but denies writers and namespace removal. */
  @Test
  // Deny-write/delete sharing exists only on Windows.
  @EnabledOnOs(OS.WINDOWS)
  void deniesMutationThroughoutConsumptionAndClosesAfterReaderFailure() throws Exception {
    Path source = directory.resolve("held.bin");
    Files.write(source, new byte[] {1});
    SourceFile planned = knownPlan(source);
    IOException expected = new IOException("reader stopped");
    ArchiveException observed =
        assertThrows(
            ArchiveException.class,
            () ->
                planned.consume(
                    input -> {
                      try (FileChannel reader = FileChannel.open(source, StandardOpenOption.READ)) {
                        assertEquals(1, reader.size());
                      }
                      assertThrows(
                          IOException.class,
                          () -> {
                            try (FileChannel writer =
                                FileChannel.open(source, StandardOpenOption.WRITE)) {
                              fail(
                                  "Write handle must be denied, but opened with size "
                                      + writer.size());
                            }
                          });
                      assertThrows(IOException.class, () -> Files.delete(source));
                      throw expected;
                    },
                    processing(source, 5)));
    assertProcessing(observed, source, 5, FailureKind.SOURCE, "operation.source-io");
    assertSame(expected, observed.getCause());
    Files.delete(source);
    assertFalse(Files.exists(source));
  }

  /** A short loose-source stream is a source failure retaining the reader's original EOF cause. */
  @Test
  void classifiesConsumedEofAsSourceFailure() throws Exception {
    Path source = directory.resolve("consumed-eof.bin");
    Files.write(source, new byte[] {1});
    SourceFile planned = knownPlan(source);
    EOFException expected = new EOFException("provider EOF detail");
    ArchiveException failure =
        assertThrows(
            ArchiveException.class,
            () ->
                planned.consume(
                    input -> {
                      throw expected;
                    },
                    processing(source, 6)));
    assertProcessing(failure, source, 6, FailureKind.SOURCE, "operation.source-io");
    assertSame(expected, failure.getCause());
    assertFalse(failure.getMessage().contains("provider EOF detail"));
    Files.delete(source);
  }

  /**
   * Bounds checking during loose-source consumption cannot misclassify a short source as FORMAT.
   */
  @Test
  void classifiesShortExactSourceReadAsSourceFailure() throws Exception {
    Path source = directory.resolve("short-exact-read.bin");
    Files.write(source, new byte[] {1});
    SourceFile planned = knownPlan(source);
    ArchiveException failure =
        assertThrows(
            ArchiveException.class,
            () ->
                planned.consume(
                    input -> {
                      input.readExact(0, ByteBuffer.allocate(2));
                      return 1;
                    },
                    processing(source, 7)));
    assertProcessing(failure, source, 7, FailureKind.SOURCE, "source.length-mismatch");
    assertInstanceOf(ArchiveException.class, failure.getCause());
    Files.delete(source);
  }

  /** PACK interruption is a structured SOURCE outcome with the original channel exception. */
  @Test
  void classifiesInterruptedSourceReadWithoutCooperativeCancellation() throws Exception {
    Path source = directory.resolve("interrupted-source.bin");
    Files.write(source, new byte[] {1});
    SourceFile planned = knownPlan(source);
    AtomicReference<ClosedByInterruptException> original = new AtomicReference<>();
    try {
      ArchiveException failure =
          assertThrows(
              ArchiveException.class,
              () ->
                  planned.consume(
                      input -> {
                        Thread.currentThread().interrupt();
                        try {
                          input.readExact(0, ByteBuffer.allocate(1));
                          return fail("Interrupted channel read must fail");
                        } catch (ClosedByInterruptException cause) {
                          original.set(cause);
                          throw cause;
                        }
                      },
                      processing(source, 8)));
      assertProcessing(failure, source, 8, FailureKind.SOURCE, "operation.source-io");
      assertSame(original.get(), failure.getCause());
      assertTrue(Thread.currentThread().isInterrupted());
    } finally {
      // Clear this deliberate test interruption before JUnit performs unrelated resource cleanup.
      Thread.interrupted();
    }
    Files.delete(source);
  }

  /** Missing input and directory replacement are source failures, with no consumption attempted. */
  @Test
  void rejectsMissingAndNonRegularSources() throws Exception {
    Path missing = directory.resolve("missing");
    assertPreflight(
        assertThrows(ArchiveException.class, () -> SourceFile.plan(missing)),
        missing,
        FailureKind.SOURCE,
        "source.attributes");
    assertPreflight(
        assertThrows(ArchiveException.class, () -> SourceFile.plan(directory)),
        directory,
        FailureKind.SOURCE,
        "source.not-regular");
    Path source = directory.resolve("became-directory");
    Files.write(source, new byte[0]);
    SourceFile planned = knownPlan(source);
    Files.delete(source);
    Files.createDirectory(source);
    ArchiveException becameDirectory =
        assertThrows(
            ArchiveException.class,
            () -> planned.consume(input -> fail("Must not read"), processing(source, 9)));
    assertProcessing(becameDirectory, source, 9, FailureKind.SOURCE, "source.not-regular");
  }

  /** Providers without stable file identity cannot silently weaken pack-source consistency. */
  @Test
  void rejectsProviderWithoutStableIdentity() throws Exception {
    Path archive = directory.resolve("provider.zip");
    try (var filesystem = FileSystems.newFileSystem(archive, Map.of("create", "true"))) {
      Path source = filesystem.getPath("/input.bin");
      Files.write(source, new byte[] {1});
      ArchiveException failure =
          assertThrows(ArchiveException.class, () -> SourceFile.plan(source));
      assertEquals(FailureKind.CAPABILITY, failure.kind());
      assertEquals(OperationPhase.PREFLIGHT, failure.primaryFailure().phase());
      assertEquals(OptionalLong.empty(), failure.primaryFailure().ordinal());
      assertEquals(
          OptionalLong.empty(), failure.primaryFailure().location().orElseThrow().entryOrdinal());
      assertEquals(
          "source.identity-unavailable",
          failure.primaryFailure().diagnosticIdentifier().orElseThrow());
    }
  }

  /** The Windows provider's absent NIO key is supplemented by qualified native identity. */
  @Test
  // Asserts the Windows NIO provider's missing file key.
  @EnabledOnOs(OS.WINDOWS)
  void defaultWindowsProviderUsesNativeIdentity() throws Exception {
    Path source = directory.resolve("native-identity-required.bin");
    Files.write(source, new byte[] {1});
    assertNull(Files.readAttributes(source, BasicFileAttributes.class).fileKey());
    long length = SourceFile.plan(source).consume(input -> input.size(), processing(source, 0));
    assertEquals(1L, length);
  }

  /**
   * Final revalidation rejects identity changes reported after streaming and releases the handle.
   */
  @Test
  void rejectsPostConsumptionIdentityChange() throws Exception {
    Path source = directory.resolve("changed-during-consumption.bin");
    Files.write(source, new byte[] {1});
    AtomicReference<Object> identity = new AtomicReference<>("original");
    SourceFile planned =
        SourceFile.plan(source, (path, context) -> attributes(path, identity.get()));
    ArchiveException failure =
        assertThrows(
            ArchiveException.class,
            () ->
                planned.consume(
                    input -> {
                      identity.set("changed");
                      return 1;
                    },
                    processing(source, 10)));
    assertProcessing(failure, source, 10, FailureKind.SOURCE, "source.changed");
    Files.delete(source);
    assertFalse(Files.exists(source));
  }

  /** A provider that cannot perform no-follow classification must not receive a weaker retry. */
  @Test
  void rejectsUnavailableNoFollowClassification() throws Exception {
    UnsupportedOperationException cause = new UnsupportedOperationException("provider detail");
    Path target = directory.resolve("input");
    ArchiveException failure =
        assertThrows(
            ArchiveException.class,
            () ->
                SourceFile.plan(
                    target,
                    (path, context) -> {
                      throw cause;
                    }));
    assertPreflight(failure, target, FailureKind.CAPABILITY, "source.identity-unavailable");
    assertSame(cause, failure.getCause());
    assertFalse(failure.getMessage().contains("provider detail"));
  }

  /**
   * A provider-observed late indirection is rejected before the borrowed handle reaches a reader.
   */
  @Test
  void rejectsRevalidatedIndirectionBeforeConsumption() throws Exception {
    Path source = directory.resolve("became-indirection.bin");
    Files.write(source, new byte[] {1});
    AtomicReference<Boolean> indirection = new AtomicReference<>(false);
    SourceFile planned =
        SourceFile.plan(
            source,
            (path, context) ->
                new IdentifiedAttributes(
                    Files.readAttributes(
                        path, BasicFileAttributes.class, LinkOption.NOFOLLOW_LINKS),
                    "original",
                    indirection.get()));
    indirection.set(true);
    ArchiveException failure =
        assertThrows(
            ArchiveException.class,
            () ->
                planned.consume(
                    input -> fail("Must not open an indirection"), processing(source, 11)));
    assertProcessing(failure, source, 11, FailureKind.SOURCE, "source.not-regular");
  }

  /** Revalidation attribute failures report PROCESSING and the entry ordinal directly. */
  @Test
  void rejectsRevalidatedAttributeFaultAtProcessingContext() throws Exception {
    Path source = directory.resolve("attributes-fault.bin");
    Files.write(source, new byte[] {1});
    AtomicReference<Throwable> fault = new AtomicReference<>();
    SourceFile planned =
        SourceFile.plan(
            source,
            (path, context) -> {
              Throwable injected = fault.get();
              if (injected instanceof IOException io) throw io;
              if (injected instanceof RuntimeException runtime) throw runtime;
              return attributes(path, "original");
            });

    IOException ioCause = new IOException("stat failed");
    fault.set(ioCause);
    ArchiveException ioFailure =
        assertThrows(
            ArchiveException.class,
            () -> planned.consume(input -> fail("Must not read"), processing(source, 12)));
    assertProcessing(ioFailure, source, 12, FailureKind.SOURCE, "source.attributes");
    assertSame(ioCause, ioFailure.getCause());

    SecurityException securityCause = new SecurityException("denied");
    fault.set(securityCause);
    ArchiveException securityFailure =
        assertThrows(
            ArchiveException.class,
            () -> planned.consume(input -> fail("Must not read"), processing(source, 13)));
    assertProcessing(securityFailure, source, 13, FailureKind.SOURCE, "source.attributes");
    assertSame(securityCause, securityFailure.getCause());
  }

  /**
   * Revalidation unavailable-identity failures report PROCESSING and the entry ordinal directly.
   */
  @Test
  void rejectsRevalidatedUnavailableIdentityAtProcessingContext() throws Exception {
    Path source = directory.resolve("identity-lost.bin");
    Files.write(source, new byte[] {1});
    AtomicBoolean unsupported = new AtomicBoolean();
    AtomicReference<Object> identity = new AtomicReference<>("original");
    SourceFile planned =
        SourceFile.plan(
            source,
            (path, context) -> {
              if (unsupported.get()) throw new UnsupportedOperationException("no-follow lost");
              return attributes(path, identity.get());
            });

    unsupported.set(true);
    ArchiveException unsupportedFailure =
        assertThrows(
            ArchiveException.class,
            () -> planned.consume(input -> fail("Must not read"), processing(source, 14)));
    assertProcessing(
        unsupportedFailure, source, 14, FailureKind.CAPABILITY, "source.identity-unavailable");

    unsupported.set(false);
    identity.set(null);
    ArchiveException nullKeyFailure =
        assertThrows(
            ArchiveException.class,
            () -> planned.consume(input -> fail("Must not read"), processing(source, 15)));
    assertProcessing(
        nullKeyFailure, source, 15, FailureKind.CAPABILITY, "source.identity-unavailable");
  }

  /** Rejects a context whose path is absent or disagrees with the planned source path. */
  @Test
  void rejectsConsumptionContextForDifferentOrAbsentPath() throws Exception {
    Path plannedPath = directory.resolve("planned.bin");
    Path otherPath = directory.resolve("other.bin");
    Files.write(plannedPath, new byte[] {1});
    Files.write(otherPath, new byte[] {2});
    SourceFile planned = knownPlan(plannedPath);

    assertThrows(
        IllegalArgumentException.class,
        () ->
            planned.consume(input -> fail("Must not open other path"), processing(otherPath, 16)));
    IoContext generated =
        IoContext.generated("Data/generated.bin", Operation.PACK)
            .at(OperationPhase.PROCESSING, OptionalLong.of(17));
    assertThrows(
        IllegalArgumentException.class,
        () -> planned.consume(input -> fail("Must not open without path"), generated));
  }

  /** Builds a PROCESSING source context at the normalized path with an explicit entry ordinal. */
  private static IoContext processing(Path source, long ordinal) {
    return IoContext.source(source.toAbsolutePath().normalize(), Operation.PACK)
        .at(OperationPhase.PROCESSING, OptionalLong.of(ordinal));
  }

  /** Pins PROCESSING phase, entry ordinal, and source archive on both Failure and Diagnostic. */
  private static void assertProcessing(
      ArchiveException failure, Path source, long ordinal, FailureKind kind, String identifier) {
    Path normalized = source.toAbsolutePath().normalize();
    assertEquals(kind, failure.kind());
    assertEquals(Optional.of(identifier), failure.primaryFailure().diagnosticIdentifier());
    assertEquals(OperationPhase.PROCESSING, failure.primaryFailure().phase());
    assertEquals(OptionalLong.of(ordinal), failure.primaryFailure().ordinal());
    DiagnosticLocation location = failure.primaryFailure().location().orElseThrow();
    assertEquals(Optional.of(normalized), location.archive());
    assertEquals(Optional.empty(), location.artifact());
    assertEquals(OptionalLong.of(ordinal), location.entryOrdinal());
    Diagnostic diagnostic = failure.diagnostics().getFirst();
    assertEquals(OperationPhase.PROCESSING, diagnostic.phase());
    assertEquals(Optional.of(normalized), diagnostic.location().archive());
    assertEquals(Optional.empty(), diagnostic.location().artifact());
    assertEquals(OptionalLong.of(ordinal), diagnostic.location().entryOrdinal());
  }

  /** Pins PREFLIGHT planning attribution with empty ordinal on both Failure and Diagnostic. */
  private static void assertPreflight(
      ArchiveException failure, Path source, FailureKind kind, String identifier) {
    Path normalized = source.toAbsolutePath().normalize();
    assertEquals(kind, failure.kind());
    assertEquals(Optional.of(identifier), failure.primaryFailure().diagnosticIdentifier());
    assertEquals(OperationPhase.PREFLIGHT, failure.primaryFailure().phase());
    assertEquals(OptionalLong.empty(), failure.primaryFailure().ordinal());
    DiagnosticLocation location = failure.primaryFailure().location().orElseThrow();
    assertEquals(Optional.of(normalized), location.archive());
    assertEquals(Optional.empty(), location.artifact());
    assertEquals(OptionalLong.empty(), location.entryOrdinal());
    Diagnostic diagnostic = failure.diagnostics().getFirst();
    assertEquals(OperationPhase.PREFLIGHT, diagnostic.phase());
    assertEquals(OptionalLong.empty(), diagnostic.location().entryOrdinal());
  }

  /**
   * Supplies a known identity only to test internal validation, not to qualify Windows identity.
   */
  private static SourceFile knownPlan(Path source) throws IOException {
    return SourceFile.plan(source, (path, context) -> attributes(path, "known-file"));
  }

  /** Adds deterministic identity to real no-follow attributes for the fault-injection seam. */
  private static BasicFileAttributes attributes(Path path, Object identity) throws IOException {
    return new IdentifiedAttributes(
        Files.readAttributes(path, BasicFileAttributes.class, LinkOption.NOFOLLOW_LINKS),
        identity,
        false);
  }

  /** Delegates real classification and metadata while simulating a provider-supplied file key. */
  private record IdentifiedAttributes(
      BasicFileAttributes delegate, Object fileKey, boolean indirection)
      implements BasicFileAttributes {
    /** Returns the real modification timestamp. */
    @Override
    public FileTime lastModifiedTime() {
      return delegate.lastModifiedTime();
    }

    /** Returns the real access timestamp. */
    @Override
    public FileTime lastAccessTime() {
      return delegate.lastAccessTime();
    }

    /** Returns the real creation timestamp. */
    @Override
    public FileTime creationTime() {
      return delegate.creationTime();
    }

    /** Returns real regular-file classification. */
    @Override
    public boolean isRegularFile() {
      return !indirection && delegate.isRegularFile();
    }

    /** Returns real directory classification. */
    @Override
    public boolean isDirectory() {
      return delegate.isDirectory();
    }

    /** Returns real no-follow symbolic-link classification. */
    @Override
    public boolean isSymbolicLink() {
      return indirection || delegate.isSymbolicLink();
    }

    /** Returns real provider-specific file classification. */
    @Override
    public boolean isOther() {
      return delegate.isOther();
    }

    /** Returns the real file size. */
    @Override
    public long size() {
      return delegate.size();
    }
  }
}

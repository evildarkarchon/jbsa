package io.github.evildarkarchon.jbsa.internal.io;

import static org.junit.jupiter.api.Assertions.*;

import io.github.evildarkarchon.jbsa.*;
import java.nio.ByteBuffer;
import java.nio.channels.FileChannel;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardOpenOption;
import java.util.Optional;
import java.util.OptionalLong;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

/** Checks real file bounds and Windows input lifetimes below the exported archive interface. */
final class ArchiveInputTest {
  @TempDir Path directory;

  /** Sparse offsets stay long, while a read never reaches beyond its declared span. */
  @Test
  void readsAboveTwoGiBAndRejectsInvalidSpans() throws Exception {
    Path path = directory.resolve("sparse.bin");
    long offset = 3L * 1024 * 1024 * 1024;
    try (FileChannel writer =
        FileChannel.open(path, StandardOpenOption.CREATE_NEW, StandardOpenOption.WRITE)) {
      writer.write(ByteBuffer.wrap(new byte[] {41, 42}), offset);
    }
    try (ArchiveInput input = ArchiveInput.open(path, Operation.OPEN)) {
      ByteBuffer bytes = ByteBuffer.allocate(2);
      input.readExact(offset, bytes);
      assertArrayEquals(new byte[] {41, 42}, bytes.array());
      input.readExact(offset + 2, ByteBuffer.allocate(0));
      assertEquals(
          FailureKind.FORMAT,
          assertThrows(
                  ArchiveException.class, () -> input.readExact(offset + 1, ByteBuffer.allocate(2)))
              .kind());
      assertEquals(
          FailureKind.FORMAT,
          assertThrows(
                  ArchiveException.class,
                  () -> input.readExact(Long.MAX_VALUE, ByteBuffer.allocate(2)))
              .kind());
      assertEquals(
          FailureKind.FORMAT,
          assertThrows(ArchiveException.class, () -> input.readExact(-1, ByteBuffer.allocate(0)))
              .kind());
    }
  }

  /**
   * Opening a pack source reports the caller's PROCESSING phase and entry ordinal on both failure
   * and diagnostic location directly, without relying on post-hoc phase rewriting.
   */
  @Test
  void openSourceStructuresFailuresAtCallersProcessingContext() {
    Path missing = directory.resolve("missing.bin").toAbsolutePath().normalize();
    IoContext processing =
        IoContext.source(missing, Operation.PACK).at(OperationPhase.PROCESSING, OptionalLong.of(4));
    ArchiveException failure =
        assertThrows(ArchiveException.class, () -> ArchiveInput.openSource(processing));
    assertEquals(FailureKind.SOURCE, failure.kind());
    assertEquals(OperationPhase.PROCESSING, failure.primaryFailure().phase());
    assertEquals(OptionalLong.of(4), failure.primaryFailure().ordinal());
    DiagnosticLocation location = failure.primaryFailure().location().orElseThrow();
    assertEquals(Optional.of(missing), location.archive());
    assertEquals(Optional.empty(), location.artifact());
    assertEquals(OptionalLong.of(4), location.entryOrdinal());
    Diagnostic diagnostic = failure.diagnostics().getFirst();
    assertEquals(OperationPhase.PROCESSING, diagnostic.phase());
    assertEquals(OptionalLong.of(4), diagnostic.location().entryOrdinal());
  }

  /**
   * Reopening a repacked archive at a PROCESSING context reports PROCESSING and the entry ordinal
   * on both failure and diagnostic location directly.
   */
  @Test
  void archiveReadersOpenAtProcessingContextStructuresFailuresDirectly() throws Exception {
    Path unrecognized = directory.resolve("unrecognized.bin").toAbsolutePath().normalize();
    Files.write(unrecognized, new byte[] {1, 2, 3, 4});
    IoContext processing =
        IoContext.source(unrecognized, Operation.PACK)
            .at(OperationPhase.PROCESSING, OptionalLong.of(6));
    ArchiveException failure =
        assertThrows(
            ArchiveException.class,
            () ->
                ArchiveReaders.open(
                    processing, OpenOptions.standard(), DiagnosticPolicy.standard()));
    assertEquals(FailureKind.FORMAT, failure.kind());
    assertEquals(
        Optional.of("archive.unrecognized"), failure.primaryFailure().diagnosticIdentifier());
    assertEquals(OperationPhase.PROCESSING, failure.primaryFailure().phase());
    assertEquals(OptionalLong.of(6), failure.primaryFailure().ordinal());
    DiagnosticLocation location = failure.primaryFailure().location().orElseThrow();
    assertEquals(Optional.of(unrecognized), location.archive());
    assertEquals(Optional.empty(), location.artifact());
    assertEquals(OptionalLong.of(6), location.entryOrdinal());
    Diagnostic diagnostic = failure.diagnostics().getFirst();
    assertEquals(OperationPhase.PROCESSING, diagnostic.phase());
    assertEquals(OptionalLong.of(6), diagnostic.location().entryOrdinal());
  }

  /**
   * Positional reads with an explicit entry context structure faults directly at that context's
   * operation, phase, ordinal, entry name, and role slot.
   */
  @Test
  void readExactWithExplicitContextStructuresFaultsAtThatLocation() throws Exception {
    Path file = Files.write(directory.resolve("entry.bin"), new byte[] {1, 2}).toAbsolutePath();
    IoContext destination = IoContext.destination(file, Operation.PACK);
    IoContext entry =
        new IoContext(
            IoContext.Role.DESTINATION,
            Optional.of(file),
            Optional.of("Data\\Entry.bin"),
            Operation.PACK,
            OperationPhase.PROCESSING,
            OptionalLong.of(5));
    try (ArchiveInput input = ArchiveInput.open(destination)) {
      ArchiveException failure =
          assertThrows(
              ArchiveException.class, () -> input.readExact(1, ByteBuffer.allocate(4), entry));
      assertEquals(FailureKind.FORMAT, failure.kind());
      assertEquals(OperationPhase.PROCESSING, failure.primaryFailure().phase());
      assertEquals(OptionalLong.of(5), failure.primaryFailure().ordinal());
      DiagnosticLocation location = failure.primaryFailure().location().orElseThrow();
      assertEquals(Optional.empty(), location.archive());
      assertEquals(Optional.of(file), location.artifact());
      assertEquals(OptionalLong.of(5), location.entryOrdinal());
      assertEquals(Optional.of("Data\\Entry.bin"), location.entryName());
      Diagnostic diagnostic = failure.diagnostics().getFirst();
      assertEquals(Operation.PACK, diagnostic.operation());
      assertEquals(OperationPhase.PROCESSING, diagnostic.phase());
      assertEquals(location, diagnostic.location());
    }
  }
}

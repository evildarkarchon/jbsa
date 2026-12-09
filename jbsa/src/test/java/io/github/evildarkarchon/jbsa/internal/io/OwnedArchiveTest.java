package io.github.evildarkarchon.jbsa.internal.io;

import static org.junit.jupiter.api.Assertions.*;

import io.github.evildarkarchon.jbsa.*;
import io.github.evildarkarchon.jbsa.internal.codec.PayloadCodec;
import java.io.IOException;
import java.nio.ByteBuffer;
import java.nio.MappedByteBuffer;
import java.nio.channels.ClosedChannelException;
import java.nio.channels.FileChannel;
import java.nio.channels.FileLock;
import java.nio.channels.ReadableByteChannel;
import java.nio.channels.WritableByteChannel;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.HexFormat;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.OptionalLong;
import java.util.Set;
import java.util.zip.Deflater;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

/** Exercises the accepted public lifetime seam with a test-only stored-entry index. */
final class OwnedArchiveTest {
  @TempDir Path directory;

  /** Encoded metadata, name allocation and per-channel decoded limits fail at admission. */
  @Test
  void enforcesMetadataAndDecodedLimitsBeforeReading() throws Exception {
    Path path = Files.write(directory.resolve("limits.bin"), new byte[] {41, 42});
    ResourceLimits limits = new ResourceLimits(1, 1, 1, 0, 0, 2, 0);
    try (OpenArchive archive = open(path, limits, 2)) {
      ArchiveException failure =
          assertThrows(ArchiveException.class, () -> archive.entry(0).openContent());
      assertEquals(FailureKind.POLICY, failure.kind());
      assertEquals("maxDecodedBytes", failure.diagnostics().getFirst().values().get("field"));
      assertEquals(Optional.of("a"), failure.primaryFailure().location().orElseThrow().entryName());
      assertEquals(Optional.of("a"), failure.diagnostics().getFirst().location().entryName());
      assertSame(archive.inspection().assessment(), failure.assessment().orElseThrow());
    }
    ArchiveException failure =
        assertThrows(
            ArchiveException.class,
            () ->
                OwnedArchive.load(
                    path,
                    limits,
                    Operation.OPEN,
                    session -> {
                      session.readMetadata(0, 1);
                      session.readName(1, 1);
                      throw new AssertionError("Metadata limit must prevent the second read");
                    }));
    assertEquals("maxMetadataBytes", failure.diagnostics().getFirst().values().get("field"));
    assertEquals("2", failure.diagnostics().getFirst().values().get("observed"));
    Files.delete(path);
  }

  /** Empty entries are valid and zero-capacity reads do not manufacture terminal evidence. */
  @Test
  void emptyEntriesValidateOnlyAtTerminalRead() throws Exception {
    Path path = Files.write(directory.resolve("empty.bin"), new byte[0]);
    try (OpenArchive archive = open(path, new ResourceLimits(1, 0, 0, 0, 0, 1, 0), 0);
        EntryContent child = archive.entry(0).openContent()) {
      assertEquals(0, child.read(ByteBuffer.allocate(0)));
      assertTrue(child.assessment().isEmpty());
      assertEquals(-1, child.read(ByteBuffer.allocate(1)));
      assertTrue(child.assessment().isPresent());
    }
  }

  /** Caller interruption closes shared state and invalidates every sibling without cancellation. */
  @Test
  void directInterruptionInvalidatesSiblings() throws Exception {
    Path path = Files.write(directory.resolve("interrupt.bin"), new byte[] {41, 42});
    try (OpenArchive archive = open(path, ResourceLimits.standard(), 2)) {
      EntryContent first = archive.entry(0).openContent();
      EntryContent sibling = archive.entry(0).openContent();
      java.util.concurrent.atomic.AtomicReference<Throwable> observed =
          new java.util.concurrent.atomic.AtomicReference<>();
      Thread reader =
          new Thread(
              () -> {
                Thread.currentThread().interrupt();
                try {
                  first.read(ByteBuffer.allocate(1));
                } catch (Throwable failure) {
                  observed.set(failure);
                }
              });
      reader.start();
      reader.join(5000);
      assertFalse(reader.isAlive());
      assertInstanceOf(java.nio.channels.ClosedByInterruptException.class, observed.get());
      assertFalse(sibling.isOpen());
      assertThrows(ClosedChannelException.class, () -> sibling.read(ByteBuffer.allocate(1)));
    }
  }

  /**
   * Children have independent sequential positions and establish assessment only at terminal EOF.
   */
  @Test
  void ownsLazyChildrenAndKeepsDetachedEvidenceAfterClose() throws Exception {
    Path path = Files.write(directory.resolve("stored.bin"), new byte[] {41, 42});
    OpenArchive archive = open(path, ResourceLimits.standard(), 2);
    ArchiveEntry entry = archive.entry(0);
    EntryContent first = entry.openContent();
    EntryContent second = entry.openContent();
    assertTrue(first.assessment().isEmpty());
    ByteBuffer one = ByteBuffer.allocate(1);
    assertEquals(1, first.read(one));
    assertEquals(41, one.get(0));
    first.close();
    assertTrue(first.assessment().isEmpty());
    ByteBuffer both = ByteBuffer.allocate(2);
    assertEquals(2, second.read(both));
    assertArrayEquals(new byte[] {41, 42}, both.array());
    assertTrue(second.assessment().isEmpty());
    assertEquals(-1, second.read(ByteBuffer.allocate(1)));
    assertEquals(
        new ValidationExtent.Payloads(Set.of(0L)), second.assessment().orElseThrow().extent());
    ArchiveInspection detached = archive.inspection();
    archive.close();
    archive.close();
    assertFalse(second.isOpen());
    assertThrows(ClosedChannelException.class, () -> second.read(ByteBuffer.allocate(1)));
    assertThrows(ClosedChannelException.class, entry::openContent);
    assertEquals(2, entry.metadata().decodedSize());
    assertSame(detached, archive.inspection());
    assertTrue(second.assessment().isPresent());
    Files.delete(path);
  }

  /**
   * A reader admits each Payload Codec once across index loading and content reads, when it first
   * needs it (#92, user story 9; #136): {@link OwnedArchive} inherits {@link IndexSession}'s
   * admitted codecs on load completion, so subsequent raw chunks and cursors never re-admit a codec
   * a payload prefix already admitted.
   */
  @Test
  void admitsEachCodecOncePerSessionAndArchive() throws Exception {
    // One literal-only raw LZ4 block that decodes to "hello"; every chunk points at it.
    byte[] block = HexFormat.of().parseHex("5068656c6c6f");
    Path path = Files.write(directory.resolve("raw.bin"), block);
    byte[] header = {68, 68, 83, 32};
    int chunkCount = 8;
    List<EntryMetadata.DdsChunk> chunks =
        java.util.Collections.nCopies(chunkCount, new EntryMetadata.DdsChunk(0, 6, 5, 0, 0, 0));
    long decoded = header.length + 5L * chunkCount;
    var detection =
        BethesdaArchives.standard()
            .detect(Files.write(directory.resolve("selector"), new byte[] {0, 1, 0, 0}));
    var inspection =
        new ArchiveInspection(
            detection,
            new ArchiveMetadata.Tes3(1, 0, 0),
            new ArchiveAssessment(
                ArchiveDisposition.CONFORMING, new ValidationExtent.Structure(), List.of()));
    int[] sessionAdmissions = {-1};
    try (OpenArchive archive =
        OwnedArchive.load(
            path,
            ResourceLimits.standard(),
            Operation.OPEN,
            session -> {
              for (int call = 0; call < 3; call++)
                assertEquals(
                    ByteBuffer.wrap("hello".getBytes(StandardCharsets.US_ASCII)),
                    session.readPayloadPrefix(0, 6, 5, PayloadCodec.LZ4_RAW, 5));
              sessionAdmissions[0] = session.codecAdmissions();
              session.declareEntries(1);
              session.addDds(
                  syntheticMeta(0, "a", decoded, 6), header, chunks, PayloadCodec.LZ4_RAW);
              return inspection;
            })) {
      assertEquals(1, sessionAdmissions[0]);
      assertEquals(1, ((OwnedArchive) archive).codecAdmissions());
      byte[] expected = ("DDS " + "hello".repeat(chunkCount)).getBytes(StandardCharsets.US_ASCII);
      for (int cursor = 0; cursor < 2; cursor++)
        try (EntryContent content = archive.entry(0).openContent()) {
          assertArrayEquals(expected, readAll(content, (int) decoded));
        }
      assertEquals(1, ((OwnedArchive) archive).codecAdmissions());
    }
    Files.delete(path);
  }

  /**
   * Both {@code openContent()} and {@code read()} failures on single-span and DDS entries carry the
   * entry's display name, ordinal, operation, phase, role slot, and appropriate {@link
   * ArchiveAssessment}, including {@link ArchiveInput#readExact} faults and {@link ResourceBudget}
   * capacity exhaustion during both open and raw-LZ4 decoding.
   */
  @Test
  void openAndReadFailuresCarryEntryNameAndAssessmentForSingleSpanAndDds() throws Exception {
    byte[] rawHello = HexFormat.of().parseHex("5068656c6c6f");
    byte[] ddsHeader = {68, 68, 83, 32};
    Path sourcePath = directory.resolve("failures.bin").toAbsolutePath();
    Files.write(sourcePath, rawHello);

    // 1. openContent() maxDecodedBytes on both single-span and DDS entries.
    ResourceLimits smallDecoded = new ResourceLimits(4, 1024, 4, 0, 0, 4, 0);
    try (OpenArchive archive = openSpanAndDds(sourcePath, smallDecoded, rawHello, ddsHeader)) {
      ArchiveAssessment structure = archive.inspection().assessment();
      ArchiveException spanLimit =
          assertThrows(ArchiveException.class, () -> archive.entry(0).openContent());
      assertEntryFailure(
          spanLimit,
          FailureKind.POLICY,
          "operation.resource-limit",
          Operation.READ_CONTENT,
          0,
          "Data\\Span.bin",
          sourcePath,
          true);
      assertSame(structure, spanLimit.assessment().orElseThrow());

      ArchiveException ddsLimit =
          assertThrows(ArchiveException.class, () -> archive.entry(1).openContent());
      assertEntryFailure(
          ddsLimit,
          FailureKind.POLICY,
          "operation.resource-limit",
          Operation.READ_CONTENT,
          1,
          "Textures\\Example.dds",
          sourcePath,
          true);
      assertSame(structure, ddsLimit.assessment().orElseThrow());
    }

    // 2. read() ArchiveInput.readExact faults: FORMAT io.unexpected-eof -> REJECTED Payloads;
    //    IOException -> SOURCE (and DESTINATION on PACK readback) keeping structural assessment.
    Path stagedPart = directory.resolve("staged.ba2").toAbsolutePath();
    var shortEofChannel = new FaultingChannel(rawHello, true);
    try (OpenArchive archive =
        openWithChannel(
            shortEofChannel, IoContext.source(sourcePath, Operation.OPEN), rawHello, ddsHeader)) {
      try (EntryContent span = archive.entry(0).openContent()) {
        ArchiveException failure =
            assertThrows(ArchiveException.class, () -> span.read(ByteBuffer.allocate(8)));
        assertEntryFailure(
            failure,
            FailureKind.FORMAT,
            "io.unexpected-eof",
            Operation.READ_CONTENT,
            0,
            "Data\\Span.bin",
            sourcePath,
            true);
        ArchiveAssessment rejected = failure.assessment().orElseThrow();
        assertEquals(ArchiveDisposition.REJECTED, rejected.disposition());
        assertEquals(new ValidationExtent.Payloads(Set.of(0L)), rejected.extent());
      }
      try (EntryContent dds = archive.entry(1).openContent()) {
        // Drain the 4-byte generated DDS header first so the next read hits the chunk channel read.
        assertEquals(4, dds.read(ByteBuffer.allocate(4)));
        ArchiveException failure =
            assertThrows(ArchiveException.class, () -> dds.read(ByteBuffer.allocate(8)));
        assertEntryFailure(
            failure,
            FailureKind.FORMAT,
            "io.unexpected-eof",
            Operation.READ_CONTENT,
            1,
            "Textures\\Example.dds",
            sourcePath,
            true);
        ArchiveAssessment rejected = failure.assessment().orElseThrow();
        assertEquals(ArchiveDisposition.REJECTED, rejected.disposition());
        assertEquals(new ValidationExtent.Payloads(Set.of(1L)), rejected.extent());
      }
      try (EntryContent zlibSpan = archive.entry(2).openContent()) {
        ArchiveException failure =
            assertThrows(ArchiveException.class, () -> zlibSpan.read(ByteBuffer.allocate(8)));
        assertEntryFailure(
            failure,
            FailureKind.FORMAT,
            "io.unexpected-eof",
            Operation.READ_CONTENT,
            2,
            "Data\\ZlibSpan.bin",
            sourcePath,
            true);
        ArchiveAssessment rejected = failure.assessment().orElseThrow();
        assertEquals(ArchiveDisposition.REJECTED, rejected.disposition());
        assertEquals(new ValidationExtent.Payloads(Set.of(2L)), rejected.extent());
      }
      try (EntryContent storedDds = archive.entry(3).openContent()) {
        assertEquals(4, storedDds.read(ByteBuffer.allocate(4)));
        ArchiveException failure =
            assertThrows(ArchiveException.class, () -> storedDds.read(ByteBuffer.allocate(8)));
        assertEntryFailure(
            failure,
            FailureKind.FORMAT,
            "io.unexpected-eof",
            Operation.READ_CONTENT,
            3,
            "Textures\\Stored.dds",
            sourcePath,
            true);
        ArchiveAssessment rejected = failure.assessment().orElseThrow();
        assertEquals(ArchiveDisposition.REJECTED, rejected.disposition());
        assertEquals(new ValidationExtent.Payloads(Set.of(3L)), rejected.extent());
      }
    }

    var ioFaultChannel = new FaultingChannel(rawHello, false);
    try (OpenArchive archive =
        openWithChannel(
            ioFaultChannel,
            IoContext.destination(stagedPart, Operation.PACK),
            rawHello,
            ddsHeader)) {
      ArchiveAssessment structure = archive.inspection().assessment();
      try (EntryContent span = archive.entry(0).openContent()) {
        ArchiveException failure =
            assertThrows(ArchiveException.class, () -> span.read(ByteBuffer.allocate(8)));
        assertEntryFailure(
            failure,
            FailureKind.DESTINATION,
            "operation.destination-io",
            Operation.PACK,
            0,
            "Data\\Span.bin",
            stagedPart,
            false);
        assertSame(structure, failure.assessment().orElseThrow());
      }
      try (EntryContent dds = archive.entry(1).openContent()) {
        assertEquals(4, dds.read(ByteBuffer.allocate(4)));
        ArchiveException failure =
            assertThrows(ArchiveException.class, () -> dds.read(ByteBuffer.allocate(8)));
        assertEntryFailure(
            failure,
            FailureKind.DESTINATION,
            "operation.destination-io",
            Operation.PACK,
            1,
            "Textures\\Example.dds",
            stagedPart,
            false);
        assertSame(structure, failure.assessment().orElseThrow());
      }
    }

    // 3. ResourceBudget capacity exhaustion during openContent() and during decodeRawLz4 in read().
    byte[] scratchData = new byte[65536];
    System.arraycopy(rawHello, 0, scratchData, 0, rawHello.length);
    Path tightPath = Files.write(directory.resolve("tight.bin"), scratchData).toAbsolutePath();
    try (OpenArchive archive = openTightRawLz4Archive(tightPath, ddsHeader)) {
      ArchiveAssessment structure = archive.inspection().assessment();
      // Fill remaining heap with 512-byte stored cursors until openContent() itself exhausts.
      List<EntryContent> held = new ArrayList<>();
      ArchiveException openExhausted = null;
      while (true) {
        try {
          held.add(archive.entry(0).openContent());
        } catch (ArchiveException full) {
          openExhausted = full;
          break;
        }
      }
      assertEntryFailure(
          openExhausted,
          FailureKind.POLICY,
          "io.resource-capacity",
          Operation.READ_CONTENT,
          0,
          "Data\\Stored.bin",
          tightPath,
          true);
      assertSame(structure, openExhausted.assessment().orElseThrow());

      // Release 2 stored cursors (1024 bytes): enough for openContent() (517 bytes), too little
      // for decodeRawLz4 (>= 4096 bytes) on both the single-span and DDS raw-LZ4 entries.
      held.removeLast().close();
      held.removeLast().close();

      try (EntryContent rawSpan = archive.entry(1).openContent()) {
        ArchiveException readExhausted =
            assertThrows(ArchiveException.class, () -> rawSpan.read(ByteBuffer.allocate(8)));
        assertEntryFailure(
            readExhausted,
            FailureKind.POLICY,
            "io.resource-capacity",
            Operation.READ_CONTENT,
            1,
            "Data\\RawSpan.bin",
            tightPath,
            true);
        assertSame(structure, readExhausted.assessment().orElseThrow());
      }

      try (EntryContent rawDds = archive.entry(2).openContent()) {
        assertEquals(4, rawDds.read(ByteBuffer.allocate(4)));
        ArchiveException readExhausted =
            assertThrows(ArchiveException.class, () -> rawDds.read(ByteBuffer.allocate(8)));
        assertEntryFailure(
            readExhausted,
            FailureKind.POLICY,
            "io.resource-capacity",
            Operation.READ_CONTENT,
            2,
            "Textures\\RawDds.dds",
            tightPath,
            true);
        assertSame(structure, readExhausted.assessment().orElseThrow());
      }
    }
  }

  /**
   * Snapshots the exact wire metadata bytes billed by {@link IndexSession} across every archive
   * family lineage and retains that count after {@link OwnedArchive#close()} zeroes the budget.
   */
  @Test
  void snapshotsExactMetadataBytesAcrossAllFamiliesAndAfterClose() throws Exception {
    byte[] payload = "metadata-check".getBytes(StandardCharsets.US_ASCII);
    byte[] dds = bc1(4, 4, 1, 8);
    record Fixture(Path path, PackRequest request, long expectedMetadataBytes) {}
    List<Fixture> fixtures =
        List.of(
            // TES3: 12 header + 8 size/offset + 4 name-offset + 13 ("meshes\a.nif\0") + 8 hash.
            new Fixture(
                directory.resolve("tes3.bsa"),
                PackRequest.standard(
                    directory.resolve("tes3.bsa"),
                    ArchiveFamily.TES3_BSA,
                    ArchiveEncoding.tes3(),
                    List.of(generated("meshes/a.nif", payload)),
                    Optional.empty()),
                45L),
            // BSA 0x67: 36 header + 16 folder + (1+7) folder name + 16 file + 6 basename.
            new Fixture(
                directory.resolve("bsa-67.bsa"),
                PackRequest.standard(
                    directory.resolve("bsa-67.bsa"),
                    ArchiveFamily.TES4_BSA,
                    new ArchiveEncoding(
                        Optional.of(new WireVersion(0x67)), Optional.empty(), OptionalLong.empty()),
                    List.of(generated("meshes/a.nif", payload)),
                    Optional.empty()),
                82L),
            // BSA 0x68 embedded + compressed: 82 base + (1+12) embedded name + 4 decoded size.
            new Fixture(
                directory.resolve("bsa-68.bsa"),
                bsa68EmbeddedCompressedRequest(
                    directory.resolve("bsa-68.bsa"), generated("meshes/a.nif", payload)),
                99L),
            // BSA 0x69: 36 header + 24 folder + (1+7) folder name + 16 file + 6 basename.
            new Fixture(
                directory.resolve("bsa-69.bsa"),
                PackRequest.standard(
                    directory.resolve("bsa-69.bsa"),
                    ArchiveFamily.SSE_BSA,
                    new ArchiveEncoding(
                        Optional.of(new WireVersion(0x69)), Optional.empty(), OptionalLong.empty()),
                    List.of(generated("meshes/a.nif", payload)),
                    Optional.empty()),
                90L),
            // FO4 General BA2 v1: 24 header + 36 record + (2+10) filename ("data\a.bin").
            new Fixture(
                directory.resolve("gnrl-v1.ba2"),
                PackRequest.standard(
                    directory.resolve("gnrl-v1.ba2"),
                    ArchiveFamily.FO4_GENERAL_BA2,
                    new ArchiveEncoding(
                        Optional.of(new WireVersion(1)),
                        Optional.of(Ba2Subtype.GNRL),
                        OptionalLong.empty()),
                    List.of(generated("data/a.bin", payload)),
                    Optional.empty()),
                72L),
            // Starfield General BA2 v3: 36 header + 36 record + (2+10) filename ("data\a.bin").
            new Fixture(
                directory.resolve("gnrl-v3.ba2"),
                starfieldGeneralV3Request(
                    directory.resolve("gnrl-v3.ba2"), generated("data/a.bin", payload)),
                84L),
            // FO4 DX10 BA2 v1: 24 header + 24 texture + 24 chunk + (2+14) filename.
            new Fixture(
                directory.resolve("dx10-v1.ba2"),
                PackRequest.standard(
                    directory.resolve("dx10-v1.ba2"),
                    ArchiveFamily.FO4_DDS_BA2,
                    new ArchiveEncoding(
                        Optional.of(new WireVersion(1)),
                        Optional.of(Ba2Subtype.DX10),
                        OptionalLong.empty()),
                    List.of(generated("textures/a.dds", dds)),
                    Optional.of(DdsTarget.PC)),
                88L),
            // Starfield DX10 BA2 v3: 36 header + 24 texture + 24 chunk + (2+14) filename.
            new Fixture(
                directory.resolve("dx10-v3.ba2"),
                PackRequest.standard(
                    directory.resolve("dx10-v3.ba2"),
                    ArchiveFamily.STARFIELD_DDS_BA2,
                    new ArchiveEncoding(
                        Optional.of(new WireVersion(3)),
                        Optional.of(Ba2Subtype.DX10),
                        OptionalLong.of(3)),
                    List.of(generated("textures/a.dds", dds)),
                    Optional.of(DdsTarget.PC)),
                100L));

    for (Fixture fixture : fixtures) {
      BethesdaArchives.standard().pack(fixture.request(), OperationControl.standard());
      OwnedArchive archive =
          ArchiveReaders.open(
              fixture.path(), OpenOptions.standard(), Operation.OPEN, DiagnosticPolicy.standard());
      try {
        assertEquals(
            fixture.expectedMetadataBytes(),
            archive.metadataBytes(),
            () -> "live metadataBytes for " + fixture.path().getFileName());
      } finally {
        archive.close();
      }
      assertEquals(
          fixture.expectedMetadataBytes(),
          archive.metadataBytes(),
          () -> "retained metadataBytes after close for " + fixture.path().getFileName());
    }
  }

  /**
   * Every cursor mode (stored span, streaming zlib and BSA LZ4 frame spans, raw-LZ4 span, and
   * mixed-chunk DDS with zlib+stored and raw-LZ4+stored chunks) honors zero-capacity reads, streams
   * exact bytes through small windows, establishes terminal EOF assessment only at -1, and releases
   * budget leases cleanly on {@link EntryContent#close()} without leaking credits.
   */
  @Test
  void everyCursorModeStreamsCleanlyAndReleasesBudgetOnClose() throws Exception {
    byte[] storedPayload = "stored!".getBytes(StandardCharsets.US_ASCII);
    byte[] zlibPlain = "zlib-payload".getBytes(StandardCharsets.US_ASCII);
    byte[] zlibPacked = deflate(zlibPlain);
    byte[] rawPacked = HexFormat.of().parseHex("5068656c6c6f"); // "hello"
    byte[] rawPlain = "hello".getBytes(StandardCharsets.US_ASCII);
    byte[] ddsHeader = {68, 68, 83, 32};

    // Concatenate the spans into one backing file so each entry has distinct nonzero offsets.
    int storedOffset = 0;
    int zlibOffset = storedPayload.length;
    int rawOffset = zlibOffset + zlibPacked.length;
    byte[] backing = new byte[Math.max(65536, rawOffset + rawPacked.length)];
    System.arraycopy(storedPayload, 0, backing, storedOffset, storedPayload.length);
    System.arraycopy(zlibPacked, 0, backing, zlibOffset, zlibPacked.length);
    System.arraycopy(rawPacked, 0, backing, rawOffset, rawPacked.length);
    Path synthetic = Files.write(directory.resolve("modes.bin"), backing);

    var detection =
        BethesdaArchives.standard()
            .detect(Files.write(directory.resolve("selector"), new byte[] {0, 1, 0, 0}));
    byte[][] expectedByOrdinal = {
      storedPayload,
      zlibPlain,
      rawPlain,
      concat(ddsHeader, zlibPlain, storedPayload),
      concat(ddsHeader, rawPlain, storedPayload),
      concat(ddsHeader, storedPayload)
    };

    OpenArchive archive =
        OwnedArchive.load(
            synthetic,
            ResourceLimits.standard(),
            Operation.OPEN,
            session -> {
              session.declareEntries(6);
              session.add(
                  syntheticMeta(0, "stored.bin", storedPayload.length, storedPayload.length),
                  storedOffset,
                  storedPayload.length,
                  PayloadCodec.STORED);
              session.add(
                  syntheticMeta(1, "zlib.bin", zlibPlain.length, zlibPacked.length),
                  zlibOffset,
                  zlibPacked.length,
                  PayloadCodec.ZLIB);
              session.add(
                  syntheticMeta(2, "raw.bin", rawPlain.length, rawPacked.length),
                  rawOffset,
                  rawPacked.length,
                  PayloadCodec.LZ4_RAW);
              session.addDds(
                  syntheticMeta(
                      3,
                      "mixed-zlib.dds",
                      ddsHeader.length + zlibPlain.length + storedPayload.length,
                      zlibPacked.length + storedPayload.length),
                  ddsHeader,
                  List.of(
                      new EntryMetadata.DdsChunk(
                          zlibOffset, zlibPacked.length, zlibPlain.length, 0, 0, 0),
                      new EntryMetadata.DdsChunk(storedOffset, 0, storedPayload.length, 1, 1, 0)),
                  PayloadCodec.ZLIB);
              session.addDds(
                  syntheticMeta(
                      4,
                      "mixed-raw.dds",
                      ddsHeader.length + rawPlain.length + storedPayload.length,
                      rawPacked.length + storedPayload.length),
                  ddsHeader,
                  List.of(
                      new EntryMetadata.DdsChunk(
                          rawOffset, rawPacked.length, rawPlain.length, 0, 0, 0),
                      new EntryMetadata.DdsChunk(storedOffset, 0, storedPayload.length, 1, 1, 0)),
                  PayloadCodec.LZ4_RAW);
              session.addDds(
                  syntheticMeta(
                      5,
                      "stored-only.dds",
                      ddsHeader.length + storedPayload.length,
                      storedPayload.length),
                  ddsHeader,
                  List.of(
                      new EntryMetadata.DdsChunk(storedOffset, 0, storedPayload.length, 0, 0, 0)),
                  PayloadCodec.ZLIB);
              return new ArchiveInspection(
                  detection,
                  new ArchiveMetadata.Tes3(6, 0, 0),
                  new ArchiveAssessment(
                      ArchiveDisposition.CONFORMING, new ValidationExtent.Structure(), List.of()));
            });
    List<EntryContent> ballast = new ArrayList<>();
    try {
      for (int ordinal = 0; ordinal < expectedByOrdinal.length; ordinal++) {
        try (EntryContent content = archive.entry(ordinal).openContent()) {
          assertEquals(0, content.read(ByteBuffer.allocate(0)));
          assertTrue(content.assessment().isEmpty());
          assertArrayEquals(
              expectedByOrdinal[ordinal], readAll(content, expectedByOrdinal[ordinal].length));
          assertEquals(
              new ValidationExtent.Payloads(Set.of((long) ordinal)),
              content.assessment().orElseThrow().extent());
        }
      }
      // Repeatedly open, partially read, and abandon every mode under an almost-full budget
      // (only enough room for ~2 zlib cursors at a time) to prove Content.close() releases leases.
      while (true) {
        try {
          ballast.add(archive.entry(1).openContent());
        } catch (ArchiveException full) {
          assertEquals(
              "io.resource-capacity", full.primaryFailure().diagnosticIdentifier().orElseThrow());
          break;
        }
      }
      // Release 2 zlib cursors (~133 KiB heap / 128 KiB native) — enough for 1 cursor at a time,
      // never enough for 24 leaked ones.
      ballast.removeLast().close();
      ballast.removeLast().close();
      for (int round = 0; round < 4; round++) {
        for (int ordinal = 0; ordinal < expectedByOrdinal.length; ordinal++) {
          try (EntryContent content = archive.entry(ordinal).openContent()) {
            assertTrue(content.read(ByteBuffer.allocate(5)) > 0);
            assertTrue(content.assessment().isEmpty());
          }
        }
      }
    } finally {
      archive.close();
    }
    // Parent close must invalidate every remaining ballast cursor cleanly.
    for (EntryContent held : ballast) {
      assertFalse(held.isOpen());
      assertThrows(ClosedChannelException.class, () -> held.read(ByteBuffer.allocate(1)));
    }

    // Also verify StreamingSpan for BSA 0x69 LZ4 frame: zero-capacity read, exact decode, and
    // clean native/heap lease release across repeated open/close cycles (exceeding 3x native cap).
    Path ssePath = directory.resolve("sse-lz4.bsa");
    byte[] ssePayload =
        "bsa-lz4-frame-streaming-check-".repeat(64).getBytes(StandardCharsets.US_ASCII);
    var sseStandard =
        PackRequest.standard(
            ssePath,
            ArchiveFamily.SSE_BSA,
            new ArchiveEncoding(
                Optional.of(new WireVersion(0x69)), Optional.empty(), OptionalLong.empty()),
            List.of(generated("meshes/frame.bin", ssePayload)),
            Optional.empty());
    BethesdaArchives.standard()
        .pack(
            new PackRequest(
                sseStandard.destination(),
                sseStandard.family(),
                sseStandard.encoding(),
                sseStandard.compatibilityProfile(),
                sseStandard.sources(),
                sseStandard.targetPolicy(),
                sseStandard.diagnosticPolicy(),
                sseStandard.resourceLimits(),
                sseStandard.workerSelection(),
                new PackOptions(
                    List.of(),
                    PackOptions.Compression.LZ4_FRAME,
                    false,
                    new PackOptions.Splitting.UpToBytes(0),
                    FlagSelection.AUTOMATIC,
                    FlagSelection.AUTOMATIC),
                sseStandard.ddsTarget()),
            OperationControl.standard());
    try (OpenArchive sse = BethesdaArchives.standard().open(ssePath, OpenOptions.standard())) {
      // 6 sequential open/partial-read/close cycles exceed the ~3-frame native ceiling if leaked.
      for (int cycle = 0; cycle < 6; cycle++) {
        try (EntryContent content = sse.entry(0).openContent()) {
          assertEquals(0, content.read(ByteBuffer.allocate(0)));
          assertTrue(content.assessment().isEmpty());
          if (cycle == 5) {
            assertArrayEquals(ssePayload, readAll(content, ssePayload.length));
            assertEquals(
                new ValidationExtent.Payloads(Set.of(0L)),
                content.assessment().orElseThrow().extent());
          } else {
            assertTrue(content.read(ByteBuffer.allocate(16)) > 0);
          }
        }
      }
    }
  }

  /**
   * Waitable {@link OwnedArchive#openContent(long,
   * io.github.evildarkarchon.jbsa.internal.codec.Checkpoint)} fails immediately with {@code POLICY
   * io.resource-capacity} when no active child holds releasable credits, rolls back any partial
   * single-phase raw-LZ4 cursor reservation without leaking, enforces bounds/limits/closed state,
   * and leaves public {@link ArchiveEntry#openContent()} lazy and non-blocking.
   */
  @Test
  void waitableOpenFailsImmediatelyWhenNoChildHoldsReleasableCredits() throws Exception {
    byte[] rawHello = HexFormat.of().parseHex("5068656c6c6f");
    byte[] ddsHeader = {68, 68, 83, 32};
    Path path = Files.write(directory.resolve("impossible-fit.bin"), rawHello).toAbsolutePath();
    IoContext context = IoContext.source(path, Operation.OPEN);
    // 4 entries take 4 * 512 = 2048 index heap. Leaving 664 heap bytes admits one 517-byte lazy
    // raw-LZ4 cursor lease, but never admits a zlib decoder (~66 KiB) or raw-LZ4 decode lease
    // (>= 4096 heap bytes).
    ResourceLimits limits = new ResourceLimits(4, 1024, 20L * 1024 * 1024, 0, 0, 16, 0);
    ResourceBudget tightBudget = new ResourceBudget(limits, context, 2712, 100, 1);
    var detection =
        BethesdaArchives.standard()
            .detect(Files.write(directory.resolve("selector-waitable"), new byte[] {0, 1, 0, 0}));

    OwnedArchive archive =
        OwnedArchive.load(
            ArchiveInput.open(context),
            limits,
            context,
            tightBudget,
            session -> {
              session.declareEntries(4);
              session.add(
                  syntheticMeta(0, "Data\\Zlib.bin", 5, rawHello.length),
                  0,
                  rawHello.length,
                  PayloadCodec.ZLIB);
              session.add(
                  syntheticMeta(1, "Data\\RawSpan.bin", 5, rawHello.length),
                  0,
                  rawHello.length,
                  PayloadCodec.LZ4_RAW);
              session.addDds(
                  syntheticMeta(2, "Textures\\RawDds.dds", ddsHeader.length + 5L, rawHello.length),
                  ddsHeader,
                  List.of(new EntryMetadata.DdsChunk(0, rawHello.length, 5, 0, 0, 0)),
                  PayloadCodec.LZ4_RAW);
              session.add(
                  syntheticMeta(3, "Data\\OversizeRaw.bin", 17L * 1024 * 1024, rawHello.length),
                  0,
                  rawHello.length,
                  PayloadCodec.LZ4_RAW);
              return new ArchiveInspection(
                  detection,
                  new ArchiveMetadata.Tes3(4, 0, 0),
                  new ArchiveAssessment(
                      ArchiveDisposition.CONFORMING, new ValidationExtent.Structure(), List.of()));
            });
    try {
      ArchiveAssessment structure = archive.inspection().assessment();
      assertThrows(IndexOutOfBoundsException.class, () -> archive.openContent(-1, () -> {}));
      assertThrows(IndexOutOfBoundsException.class, () -> archive.openContent(4, () -> {}));

      // Streaming entry that exceeds budget fails immediately when no sibling cursor is open.
      int[] checks = {0};
      ArchiveException zlibFailure =
          assertThrows(ArchiveException.class, () -> archive.openContent(0, () -> checks[0]++));
      assertEquals(1, checks[0], "impossible-fit must fail on the first attempt without waiting");
      assertEntryFailure(
          zlibFailure,
          FailureKind.POLICY,
          "io.resource-capacity",
          Operation.READ_CONTENT,
          0,
          "Data\\Zlib.bin",
          path,
          true);
      assertSame(structure, zlibFailure.assessment().orElseThrow());

      // Single-phase raw-LZ4 Span and Dds reserve cursor + decode leases atomically; failing the
      // decode lease rolls back the cursor lease and fails immediately with children.isEmpty().
      checks[0] = 0;
      ArchiveException rawSpanFailure =
          assertThrows(ArchiveException.class, () -> archive.openContent(1, () -> checks[0]++));
      assertEquals(1, checks[0]);
      assertEntryFailure(
          rawSpanFailure,
          FailureKind.POLICY,
          "io.resource-capacity",
          Operation.READ_CONTENT,
          1,
          "Data\\RawSpan.bin",
          path,
          true);
      assertSame(structure, rawSpanFailure.assessment().orElseThrow());

      checks[0] = 0;
      ArchiveException rawDdsFailure =
          assertThrows(ArchiveException.class, () -> archive.openContent(2, () -> checks[0]++));
      assertEquals(1, checks[0]);
      assertEntryFailure(
          rawDdsFailure,
          FailureKind.POLICY,
          "io.resource-capacity",
          Operation.READ_CONTENT,
          2,
          "Textures\\RawDds.dds",
          path,
          true);
      assertSame(structure, rawDdsFailure.assessment().orElseThrow());

      // Oversized raw-LZ4 span reports codec.dispatch-limit before reserving capacity.
      ArchiveException dispatchLimit =
          assertThrows(ArchiveException.class, () -> archive.openContent(3, () -> {}));
      assertEntryFailure(
          dispatchLimit,
          FailureKind.POLICY,
          "codec.dispatch-limit",
          Operation.READ_CONTENT,
          3,
          "Data\\OversizeRaw.bin",
          path,
          true);
      assertSame(structure, dispatchLimit.assessment().orElseThrow());

      // Public ArchiveEntry.openContent() remains lazy for LZ4_RAW and succeeds because the
      // waitable failures above released their partial cursor leases without leaking.
      try (EntryContent lazy = archive.entry(1).openContent()) {
        assertTrue(lazy.isOpen());
      }
    } finally {
      archive.close();
    }
    assertThrows(ClosedChannelException.class, () -> archive.openContent(0, () -> {}));
  }

  /**
   * Public {@link ArchiveEntry#openContent()} checks cursor heap summation against signed {@code
   * long} overflow and reports {@code POLICY io.resource-capacity} at the entry's location instead
   * of throwing {@link IllegalArgumentException} (JBSA-IO-005 / JBSA-LIB-009).
   */
  @Test
  void publicOpenContentHeapOverflowReportsResourceCapacity() throws Exception {
    byte[] rawHello = HexFormat.of().parseHex("5068656c6c6f");
    byte[] ddsHeader = {68, 68, 83, 32};
    Path path = Files.write(directory.resolve("overflow.bin"), rawHello).toAbsolutePath();
    ResourceLimits hugeDecoded = new ResourceLimits(2, 1024, Long.MAX_VALUE, 0, 0, 16, 0);
    var detection =
        BethesdaArchives.standard()
            .detect(Files.write(directory.resolve("selector-overflow"), new byte[] {0, 1, 0, 0}));

    try (OpenArchive archive =
        OwnedArchive.load(
            path,
            hugeDecoded,
            Operation.OPEN,
            session -> {
              session.declareEntries(2);
              session.add(
                  syntheticMeta(0, "Data\\OverflowSpan.bin", Long.MAX_VALUE, rawHello.length),
                  0,
                  rawHello.length,
                  PayloadCodec.LZ4_RAW);
              session.addDds(
                  syntheticMeta(1, "Textures\\Overflow.dds", Long.MAX_VALUE, rawHello.length),
                  ddsHeader,
                  List.of(
                      new EntryMetadata.DdsChunk(
                          0, rawHello.length, Long.MAX_VALUE - ddsHeader.length, 0, 0, 0)),
                  PayloadCodec.LZ4_RAW);
              return new ArchiveInspection(
                  detection,
                  new ArchiveMetadata.Tes3(2, 0, 0),
                  new ArchiveAssessment(
                      ArchiveDisposition.CONFORMING, new ValidationExtent.Structure(), List.of()));
            })) {
      ArchiveAssessment structure = archive.inspection().assessment();
      ArchiveException spanOverflow =
          assertThrows(ArchiveException.class, () -> archive.entry(0).openContent());
      assertEntryFailure(
          spanOverflow,
          FailureKind.POLICY,
          "io.resource-capacity",
          Operation.READ_CONTENT,
          0,
          "Data\\OverflowSpan.bin",
          path,
          true);
      assertSame(structure, spanOverflow.assessment().orElseThrow());

      ArchiveException ddsOverflow =
          assertThrows(ArchiveException.class, () -> archive.entry(1).openContent());
      assertEntryFailure(
          ddsOverflow,
          FailureKind.POLICY,
          "io.resource-capacity",
          Operation.READ_CONTENT,
          1,
          "Textures\\Overflow.dds",
          path,
          true);
      assertSame(structure, ddsOverflow.assessment().orElseThrow());
    }
  }

  /** Creates synthetic entry metadata shared by {@link OwnedArchive} unit and race tests. */
  static EntryMetadata syntheticMeta(long ordinal, String name, long decoded, long stored) {
    return new EntryMetadata(
        ArchiveFamily.TES3_BSA,
        ArchiveEncoding.tes3(),
        ordinal,
        name,
        Optional.empty(),
        Map.of(),
        decoded,
        stored,
        new EntryMetadata.Tes3(0, 0, 0, 0));
  }

  /** Compresses bytes with standard zlib framing for streaming cursor fixtures. */
  static byte[] deflate(byte[] input) {
    Deflater deflater = new Deflater();
    try {
      deflater.setInput(input);
      deflater.finish();
      byte[] buffer = new byte[Math.max(64, input.length * 2)];
      int length = deflater.deflate(buffer);
      return java.util.Arrays.copyOf(buffer, length);
    } finally {
      deflater.end();
    }
  }

  /** Concatenates byte arrays into one expected payload buffer. */
  private static byte[] concat(byte[]... parts) {
    int total = 0;
    for (byte[] part : parts) total += part.length;
    byte[] combined = new byte[total];
    int offset = 0;
    for (byte[] part : parts) {
      System.arraycopy(part, 0, combined, offset, part.length);
      offset += part.length;
    }
    return combined;
  }

  /** Supplies a fresh channel with its declared exact source length. */
  private static PackSource.GeneratedEntry generated(String name, byte[] bytes) {
    return new PackSource.GeneratedEntry(
        name,
        bytes.length,
        () -> java.nio.channels.Channels.newChannel(new java.io.ByteArrayInputStream(bytes)));
  }

  /** Builds a 0x68 BSA request with embedded names and zlib compression enabled. */
  private static PackRequest bsa68EmbeddedCompressedRequest(Path target, PackSource source) {
    var standard =
        PackRequest.standard(
            target,
            ArchiveFamily.FO3_FNV_SKYRIM_LE_BSA,
            new ArchiveEncoding(
                Optional.of(new WireVersion(0x68)), Optional.empty(), OptionalLong.empty()),
            List.of(source),
            Optional.empty());
    return new PackRequest(
        standard.destination(),
        standard.family(),
        standard.encoding(),
        standard.compatibilityProfile(),
        standard.sources(),
        standard.targetPolicy(),
        standard.diagnosticPolicy(),
        standard.resourceLimits(),
        standard.workerSelection(),
        new PackOptions(
            List.of(),
            PackOptions.Compression.ZLIB,
            false,
            new PackOptions.Splitting.UpToBytes(0),
            new FlagSelection.Explicit(0x103),
            FlagSelection.AUTOMATIC),
        standard.ddsTarget());
  }

  /** Builds a Starfield v3 General BA2 request using raw LZ4 compression. */
  private static PackRequest starfieldGeneralV3Request(Path target, PackSource source) {
    var standard =
        PackRequest.standard(
            target,
            ArchiveFamily.STARFIELD_GENERAL_BA2,
            new ArchiveEncoding(
                Optional.of(new WireVersion(3)), Optional.of(Ba2Subtype.GNRL), OptionalLong.of(3)),
            List.of(source),
            Optional.empty());
    return new PackRequest(
        standard.destination(),
        standard.family(),
        standard.encoding(),
        standard.compatibilityProfile(),
        standard.sources(),
        standard.targetPolicy(),
        standard.diagnosticPolicy(),
        standard.resourceLimits(),
        standard.workerSelection(),
        new PackOptions(
            List.of(),
            PackOptions.Compression.LZ4_RAW,
            false,
            new PackOptions.Splitting.UpToBytes(0),
            FlagSelection.AUTOMATIC,
            FlagSelection.AUTOMATIC),
        standard.ddsTarget());
  }

  /** Builds a minimal valid BC1 DDS payload for DX10 archive fixtures. */
  private static byte[] bc1(int width, int height, int mips, int payloadSize) {
    ByteBuffer source =
        ByteBuffer.allocate(128 + payloadSize).order(java.nio.ByteOrder.LITTLE_ENDIAN);
    source.putInt(0, 0x20534444).putInt(4, 124).putInt(8, 0x21007);
    source.putInt(12, height).putInt(16, width).putInt(28, mips);
    source.putInt(76, 32).putInt(80, 4).putInt(84, 0x31545844).putInt(108, 0x1000);
    for (int i = 128; i < source.capacity(); i++) source.put(i, (byte) (i * 31));
    return source.array();
  }

  /** Reads a cursor to EOF through small windows, so every chunk is served separately. */
  private static byte[] readAll(EntryContent content, int size) throws Exception {
    ByteBuffer all = ByteBuffer.allocate(size);
    ByteBuffer window = ByteBuffer.allocate(3);
    while (content.read(window.clear()) >= 0) all.put(window.flip());
    assertFalse(all.hasRemaining(), "short read");
    return all.array();
  }

  /**
   * Supplies structural metadata directly; this does not parse or certify a TES3 Archive Family.
   */
  private OpenArchive open(Path path, ResourceLimits limits, long length) throws Exception {
    var detection =
        BethesdaArchives.standard()
            .detect(Files.write(directory.resolve("selector"), new byte[] {0, 1, 0, 0}));
    var inspection =
        new ArchiveInspection(
            detection,
            new ArchiveMetadata.Tes3(1, 0, 0),
            new ArchiveAssessment(
                ArchiveDisposition.CONFORMING, new ValidationExtent.Structure(), List.of()));
    return OwnedArchive.load(
        path,
        limits,
        Operation.OPEN,
        session -> {
          session.declareEntries(1);
          session.add(syntheticMeta(0, "a", length, length), 0, length, PayloadCodec.STORED);
          return inspection;
        });
  }

  /** Opens a two-entry archive (ordinal 0 single-span, ordinal 1 DDS) backed by {@code path}. */
  private OpenArchive openSpanAndDds(
      Path path, ResourceLimits limits, byte[] rawHello, byte[] ddsHeader) throws Exception {
    return OwnedArchive.load(
        path,
        limits,
        Operation.OPEN,
        session -> loadSpanAndDds(session, rawHello.length, ddsHeader));
  }

  /** Opens a two-entry archive over a synthetic faulting channel at {@code location}. */
  private OpenArchive openWithChannel(
      FileChannel channel, IoContext location, byte[] rawHello, byte[] ddsHeader) throws Exception {
    return OwnedArchive.load(
        new ArchiveInput(channel, location),
        ResourceLimits.standard(),
        location,
        session -> loadSpanAndDds(session, rawHello.length, ddsHeader));
  }

  /**
   * Populates stored, raw-LZ4 DDS, streaming zlib, and stored-chunk DDS entries for
   * failure-location tests.
   */
  private ArchiveInspection loadSpanAndDds(IndexSession session, int rawLength, byte[] ddsHeader)
      throws IOException {
    var detection =
        BethesdaArchives.standard()
            .detect(Files.write(directory.resolve("selector"), new byte[] {0, 1, 0, 0}));
    session.declareEntries(4);
    session.add(
        syntheticMeta(0, "Data\\Span.bin", rawLength, rawLength),
        0,
        rawLength,
        PayloadCodec.STORED);
    session.addDds(
        syntheticMeta(1, "Textures\\Example.dds", ddsHeader.length + 5L, rawLength),
        ddsHeader,
        List.of(new EntryMetadata.DdsChunk(0, rawLength, 5, 0, 0, 0)),
        PayloadCodec.LZ4_RAW);
    session.add(
        syntheticMeta(2, "Data\\ZlibSpan.bin", 5, rawLength), 0, rawLength, PayloadCodec.ZLIB);
    session.addDds(
        syntheticMeta(3, "Textures\\Stored.dds", ddsHeader.length + (long) rawLength, rawLength),
        ddsHeader,
        List.of(new EntryMetadata.DdsChunk(0, 0, rawLength, 0, 0, 0)),
        PayloadCodec.ZLIB);
    return new ArchiveInspection(
        detection,
        new ArchiveMetadata.Tes3(4, 0, 0),
        new ArchiveAssessment(
            ArchiveDisposition.CONFORMING, new ValidationExtent.Structure(), List.of()));
  }

  /**
   * Opens an archive whose metadata budget has been drained down to less than 8 KiB, with a stored
   * entry (0), a raw-LZ4 single-span entry (1), and a raw-LZ4 DDS entry (2).
   */
  private OpenArchive openTightRawLz4Archive(Path path, byte[] ddsHeader) throws Exception {
    var detection =
        BethesdaArchives.standard()
            .detect(Files.write(directory.resolve("selector"), new byte[] {0, 1, 0, 0}));
    return OwnedArchive.load(
        path,
        ResourceLimits.standard(),
        Operation.OPEN,
        session -> {
          session.declareEntries(3);
          for (int window : new int[] {65536, 1024}) {
            while (true) {
              try {
                session.readMetadata(0, window);
              } catch (ArchiveException full) {
                assertEquals(
                    "io.resource-capacity",
                    full.primaryFailure().diagnosticIdentifier().orElseThrow());
                break;
              }
            }
          }
          session.add(syntheticMeta(0, "Data\\Stored.bin", 5, 5), 0, 5, PayloadCodec.STORED);
          session.add(syntheticMeta(1, "Data\\RawSpan.bin", 5, 6), 0, 6, PayloadCodec.LZ4_RAW);
          session.addDds(
              syntheticMeta(2, "Textures\\RawDds.dds", ddsHeader.length + 5L, 6),
              ddsHeader,
              List.of(new EntryMetadata.DdsChunk(0, 6, 5, 0, 0, 0)),
              PayloadCodec.LZ4_RAW);
          return new ArchiveInspection(
              detection,
              new ArchiveMetadata.Tes3(3, 0, 0),
              new ArchiveAssessment(
                  ArchiveDisposition.CONFORMING, new ValidationExtent.Structure(), List.of()));
        });
  }

  /** Asserts every entry-scoped failure field and its matching diagnostic. */
  private static void assertEntryFailure(
      ArchiveException failure,
      FailureKind kind,
      String identifier,
      Operation operation,
      long ordinal,
      String entryName,
      Path path,
      boolean source) {
    assertEquals(kind, failure.kind());
    assertEquals(Optional.of(identifier), failure.primaryFailure().diagnosticIdentifier());
    assertEquals(OperationPhase.PROCESSING, failure.primaryFailure().phase());
    assertEquals(OptionalLong.of(ordinal), failure.primaryFailure().ordinal());
    DiagnosticLocation primaryLocation = failure.primaryFailure().location().orElseThrow();
    assertEquals(source ? Optional.of(path) : Optional.empty(), primaryLocation.archive());
    assertEquals(source ? Optional.empty() : Optional.of(path), primaryLocation.artifact());
    assertEquals(OptionalLong.of(ordinal), primaryLocation.entryOrdinal());
    assertEquals(Optional.of(entryName), primaryLocation.entryName());
    Diagnostic diagnostic =
        failure.diagnostics().stream()
            .filter(d -> d.identifier().equals(identifier))
            .findFirst()
            .orElseThrow();
    assertEquals(operation, diagnostic.operation());
    assertEquals(OperationPhase.PROCESSING, diagnostic.phase());
    assertEquals(primaryLocation, diagnostic.location());
  }

  /** Minimal channel whose positional reads fail with short EOF or a raw {@link IOException}. */
  private static final class FaultingChannel extends FileChannel {
    private final byte[] bytes;
    private final boolean eof;

    private FaultingChannel(byte[] bytes, boolean eof) {
      this.bytes = bytes;
      this.eof = eof;
    }

    @Override
    public int read(ByteBuffer dst, long position) throws IOException {
      if (eof) return -1;
      throw new IOException("disk read failure");
    }

    @Override
    public long size() {
      return bytes.length;
    }

    @Override
    public int read(ByteBuffer dst) {
      throw new UnsupportedOperationException();
    }

    @Override
    public long read(ByteBuffer[] dsts, int offset, int length) {
      throw new UnsupportedOperationException();
    }

    @Override
    public int write(ByteBuffer src) {
      throw new UnsupportedOperationException();
    }

    @Override
    public long write(ByteBuffer[] srcs, int offset, int length) {
      throw new UnsupportedOperationException();
    }

    @Override
    public long position() {
      throw new UnsupportedOperationException();
    }

    @Override
    public FileChannel position(long newPosition) {
      throw new UnsupportedOperationException();
    }

    @Override
    public FileChannel truncate(long size) {
      throw new UnsupportedOperationException();
    }

    @Override
    public void force(boolean metaData) {
      throw new UnsupportedOperationException();
    }

    @Override
    public long transferTo(long position, long count, WritableByteChannel target) {
      throw new UnsupportedOperationException();
    }

    @Override
    public long transferFrom(ReadableByteChannel src, long position, long count) {
      throw new UnsupportedOperationException();
    }

    @Override
    public int write(ByteBuffer src, long position) {
      throw new UnsupportedOperationException();
    }

    @Override
    public MappedByteBuffer map(MapMode mode, long position, long size) {
      throw new UnsupportedOperationException();
    }

    @Override
    public FileLock lock(long position, long size, boolean shared) {
      throw new UnsupportedOperationException();
    }

    @Override
    public FileLock tryLock(long position, long size, boolean shared) {
      throw new UnsupportedOperationException();
    }

    @Override
    protected void implCloseChannel() {}
  }
}

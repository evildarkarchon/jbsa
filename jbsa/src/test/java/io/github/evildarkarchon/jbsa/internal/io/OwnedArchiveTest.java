package io.github.evildarkarchon.jbsa.internal.io;

import static org.junit.jupiter.api.Assertions.*;

import io.github.evildarkarchon.jbsa.*;
import io.github.evildarkarchon.jbsa.internal.codec.PayloadCodec;
import java.nio.ByteBuffer;
import java.nio.channels.ClosedChannelException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.HexFormat;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.OptionalLong;
import java.util.Set;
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
   * A reader admits each Payload Codec once, when it first needs it, not once per call (#92, user
   * story 9): the index session across repeated payload prefixes, and the archive across every raw
   * chunk of a DX10 texture and every cursor opened on it.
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
                  new EntryMetadata(
                      ArchiveFamily.TES3_BSA,
                      ArchiveEncoding.tes3(),
                      0,
                      "a",
                      Optional.empty(),
                      Map.of(),
                      decoded,
                      6,
                      new EntryMetadata.Tes3(0, 0, 0, 0)),
                  header,
                  chunks,
                  PayloadCodec.LZ4_RAW);
              return inspection;
            })) {
      assertEquals(1, sessionAdmissions[0]);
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
          session.add(
              new EntryMetadata(
                  ArchiveFamily.TES3_BSA,
                  ArchiveEncoding.tes3(),
                  0,
                  "a",
                  Optional.empty(),
                  Map.of(),
                  length,
                  length,
                  new EntryMetadata.Tes3(0, 0, 0, 0)),
              0,
              length,
              PayloadCodec.STORED);
          return inspection;
        });
  }
}

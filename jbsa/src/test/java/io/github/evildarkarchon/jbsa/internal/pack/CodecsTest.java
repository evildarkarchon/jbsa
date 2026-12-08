package io.github.evildarkarchon.jbsa.internal.pack;

import static org.junit.jupiter.api.Assertions.*;

import io.github.evildarkarchon.jbsa.NormalizedNameIdentity;
import io.github.evildarkarchon.jbsa.Operation;
import io.github.evildarkarchon.jbsa.internal.codec.AdmittedCodec;
import io.github.evildarkarchon.jbsa.internal.codec.Lz4Runtime;
import io.github.evildarkarchon.jbsa.internal.codec.PayloadCodec;
import io.github.evildarkarchon.jbsa.internal.io.IoContext;
import java.nio.file.Path;
import java.util.List;
import java.util.Set;
import org.junit.jupiter.api.Test;

/**
 * The codec map's own readback costing: deriving decode credits directly from the payloads a part
 * stores across segmented and unsegmented Emissions.
 */
final class CodecsTest {
  private static final IoContext CONTEXT =
      IoContext.destination(Path.of("unused.mem").toAbsolutePath(), Operation.PACK);

  /**
   * Segmented SetOwners parts charge each codec their segments actually store: zlib charges its
   * fixed decode cost, raw LZ4 tracks the largest stored and decoded sizes across segments (even
   * when those maxima come from different segments or DX10 chunks), entries sharing a stored owner
   * are excluded from raw blocks, all-stored parts charge zero (no legacy zlib floor), mixed codecs
   * take the per-dimension maximum, and an unadmitted codec fails fast.
   */
  @Test
  void segmentedReadbackChargesStoredSegmentCodecsAndWholeBlockMaxima() throws Exception {
    Codecs codecs = Codecs.admit(Set.of(PayloadCodec.LZ4_RAW), CONTEXT);
    AdmittedCodec.Cost zlib = new AdmittedCodec.Cost(66_560, 65_536);

    // Zlib segments charge zlib's fixed decode cost regardless of block size.
    var zlibPart =
        List.of(
            segmented("Data/A.bin", 10, PayloadCodec.ZLIB, segment(10, 18, PayloadCodec.ZLIB, 0)),
            segmented(
                "Data/B.bin", 700, PayloadCodec.ZLIB, segment(700, 40, PayloadCodec.ZLIB, 1)));
    assertEquals(zlib, codecs.readbackCost(zlibPart));

    // Raw LZ4 takes maxStored=1_200 from one segment and maxDecoded=1_000 from another; an entry
    // planned as LZ4_RAW whose resolved segment shares a STORED owner is ignored for raw blocks.
    var rawPart =
        List.of(
            segmented(
                "Data/A.bin",
                100,
                PayloadCodec.LZ4_RAW,
                segment(100, 1_200, PayloadCodec.LZ4_RAW, 0)),
            segmented(
                "Data/B.bin",
                1_000,
                PayloadCodec.LZ4_RAW,
                segment(1_000, 200, PayloadCodec.LZ4_RAW, 1)),
            segmented(
                "Data/C.bin",
                5_000,
                PayloadCodec.LZ4_RAW,
                segment(5_000, 5_000, PayloadCodec.STORED, 2)));
    assertEquals(rawCost(1_200, 1_000), codecs.readbackCost(rawPart));

    // DX10 multi-chunk entry: largest stored and decoded sizes come from different chunks.
    var dx10Part =
        List.of(
            segmented(
                "Textures/B.dds",
                172_032,
                PayloadCodec.LZ4_RAW,
                segment(131_072, 100, PayloadCodec.LZ4_RAW, 0),
                segment(40_960, 41_000, PayloadCodec.LZ4_RAW, 1)));
    assertEquals(rawCost(41_000, 131_072), codecs.readbackCost(dx10Part));

    // All-stored part (even with LZ4_RAW admitted and entry planned as LZ4_RAW sharing a STORED
    // owner) charges zero codec memory: no legacy zlib floor.
    var storedPart =
        List.of(
            segmented(
                "Data/A.bin", 10, PayloadCodec.STORED, segment(10, 10, PayloadCodec.STORED, 0)),
            segmented(
                "Data/B.bin",
                700,
                PayloadCodec.LZ4_RAW,
                segment(700, 700, PayloadCodec.STORED, 1)));
    assertEquals(new AdmittedCodec.Cost(0, 0), codecs.readbackCost(storedPart));
    assertEquals(new AdmittedCodec.Cost(0, 0), codecs.readbackCost(List.of()));

    // Mixed codecs in one part take the per-dimension maximum because one entry decodes at a time.
    AdmittedCodec.Cost raw = rawCost(1_200, 1_000);
    var mixedPart =
        List.of(
            segmented("Data/A.bin", 700, PayloadCodec.ZLIB, segment(700, 40, PayloadCodec.ZLIB, 0)),
            segmented(
                "Data/B.bin",
                1_000,
                PayloadCodec.LZ4_RAW,
                segment(1_000, 1_200, PayloadCodec.LZ4_RAW, 1)));
    assertEquals(
        new AdmittedCodec.Cost(
            Math.max(zlib.heapBytes(), raw.heapBytes()),
            Math.max(zlib.nativeBytes(), raw.nativeBytes())),
        codecs.readbackCost(mixedPart));

    // Unadmitted codec in a segment is rejected as a JBSA bug.
    var unadmittedFrame =
        List.of(
            segmented(
                "Data/A.bin",
                100,
                PayloadCodec.BSA_LZ4_FRAME,
                segment(100, 80, PayloadCodec.BSA_LZ4_FRAME, 0)));
    assertThrows(IllegalStateException.class, () -> codecs.readbackCost(unadmittedFrame));

    Codecs jdkOnly = Codecs.admit(Set.of(), CONTEXT);
    assertThrows(IllegalStateException.class, () -> jdkOnly.readbackCost(rawPart));
  }

  /**
   * Unsegmented PerPartRecords and Streamed parts inspect each entry's own codec, subtract any
   * framing bytes from storedSize, and use source.size() as the decoded size for whole-block
   * codecs. Whole-block entries with UNKNOWN_SIZE or storedSize smaller than their frame, as well
   * as unadmitted codecs, are rejected as JBSA bugs.
   */
  @Test
  void unsegmentedReadbackChargesEntryCodecsSubtractsFramesAndGuardsUnknownWholeBlockSizes()
      throws Exception {
    Codecs codecs = Codecs.admit(Set.of(PayloadCodec.BSA_LZ4_FRAME, PayloadCodec.LZ4_RAW), CONTEXT);
    AdmittedCodec.Cost zlib = new AdmittedCodec.Cost(66_560, 65_536);
    AdmittedCodec.Cost frame =
        switch (Lz4Runtime.selected()) {
          case NATIVE -> new AdmittedCodec.Cost(4_096, 9_633_792);
          case PORTABLE -> new AdmittedCodec.Cost(8_392_704, 0);
        };

    // Stored unsegmented entries (Streamed or PerPartRecords) charge zero.
    var storedPart =
        List.of(
            unsegmented("a.bin", 128, PayloadCodec.STORED, new byte[0], 128),
            unsegmented("b.bin", 64, PayloadCodec.STORED, new byte[6], 70));
    assertEquals(new AdmittedCodec.Cost(0, 0), codecs.readbackCost(storedPart));

    // Streaming codecs (ZLIB, BSA_LZ4_FRAME) charge their fixed decode costs regardless of size.
    var zlibPart =
        List.of(
            unsegmented(
                "a.bin", 512, PayloadCodec.ZLIB, new byte[4], Admitted.Planned.UNKNOWN_SIZE));
    assertEquals(zlib, codecs.readbackCost(zlibPart));

    var framePart =
        List.of(unsegmented("a.bin", 512, PayloadCodec.BSA_LZ4_FRAME, new byte[4], 300));
    assertEquals(frame, codecs.readbackCost(framePart));

    // Framed unsegmented whole-block entries subtract frame.length from storedSize and take
    // source.size() as decoded size; maxima may come from different entries.
    var framedRawPart =
        List.of(
            // stored payload = 1_210 - 10 = 1_200, decoded = 100
            unsegmented("a.bin", 100, PayloadCodec.LZ4_RAW, new byte[10], 1_210),
            // stored payload = 204 - 4 = 200, decoded = 1_000
            unsegmented("b.bin", 1_000, PayloadCodec.LZ4_RAW, new byte[4], 204));
    assertEquals(rawCost(1_200, 1_000), codecs.readbackCost(framedRawPart));

    // Unsegmented whole-block entry with UNKNOWN_SIZE fails fast.
    var unknownRaw =
        List.of(
            unsegmented(
                "u.bin", 100, PayloadCodec.LZ4_RAW, new byte[4], Admitted.Planned.UNKNOWN_SIZE));
    assertThrows(IllegalStateException.class, () -> codecs.readbackCost(unknownRaw));

    // Unsegmented whole-block entry whose storedSize is smaller than its frame fails fast.
    var shortFrameRaw = List.of(unsegmented("s.bin", 100, PayloadCodec.LZ4_RAW, new byte[8], 4));
    assertThrows(IllegalStateException.class, () -> codecs.readbackCost(shortFrameRaw));

    // Unadmitted unsegmented codec fails fast.
    Codecs rawOnly = Codecs.admit(Set.of(PayloadCodec.LZ4_RAW), CONTEXT);
    assertThrows(IllegalStateException.class, () -> rawOnly.readbackCost(framePart));
  }

  /** Expected raw LZ4 readback cost (decode working set + decoded copy) for the active provider. */
  private static AdmittedCodec.Cost rawCost(long maxStored, long maxDecoded) {
    long working = maxStored + maxDecoded + 16;
    return switch (Lz4Runtime.selected()) {
      case NATIVE -> new AdmittedCodec.Cost(4_096 + maxDecoded, working);
      case PORTABLE -> new AdmittedCodec.Cost(4_096 + working + maxDecoded, 0);
    };
  }

  private static Admitted.Planned<String> unsegmented(
      String name, long sourceSize, PayloadCodec codec, byte[] frame, long storedSize) {
    return new Admitted.Planned<>(entry(name, sourceSize), name, codec, frame, storedSize);
  }

  private static Admitted.Planned<String> segmented(
      String name, long sourceSize, PayloadCodec entryCodec, Admitted.Segment... segments) {
    return new Admitted.Planned<>(entry(name, sourceSize), name, entryCodec, new byte[0])
        .segmented(name, List.of(segments));
  }

  private static Admitted.Segment segment(long raw, long stored, PayloadCodec codec, int owner) {
    return new Admitted.Segment(raw, stored, codec, owner);
  }

  private static PackSources.Entry entry(String name, long size) {
    return new PackSources.Entry(
        name,
        new NormalizedNameIdentity(name.replace('/', '\\').toLowerCase(java.util.Locale.ROOT)),
        size,
        IoContext.generated(name, Operation.PACK));
  }
}

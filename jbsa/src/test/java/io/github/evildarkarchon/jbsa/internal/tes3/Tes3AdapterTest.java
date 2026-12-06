package io.github.evildarkarchon.jbsa.internal.tes3;

import static org.junit.jupiter.api.Assertions.*;

import io.github.evildarkarchon.jbsa.*;
import io.github.evildarkarchon.jbsa.internal.codec.PayloadCodec;
import io.github.evildarkarchon.jbsa.internal.io.IoContext;
import io.github.evildarkarchon.jbsa.internal.io.PackSources;
import io.github.evildarkarchon.jbsa.internal.pack.Admitted;
import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.nio.charset.StandardCharsets;
import java.nio.file.Path;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import org.junit.jupiter.api.Test;

/** Pure input-to-output tests of the TES3 adapter; nothing here performs I/O. */
class Tes3AdapterTest {
  private static final Path TARGET = Path.of("unused.bsa").toAbsolutePath();
  private static final IoContext CONTEXT = IoContext.destination(TARGET, Operation.PACK);

  /**
   * Hash order is the low word, then the high word (both unsigned), then canonical ASCII name
   * bytes; the adapter encodes each canonical identity as US-ASCII and computes its real TES3 hash.
   */
  @Test
  void plansStoredEntriesInHashThenUnsignedNameOrder() throws Exception {
    var admitted = admitted(PackOptions.standard());
    List<Admitted.Planned<Tes3Adapter.WireName>> planned =
        admitted.plan(
            List.of(
                entry("baaaa@@@@@", 1),
                entry("bc", 1),
                entry("A", "a", 1),
                entry("aaaab@@@@@", 1),
                entry("d", 1),
                entry("b", 1)),
            CONTEXT);
    // Low word precedes high word ("a" has low=0, high=0x80000030; "bc" has low=0x62,
    // high=0x6000000c); unsigned high orders "d" (0x40000006) before "b" (0x80000018) and "a"
    // (0x80000030); "aaaab@@@@@" and "baaaa@@@@@" share the same TES3 hash (0x4040400061616103L)
    // and break ties on canonical ASCII bytes.
    assertEquals(
        List.of("d", "b", "A", "bc", "aaaab@@@@@", "baaaa@@@@@"),
        planned.stream().map(entry -> entry.source().displayName()).toList());
    assertEquals(
        List.of(
            0x4000_0006_0000_0000L,
            0x8000_0018_0000_0000L,
            0x8000_0030_0000_0000L,
            0x6000_000c_0000_0062L,
            0x4040_4000_6161_6103L,
            0x4040_4000_6161_6103L),
        planned.stream().map(entry -> entry.key().hash()).toList());
    for (var entry : planned) {
      assertEquals(PayloadCodec.STORED, entry.codec());
      assertEquals(0, entry.frame().length);
      assertArrayEquals(
          entry.source().identity().value().getBytes(StandardCharsets.US_ASCII),
          entry.key().bytes());
    }
  }

  /**
   * TES3 declares the streamed Emission, which shares raw bytes per part and charges splits the
   * decoded size; the split cost adds a fixed allowance and the name bytes.
   */
  @Test
  void declaresStreamedEmission() throws Exception {
    var admitted = admitted(PackOptions.standard());
    assertEquals(new Admitted.Emission.Streamed<>(), admitted.emission());
    assertEquals(200, admitted.splitCost().fixed());
    var key = admitted.plan(List.of(entry("abc", 1)), CONTEXT).getFirst().key();
    assertEquals(3, admitted.splitCost().nameCost().applyAsLong(key));
  }

  /** A declared size beyond u32 fails in plan, before splitting or the decoded-size limit. */
  @Test
  void planRejectsSizesBeyondU32() throws Exception {
    var admitted = admitted(PackOptions.standard());
    var failure =
        assertThrows(
            ArchiveException.class,
            () -> admitted.plan(List.of(entry("a", 0x1_0000_0000L)), CONTEXT));
    assertEquals(Optional.of("tes3.wire-limit"), failure.primaryFailure().diagnosticIdentifier());
    assertEquals(FailureKind.POLICY, failure.kind());
  }

  /**
   * TES3 wire names are strictly US-ASCII; a non-ASCII identity fails closed rather than silently
   * substituting replacement bytes.
   */
  @Test
  void planRejectsNonAsciiIdentity() throws Exception {
    var admitted = admitted(PackOptions.standard());
    var failure =
        assertThrows(
            ArchiveException.class, () -> admitted.plan(List.of(entry("caf\u00e9", 1)), CONTEXT));
    assertEquals(
        Optional.of("pack.invalid-encode-name"), failure.primaryFailure().diagnosticIdentifier());
    assertEquals(FailureKind.POLICY, failure.kind());
  }

  /**
   * The payload start is the 12-byte header plus 20 bytes and one NUL-terminated name per entry.
   */
  @Test
  void layoutPlacesPayloadsAfterTheCompleteMetadata() throws Exception {
    var admitted = admitted(PackOptions.standard());
    var part = admitted.plan(List.of(entry("a", 3), entry("bc", 5)), CONTEXT);
    var layout = admitted.layout(part, CONTEXT);
    assertEquals(12 + 2 * 20 + 2 + 3, layout.payloadStart());
    assertEquals(layout.payloadStart(), layout.metadataBytes());
  }

  /** An undeduplicated payload offset beyond u32 cannot be encoded, even if sharing would help. */
  @Test
  void layoutRejectsPayloadOffsetsBeyondU32() throws Exception {
    var admitted = admitted(PackOptions.standard());
    var fits = List.of(entry("a", 0xffff_ffffL), entry("ab", 1));
    admitted.layout(admitted.plan(fits, CONTEXT), CONTEXT);
    // Real TES3 hash order is "a" (low 0) -> "ab" (low 0x61) -> "bc" (low 0x62), so "bc" starts
    // at 0x1_0000_0000L.
    var overflow = List.of(entry("a", 0xffff_ffffL), entry("ab", 1), entry("bc", 0));
    var failure =
        assertThrows(
            ArchiveException.class,
            () -> admitted.layout(admitted.plan(overflow, CONTEXT), CONTEXT));
    assertEquals(Optional.of("tes3.wire-limit"), failure.primaryFailure().diagnosticIdentifier());
  }

  /** Tables carry sizes, payload-relative offsets (repeated when shared), names, and hashes. */
  @Test
  void tablesPatchEveryRecordAfterPlacement() throws Exception {
    var admitted = admitted(PackOptions.standard());
    var part = admitted.plan(List.of(entry("a", 3), entry("bc", 3)), CONTEXT);
    var layout = admitted.layout(part, CONTEXT);
    long start = layout.payloadStart();
    var placed =
        List.of(
            new Admitted.Placed<>(part.get(0), start, 3),
            // The second entry shares the first entry's stored copy.
            new Admitted.Placed<>(part.get(1), start, 3));
    var patches = admitted.tables(placed, layout);
    long hashOffset = 2 * 12 + 2 + 3;
    assertEquals(
        List.of(0L, 12L, 12L + 2 * 8, 12L + 2 * 12, 12L + hashOffset),
        patches.stream().map(Admitted.Patch::position).toList());
    assertArrayEquals(words(0x100, hashOffset, 2), patches.get(0).bytes());
    assertArrayEquals(words(3, 0, 3, 0), patches.get(1).bytes());
    assertArrayEquals(words(0, 2), patches.get(2).bytes());
    assertArrayEquals("a\0bc\0".getBytes(StandardCharsets.US_ASCII), patches.get(3).bytes());
    assertArrayEquals(
        ByteBuffer.allocate(16)
            .order(ByteOrder.LITTLE_ENDIAN)
            .putLong(0x8000_0030_0000_0000L)
            .putLong(0x6000_000c_0000_0062L)
            .array(),
        patches.get(4).bytes());
    // The patches tile the metadata exactly, ending at the payload start.
    var last = patches.getLast();
    assertEquals(start, last.position() + last.bytes().length);
  }

  /**
   * D6: a compressed global choice is refused, while stored and the family default are admitted.
   */
  @Test
  void admitRejectsCompressedGlobalCodecs() throws Exception {
    for (var compression : PackOptions.Compression.values()) {
      var options = options(compression, Map.of());
      boolean stored =
          compression == PackOptions.Compression.FAMILY_DEFAULT
              || compression == PackOptions.Compression.STORED;
      if (stored) assertNotNull(admitted(options), compression.name());
      else {
        var failure = assertThrows(ArchiveException.class, () -> admitted(options));
        assertEquals(
            Optional.of("tes3.unsupported-codec"), failure.primaryFailure().diagnosticIdentifier());
        assertEquals(FailureKind.UNSUPPORTED, failure.kind());
      }
    }
  }

  /** An entry codec override is inapplicable, and that rule precedes the global codec rule. */
  @Test
  void entryCompressionOverridesPrecedeTheCodecRule() {
    var options =
        options(
            PackOptions.Compression.ZLIB,
            Map.of(new NormalizedNameIdentity("a"), PackOptions.Compression.STORED));
    var failure = assertThrows(ArchiveException.class, () -> admitted(options));
    assertEquals(
        Optional.of("tes3.entry-compression-inapplicable"),
        failure.primaryFailure().diagnosticIdentifier());
  }

  /** Admits a TES3 request with the given options through the adapter singleton. */
  private static Admitted<Tes3Adapter.WireName> admitted(PackOptions options)
      throws ArchiveException {
    var standard =
        PackRequest.standard(
            TARGET, ArchiveFamily.TES3_BSA, ArchiveEncoding.tes3(), List.of(), Optional.empty());
    var request =
        new PackRequest(
            standard.destination(),
            standard.family(),
            standard.encoding(),
            standard.compatibilityProfile(),
            standard.sources(),
            standard.targetPolicy(),
            standard.diagnosticPolicy(),
            standard.resourceLimits(),
            standard.workerSelection(),
            options,
            standard.ddsTarget());
    return Tes3Adapter.INSTANCE.admit(request, CONTEXT);
  }

  /** Standard options with only the global codec and entry overrides replaced. */
  private static PackOptions options(
      PackOptions.Compression compression,
      Map<NormalizedNameIdentity, PackOptions.Compression> entryCompression) {
    return new PackOptions(
        List.of(),
        compression,
        true,
        new PackOptions.Splitting.FamilyDefault(),
        FlagSelection.AUTOMATIC,
        FlagSelection.AUTOMATIC,
        entryCompression);
  }

  /** A planned source whose payload pure adapter methods never consume. */
  private static PackSources.Entry entry(String name, long size) {
    return entry(name, name, size);
  }

  /** A planned source with distinct display and canonical names; pure methods never read it. */
  private static PackSources.Entry entry(String displayName, String identity, long size) {
    return new PackSources.Entry(
        displayName,
        new NormalizedNameIdentity(identity),
        size,
        (reader, processing) -> {
          throw new AssertionError("Adapters must not read payloads");
        },
        IoContext.generated(displayName, Operation.PACK));
  }

  /** Serializes little-endian u32 words. */
  private static byte[] words(long... values) {
    var bytes = ByteBuffer.allocate(values.length * 4).order(ByteOrder.LITTLE_ENDIAN);
    for (long value : values) bytes.putInt((int) value);
    return bytes.array();
  }
}

package io.github.evildarkarchon.jbsa.internal.pack;

import static org.junit.jupiter.api.Assertions.*;

import io.github.evildarkarchon.jbsa.*;
import io.github.evildarkarchon.jbsa.internal.codec.AdmittedCodec;
import io.github.evildarkarchon.jbsa.internal.codec.Lz4Runtime;
import io.github.evildarkarchon.jbsa.internal.codec.PayloadCodec;
import io.github.evildarkarchon.jbsa.internal.io.IoContext;
import io.github.evildarkarchon.jbsa.internal.io.OperationSession;
import io.github.evildarkarchon.jbsa.internal.io.ResourceBudget;
import java.nio.charset.Charset;
import java.nio.charset.StandardCharsets;
import java.nio.file.Path;
import java.util.List;
import java.util.Locale;
import java.util.Optional;
import java.util.Set;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

/**
 * Pins {@link PartStaging#writer} readback reservation accounting (combining {@code OwnedArchive}
 * reader credits, {@code PayloadWindows.WINDOW_BYTES}, and {@code Codecs.readbackCost}) and {@link
 * SetOwnerStabilizer#replayHeap} without double-counting the readback window.
 */
final class PartStagingTest {
  private static final Admitted.Readback READBACK =
      new Admitted.Readback("test.noncanonical-staged-output");

  @TempDir Path temporary;

  /**
   * Readback reserves exact OwnedArchive credits (512 * entries + 8 * metadataBytes + 512 cursor +
   * 1 handle), plus the 64 KiB decode window and the part's codec cost. Exhausting heap, native, or
   * handles fails with POLICY io.resource-capacity before opening the staged file and leaves the
   * budget intact; exact ceilings proceed to open the staged file as an Operation Destination
   * (ADR-0006) and release the lease on unwind.
   */
  @Test
  void readbackReservesOwnedArchiveWindowAndCodecCreditsAcrossAllDimensions() throws Exception {
    Path missing = temporary.resolve("missing.ba2");
    var layout = new Admitted.Layout(96, 120);

    // Zlib part: 2 entries, 120 metadata bytes, fixed zlib decode cost (66_560 heap, 65_536 native)
    var zlibPart =
        List.of(
            segmented("Data/A.bin", 10, PayloadCodec.ZLIB, segment(10, 18, PayloadCodec.ZLIB, 0)),
            segmented(
                "Data/B.bin", 700, PayloadCodec.ZLIB, segment(700, 40, PayloadCodec.ZLIB, 1)));
    long zlibHeap = 512L * 2 + 8L * 120 + 512 + 65_536 + 66_560;
    long zlibNative = 65_536;
    assertExactReservation(missing, zlibPart, layout, Set.of(), zlibHeap, zlibNative);

    // All-stored part: zero codec cost (no legacy zlib floor)
    var storedPart =
        List.of(
            segmented(
                "Data/A.bin", 10, PayloadCodec.STORED, segment(10, 10, PayloadCodec.STORED, 0)),
            segmented(
                "Data/B.bin", 700, PayloadCodec.STORED, segment(700, 700, PayloadCodec.STORED, 1)));
    long storedHeap = 512L * 2 + 8L * 120 + 512 + 65_536;
    assertExactReservation(
        missing, storedPart, layout, Set.of(PayloadCodec.LZ4_RAW), storedHeap, 0);

    // Raw LZ4 part: provider-specific decode cost + decoded copy for maxStored=1_200,
    // maxDecoded=1_000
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
                segment(1_000, 200, PayloadCodec.LZ4_RAW, 1)));
    long working = 1_200L + 1_000L + 16;
    AdmittedCodec.Cost rawCodec =
        switch (Lz4Runtime.selected()) {
          case NATIVE -> new AdmittedCodec.Cost(4_096 + 1_000, working);
          case PORTABLE -> new AdmittedCodec.Cost(4_096 + working + 1_000, 0);
        };
    long rawHeap = 512L * 2 + 8L * 120 + 512 + 65_536 + rawCodec.heapBytes();
    assertExactReservation(
        missing, rawPart, layout, Set.of(PayloadCodec.LZ4_RAW), rawHeap, rawCodec.nativeBytes());
  }

  /**
   * Arithmetic overflow in the reader heap estimate fails with POLICY io.resource-capacity even
   * under a Long.MAX_VALUE heap ceiling, before opening the staged file.
   */
  @Test
  void readbackOverflowFailsWithResourceCapacityBeforeOpen() throws Exception {
    Path missing = temporary.resolve("overflow.ba2");
    var part =
        List.of(
            segmented(
                "Data/A.bin", 10, PayloadCodec.STORED, segment(10, 10, PayloadCodec.STORED, 0)));
    var overflowLayout = new Admitted.Layout(96, Long.MAX_VALUE / 8 + 1);
    try (var budget = budget(missing, Long.MAX_VALUE, 0, 1)) {
      var writer =
          PartStaging.writer(
              ignored -> {},
              Optional.of(READBACK),
              part,
              overflowLayout,
              run(missing, budget, Set.of()));
      var failure = assertThrows(ArchiveException.class, () -> writer.validate(missing));
      assertEquals(FailureKind.POLICY, failure.kind());
      assertEquals(
          Optional.of("io.resource-capacity"), failure.primaryFailure().diagnosticIdentifier());
    }
  }

  /** An empty readback policy skips reservation and never opens the staged file. */
  @Test
  void emptyReadbackSkipsReservationAndReopen() throws Exception {
    Path missing = temporary.resolve("skipped.bsa");
    var part =
        List.of(
            segmented(
                "Data/A.bin", 10, PayloadCodec.STORED, segment(10, 10, PayloadCodec.STORED, 0)));
    var layout = new Admitted.Layout(96, 120);
    try (var budget = budget(missing, 0, 0, 0)) {
      var writer =
          PartStaging.writer(
              ignored -> {}, Optional.empty(), part, layout, run(missing, budget, Set.of()));
      assertDoesNotThrow(() -> writer.validate(missing));
    }
  }

  /**
   * SetOwnerStabilizer reserves only its own replay window plus bounded record/header buffers; the
   * readback window is reserved by PartStaging instead of being double-counted here.
   */
  @Test
  void setOwnerReplayHeapExcludesReadbackWindow() {
    var stabilizer = new SetOwnerStabilizer<>(minimalAdmitted(), Optional.empty());
    long expected = PayloadWindows.WINDOW_BYTES + 1024L;
    assertEquals(expected, stabilizer.replayHeap(false));
    assertEquals(expected, stabilizer.replayHeap(true));
  }

  private void assertExactReservation(
      Path missing,
      List<Admitted.Planned<String>> part,
      Admitted.Layout layout,
      Set<PayloadCodec> requiredCodecs,
      long expectedHeap,
      long expectedNative)
      throws Exception {
    // Heap one byte short: fails with POLICY io.resource-capacity before open, budget untouched.
    try (var budget = budget(missing, expectedHeap - 1, expectedNative, 1)) {
      var writer =
          PartStaging.writer(
              ignored -> {},
              Optional.of(READBACK),
              part,
              layout,
              run(missing, budget, requiredCodecs));
      var failure = assertThrows(ArchiveException.class, () -> writer.validate(missing));
      assertEquals(FailureKind.POLICY, failure.kind());
      assertEquals(
          Optional.of("io.resource-capacity"), failure.primaryFailure().diagnosticIdentifier());
      try (var untouched = budget.reserve(expectedHeap - 1, expectedNative, 1, 0)) {
        assertNotNull(untouched);
      }
    }

    // Native one byte short (when native > 0): fails with POLICY io.resource-capacity before open.
    if (expectedNative > 0) {
      try (var budget = budget(missing, expectedHeap, expectedNative - 1, 1)) {
        var writer =
            PartStaging.writer(
                ignored -> {},
                Optional.of(READBACK),
                part,
                layout,
                run(missing, budget, requiredCodecs));
        var failure = assertThrows(ArchiveException.class, () -> writer.validate(missing));
        assertEquals(FailureKind.POLICY, failure.kind());
        assertEquals(
            Optional.of("io.resource-capacity"), failure.primaryFailure().diagnosticIdentifier());
        try (var untouched = budget.reserve(expectedHeap, expectedNative - 1, 1, 0)) {
          assertNotNull(untouched);
        }
      }
    }

    // Zero handles: fails with POLICY io.resource-capacity before open.
    try (var budget = budget(missing, expectedHeap, expectedNative, 0)) {
      var writer =
          PartStaging.writer(
              ignored -> {},
              Optional.of(READBACK),
              part,
              layout,
              run(missing, budget, requiredCodecs));
      var failure = assertThrows(ArchiveException.class, () -> writer.validate(missing));
      assertEquals(FailureKind.POLICY, failure.kind());
      assertEquals(
          Optional.of("io.resource-capacity"), failure.primaryFailure().diagnosticIdentifier());
      try (var untouched = budget.reserve(expectedHeap, expectedNative, 0, 0)) {
        assertNotNull(untouched);
      }
    }

    // Exact ceilings: reservation succeeds, open fails with DESTINATION at staged path (ADR-0006),
    // and lease unwinds so the full ceiling can be reserved again.
    try (var budget = budget(missing, expectedHeap, expectedNative, 1)) {
      var writer =
          PartStaging.writer(
              ignored -> {},
              Optional.of(READBACK),
              part,
              layout,
              run(missing, budget, requiredCodecs));
      var failure = assertThrows(ArchiveException.class, () -> writer.validate(missing));
      assertEquals(FailureKind.DESTINATION, failure.kind());
      DiagnosticLocation location = failure.primaryFailure().location().orElseThrow();
      assertEquals(Optional.of(missing), location.artifact());
      assertEquals(Optional.empty(), location.archive());
      try (var released = budget.reserve(expectedHeap, expectedNative, 1, 0)) {
        assertNotNull(released);
      }
    }
  }

  private static ResourceBudget budget(
      Path destination, long heapCeiling, long nativeCeiling, long handleCeiling) {
    return new ResourceBudget(
        ResourceLimits.standard(),
        IoContext.destination(destination, Operation.PACK),
        heapCeiling,
        nativeCeiling,
        handleCeiling);
  }

  private static Run run(Path destination, ResourceBudget budget, Set<PayloadCodec> requiredCodecs)
      throws ArchiveException {
    IoContext context = IoContext.destination(destination, Operation.PACK);
    PackRequest request =
        PackRequest.standard(
            destination,
            ArchiveFamily.FO4_GENERAL_BA2,
            new ArchiveEncoding(
                Optional.of(new WireVersion(1)),
                Optional.of(Ba2Subtype.GNRL),
                java.util.OptionalLong.empty()),
            List.of(),
            Optional.empty());
    OperationSession session =
        new OperationSession(
            Operation.PACK,
            request.resourceLimits(),
            request.diagnosticPolicy(),
            OperationControl.standard());
    Codecs codecs = Codecs.admit(requiredCodecs, context);
    return new Run(
        request,
        session,
        context,
        budget,
        (resource, location) -> {},
        new WorkerSelection.UpTo(1),
        codecs);
  }

  private static Admitted<String> minimalAdmitted() {
    return new Admitted<>() {
      @Override
      public Charset nameCharset() {
        return StandardCharsets.US_ASCII;
      }

      @Override
      public String diagnosticPrefix() {
        return "test";
      }

      @Override
      public long defaultSplitTarget() {
        return 0;
      }

      @Override
      public Emission<String> emission() {
        return new Emission.SetOwners<>(Optional.empty());
      }

      @Override
      public SplitCost<String> splitCost() {
        return new SplitCost<>(0, key -> 0);
      }

      @Override
      public List<Planned<String>> plan(List<PackSources.Entry> sources, IoContext context) {
        return List.of();
      }

      @Override
      public Layout layout(List<Planned<String>> part, IoContext context) {
        return new Layout(0, 0);
      }

      @Override
      public List<Patch> tables(List<Placed<String>> part, Layout layout) {
        return List.of();
      }
    };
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
        new NormalizedNameIdentity(name.replace('/', '\\').toLowerCase(Locale.ROOT)),
        size,
        IoContext.generated(name, Operation.PACK));
  }
}

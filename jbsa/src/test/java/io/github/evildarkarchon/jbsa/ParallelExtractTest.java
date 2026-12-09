package io.github.evildarkarchon.jbsa;

import static org.junit.jupiter.api.Assertions.*;

import java.io.ByteArrayInputStream;
import java.nio.channels.Channels;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.Optional;
import java.util.OptionalLong;
import java.util.Set;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

/** Public extraction equivalence across sequential and operation-owned platform workers. */
final class ParallelExtractTest {
  @TempDir Path directory;

  /** Parallel extraction stages on named workers while preserving ordered public evidence. */
  @Test
  void parallelWorkersPreserveSequentialExtraction() throws Exception {
    Path first = Files.write(directory.resolve("first.bin"), new byte[] {7});
    Path second = Files.write(directory.resolve("second.bin"), new byte[] {8});
    Path source = directory.resolve("input.bsa");
    BethesdaArchives.standard()
        .pack(
            PackRequest.standard(
                source,
                ArchiveFamily.TES3_BSA,
                ArchiveEncoding.tes3(),
                List.of(
                    new PackSource.NamedFile("a", first), new PackSource.NamedFile("b", second)),
                Optional.empty()),
            OperationControl.standard());
    Path sequential = directory.resolve("sequential");
    Path parallel = directory.resolve("parallel");
    List<ProgressSnapshot> oneProgress = new ArrayList<>();
    List<ProgressSnapshot> fourProgress = new ArrayList<>();
    AtomicBoolean sawPlatformWorker = new AtomicBoolean();

    OperationReport one =
        BethesdaArchives.standard()
            .extract(
                request(source, sequential, 1),
                new OperationControl(oneProgress::add, () -> false));
    OperationReport four =
        BethesdaArchives.standard()
            .extract(
                request(source, parallel, 4),
                new OperationControl(
                    snapshot -> {
                      fourProgress.add(snapshot);
                      if (snapshot.phase() == OperationPhase.PROCESSING
                          && snapshot.metric() == ProgressMetric.ENTRIES
                          && snapshot.completed() == 1) {
                        sawPlatformWorker.set(
                            Thread.getAllStackTraces().keySet().stream()
                                .anyMatch(
                                    thread ->
                                        thread.isAlive()
                                            && !thread.isDaemon()
                                            && thread.getName().startsWith("jbsa-extract-")
                                            && thread.getName().contains("-worker-")));
                      }
                    },
                    () -> false));

    assertTrue(sawPlatformWorker.get(), "parallel work must use operation-owned platform workers");
    assertArrayEquals(
        Files.readAllBytes(sequential.resolve("a")), Files.readAllBytes(parallel.resolve("a")));
    assertArrayEquals(
        Files.readAllBytes(sequential.resolve("b")), Files.readAllBytes(parallel.resolve("b")));
    assertEquals(
        new ValidationExtent.Payloads(Set.of(0L, 1L)), four.assessment().orElseThrow().extent());
    assertEquals(one.assessment(), four.assessment());
    assertEquals(one.diagnostics(), four.diagnostics());
    assertEquals(oneProgress, fourProgress);
    assertEquals(
        one.artifacts().stream().map(Artifact::state).toList(),
        four.artifacts().stream().map(Artifact::state).toList());
  }

  /** Compressed siblings share the opened archive's bounded decoder capacity without failing. */
  @Test
  void parallelCompressedEntriesWaitForDecoderCapacity() throws Exception {
    byte[] payload = "parallel-compressed-payload".repeat(1024).getBytes(StandardCharsets.US_ASCII);
    List<PackSource> sources = new ArrayList<>();
    for (int index = 0; index < 4; index++) {
      Path file = Files.write(directory.resolve("source-" + index + ".bin"), payload);
      sources.add(new PackSource.NamedFile("Data/Entry" + index + ".bin", file));
    }
    Path archive = directory.resolve("compressed.ba2");
    PackRequest standard =
        PackRequest.standard(
            archive,
            ArchiveFamily.FO4_GENERAL_BA2,
            new ArchiveEncoding(
                Optional.of(new WireVersion(1)),
                Optional.of(Ba2Subtype.GNRL),
                OptionalLong.empty()),
            sources,
            Optional.empty());
    PackOptions zlib =
        new PackOptions(
            List.of(),
            PackOptions.Compression.ZLIB,
            false,
            new PackOptions.Splitting.UpToBytes(0),
            FlagSelection.AUTOMATIC,
            FlagSelection.AUTOMATIC);
    BethesdaArchives.standard()
        .pack(
            new PackRequest(
                standard.destination(),
                standard.family(),
                standard.encoding(),
                standard.compatibilityProfile(),
                standard.sources(),
                standard.targetPolicy(),
                standard.diagnosticPolicy(),
                standard.resourceLimits(),
                new WorkerSelection.UpTo(1),
                zlib,
                standard.ddsTarget()),
            OperationControl.standard());

    OperationReport report =
        BethesdaArchives.standard()
            .extract(
                request(archive, directory.resolve("compressed-output"), 4),
                OperationControl.standard());
    for (int index = 0; index < 4; index++)
      assertArrayEquals(
          payload,
          Files.readAllBytes(directory.resolve("compressed-output/Data/Entry" + index + ".bin")));
    assertEquals(
        new ValidationExtent.Payloads(Set.of(0L, 1L, 2L, 3L)),
        report.assessment().orElseThrow().extent());
  }

  /**
   * Parallel FO4 General BA2 zlib extraction decodes compressed entries concurrently across
   * multiple workers and matches sequential extraction byte-for-byte and in all public evidence.
   */
  @Test
  void parallelZlibExtractionDecodesConcurrentlyAndMatchesSequential() throws Exception {
    List<PackSource> sources = new ArrayList<>();
    for (int index = 0; index < 8; index++) {
      byte[] payload = variedCompressible(2 * 1024 * 1024, index);
      sources.add(
          new PackSource.GeneratedEntry(
              "Data/Zlib" + index + ".bin",
              payload.length,
              () -> Channels.newChannel(new ByteArrayInputStream(payload))));
    }
    Path archive = directory.resolve("parallel-zlib.ba2");
    PackRequest standard =
        PackRequest.standard(
            archive,
            ArchiveFamily.FO4_GENERAL_BA2,
            new ArchiveEncoding(
                Optional.of(new WireVersion(1)),
                Optional.of(Ba2Subtype.GNRL),
                OptionalLong.empty()),
            sources,
            Optional.empty());
    BethesdaArchives.standard()
        .pack(withOptions(standard, PackOptions.Compression.ZLIB, 4), OperationControl.standard());

    assertConcurrentParallelEquivalence(archive, "zlib", 4);
  }

  /**
   * Parallel SSE BSA 0x69 LZ4 frame extraction with more than 3 workers exceeds OwnedArchive's
   * native decode ceiling (~32 MiB), exercising credit contention and wakeup while decoding
   * concurrently and matching sequential extraction identically.
   */
  @Test
  void parallelBsaLz4FrameExtractionExceedsNativeCeilingAndMatchesSequential() throws Exception {
    List<PackSource> sources = new ArrayList<>();
    for (int index = 0; index < 12; index++) {
      byte[] payload = variedCompressible(2 * 1024 * 1024, index + 100);
      sources.add(
          new PackSource.GeneratedEntry(
              "meshes/entry" + index + ".bin",
              payload.length,
              () -> Channels.newChannel(new ByteArrayInputStream(payload))));
    }
    Path archive = directory.resolve("parallel-sse-lz4.bsa");
    PackRequest standard =
        PackRequest.standard(
            archive,
            ArchiveFamily.SSE_BSA,
            new ArchiveEncoding(
                Optional.of(new WireVersion(0x69)), Optional.empty(), OptionalLong.empty()),
            sources,
            Optional.empty());
    BethesdaArchives.standard()
        .pack(
            withOptions(standard, PackOptions.Compression.LZ4_FRAME, 4),
            OperationControl.standard());

    assertConcurrentParallelEquivalence(archive, "bsa-lz4-frame", 6);
  }

  /**
   * Parallel Starfield General raw-LZ4 extraction decodes concurrently and matches sequential
   * extraction across both small entries and large entries whose raw decode costs contend for
   * native capacity.
   */
  @Test
  void parallelStarfieldGeneralRawLz4ExtractionMatchesSequential() throws Exception {
    // 1. Small entries that fit concurrently under OwnedArchive's budget.
    List<PackSource> smallSources = new ArrayList<>();
    for (int index = 0; index < 24; index++) {
      byte[] payload = fastCompressible(512 * 1024, "sf-s-" + index + ":");
      smallSources.add(
          new PackSource.GeneratedEntry(
              "Data/Small" + index + ".bin",
              payload.length,
              () -> Channels.newChannel(new ByteArrayInputStream(payload))));
    }
    Path smallArchive = directory.resolve("starfield-general-small.ba2");
    PackRequest smallBase =
        PackRequest.standard(
            smallArchive,
            ArchiveFamily.STARFIELD_GENERAL_BA2,
            new ArchiveEncoding(
                Optional.of(new WireVersion(3)), Optional.of(Ba2Subtype.GNRL), OptionalLong.of(3)),
            smallSources,
            Optional.empty());
    BethesdaArchives.standard()
        .pack(
            withOptions(smallBase, PackOptions.Compression.LZ4_RAW, 4),
            OperationControl.standard());
    assertConcurrentParallelEquivalence(smallArchive, "sf-general-small", 4);

    // 2. Large 12 MiB entries: 4 workers exceed the ~32 MiB native ceiling (2 fit concurrently
    // while 2 contend) and coordinate cleanly across multiple waves.
    List<PackSource> largeSources = new ArrayList<>();
    for (int index = 0; index < 6; index++) {
      byte[] payload = fastCompressible(12 * 1024 * 1024, "sf-l-" + index + ":");
      largeSources.add(
          new PackSource.GeneratedEntry(
              "Data/Large" + index + ".bin",
              payload.length,
              () -> Channels.newChannel(new ByteArrayInputStream(payload))));
    }
    Path largeArchive = directory.resolve("starfield-general-large.ba2");
    PackRequest largeBase =
        PackRequest.standard(
            largeArchive,
            ArchiveFamily.STARFIELD_GENERAL_BA2,
            new ArchiveEncoding(
                Optional.of(new WireVersion(3)), Optional.of(Ba2Subtype.GNRL), OptionalLong.of(3)),
            largeSources,
            Optional.empty());
    BethesdaArchives.standard()
        .pack(
            withOptions(largeBase, PackOptions.Compression.LZ4_RAW, 1),
            OperationControl.standard());
    assertConcurrentParallelEquivalence(largeArchive, "sf-general-large", 4);
  }

  /**
   * Parallel Starfield DX10 DDS raw-LZ4 extraction decodes concurrently and matches sequential
   * extraction across both small textures and large multi-mip textures that contend for decode
   * capacity.
   */
  @Test
  void parallelStarfieldDdsRawLz4ExtractionMatchesSequential() throws Exception {
    // 1. Small parallel raw-LZ4 DDS textures (512x512 2-mip BC1 = 160 KiB each).
    List<PackSource> smallSources = new ArrayList<>();
    int smallPayload = (512 / 4) * (512 / 4) * 8 + (256 / 4) * (256 / 4) * 8;
    for (int index = 0; index < 24; index++) {
      byte[] dds = distinctBc1(512, 512, 2, smallPayload, index);
      smallSources.add(
          new PackSource.GeneratedEntry(
              "Textures/Small" + index + ".dds",
              dds.length,
              () -> Channels.newChannel(new ByteArrayInputStream(dds))));
    }
    Path smallArchive = directory.resolve("starfield-dds-small.ba2");
    PackRequest smallBase =
        PackRequest.standard(
            smallArchive,
            ArchiveFamily.STARFIELD_DDS_BA2,
            new ArchiveEncoding(
                Optional.of(new WireVersion(3)), Optional.of(Ba2Subtype.DX10), OptionalLong.of(3)),
            smallSources,
            Optional.of(DdsTarget.PC));
    BethesdaArchives.standard()
        .pack(
            withOptions(smallBase, PackOptions.Compression.LZ4_RAW, 4),
            OperationControl.standard());
    assertConcurrentParallelEquivalence(smallArchive, "sf-dds-small", 4);

    // 2. Large 4096x4096 2-mip BC1 textures (8 MiB + 2 MiB chunks): 5 workers contend on the
    // ~32 MiB native ceiling across multi-chunk DDS entries while up to 3 decode concurrently.
    List<PackSource> largeSources = new ArrayList<>();
    int largePayload = (4096 / 4) * (4096 / 4) * 8 + (2048 / 4) * (2048 / 4) * 8;
    for (int index = 0; index < 6; index++) {
      byte[] dds = distinctBc1(4096, 4096, 2, largePayload, index);
      largeSources.add(
          new PackSource.GeneratedEntry(
              "Textures/Large" + index + ".dds",
              dds.length,
              () -> Channels.newChannel(new ByteArrayInputStream(dds))));
    }
    Path largeArchive = directory.resolve("starfield-dds-large.ba2");
    PackRequest largeBase =
        PackRequest.standard(
            largeArchive,
            ArchiveFamily.STARFIELD_DDS_BA2,
            new ArchiveEncoding(
                Optional.of(new WireVersion(3)), Optional.of(Ba2Subtype.DX10), OptionalLong.of(3)),
            largeSources,
            Optional.of(DdsTarget.PC));
    BethesdaArchives.standard()
        .pack(
            withOptions(largeBase, PackOptions.Compression.LZ4_RAW, 1),
            OperationControl.standard());
    assertConcurrentParallelEquivalence(largeArchive, "sf-dds-large", 5);
  }

  /** Cancellation while a worker is active drains it and removes private staging before return. */
  @Test
  void cancellationDuringWorkerReadSettlesBeforeReturn() throws Exception {
    byte[] payload = new byte[64 * 1024 * 1024];
    Path input = Files.write(directory.resolve("large.bin"), payload);
    Path archive = directory.resolve("large.bsa");
    BethesdaArchives.standard()
        .pack(
            PackRequest.standard(
                archive,
                ArchiveFamily.TES3_BSA,
                ArchiveEncoding.tes3(),
                List.of(new PackSource.NamedFile("large.bin", input)),
                Optional.empty()),
            OperationControl.standard());
    Path destination = directory.resolve("cancelled-output");
    AtomicBoolean processing = new AtomicBoolean();
    AtomicBoolean sawActiveWorker = new AtomicBoolean();
    AtomicInteger processingProbes = new AtomicInteger();
    OperationControl control =
        new OperationControl(
            snapshot -> {
              if (snapshot.phase() == OperationPhase.PROCESSING) processing.set(true);
            },
            () -> {
              if (!processing.get() || processingProbes.incrementAndGet() == 1) return false;
              long deadline = System.nanoTime() + 5_000_000_000L;
              while (System.nanoTime() < deadline) {
                if (activeExtractWorker()) {
                  sawActiveWorker.set(true);
                  return true;
                }
                Thread.onSpinWait();
              }
              return true;
            });

    assertThrows(
        ArchiveCancelledException.class,
        () -> BethesdaArchives.standard().extract(request(archive, destination, 4), control));
    assertTrue(sawActiveWorker.get(), "cancellation must occur after worker admission");
    assertFalse(Files.exists(destination));
    assertTrue(
        Thread.getAllStackTraces().keySet().stream()
            .noneMatch(
                thread ->
                    thread.isAlive()
                        && thread.getName().startsWith("jbsa-extract-")
                        && thread.getName().contains("-worker-")),
        "the operation must join every worker before returning");
    try (var files = Files.list(directory)) {
      assertTrue(
          files.noneMatch(path -> path.getFileName().toString().startsWith(".jbsa-")),
          "failed extraction must clean private staging");
    }
  }

  /** Closed worker channels return handle credits while staged files await atomic publication. */
  @Test
  void stagesManyEntriesWithoutRetainingClosedHandleCredits() throws Exception {
    List<PackSource> sources = new ArrayList<>();
    for (int index = 0; index < 40; index++) {
      byte value = (byte) index;
      sources.add(
          new PackSource.GeneratedEntry(
              "Data/Entry" + index + ".bin",
              1,
              () -> Channels.newChannel(new ByteArrayInputStream(new byte[] {value}))));
    }
    Path archive = directory.resolve("forty.bsa");
    BethesdaArchives.standard()
        .pack(
            PackRequest.standard(
                archive, ArchiveFamily.TES3_BSA, ArchiveEncoding.tes3(), sources, Optional.empty()),
            OperationControl.standard());
    Path destination = directory.resolve("forty-output");
    BethesdaArchives.standard()
        .extract(request(archive, destination, 8), OperationControl.standard());
    // TES3 stores canonical lowercase names, so the extracted spelling is lowercase on every host.
    try (var files = Files.list(destination.resolve("data"))) {
      assertEquals(40, files.count());
    }
  }

  /** A failing observer stops ordered delivery and settles workers before extraction returns. */
  @Test
  void failingObserverStopsParallelExtractionBeforePublication() throws Exception {
    List<PackSource> sources = new ArrayList<>();
    for (int index = 0; index < 4; index++) {
      byte value = (byte) index;
      sources.add(
          new PackSource.GeneratedEntry(
              "Data/Entry" + index + ".bin",
              1,
              () -> Channels.newChannel(new ByteArrayInputStream(new byte[] {value}))));
    }
    Path archive = directory.resolve("observer.bsa");
    BethesdaArchives.standard()
        .pack(
            PackRequest.standard(
                archive, ArchiveFamily.TES3_BSA, ArchiveEncoding.tes3(), sources, Optional.empty()),
            OperationControl.standard());
    Path destination = directory.resolve("observer-output");
    AtomicInteger delivered = new AtomicInteger();
    OperationControl control =
        new OperationControl(
            snapshot -> {
              if (snapshot.phase() == OperationPhase.PROCESSING
                  && snapshot.metric() == ProgressMetric.ENTRIES
                  && snapshot.completed() == 1) {
                delivered.incrementAndGet();
                throw new IllegalStateException("observer fault");
              }
            },
            () -> false);
    ArchiveException failure =
        assertThrows(
            ArchiveException.class,
            () -> BethesdaArchives.standard().extract(request(archive, destination, 4), control));
    assertEquals(FailureKind.OBSERVER, failure.kind());
    assertEquals(1, delivered.get());
    assertFalse(Files.exists(destination));
    assertFalse(
        Thread.getAllStackTraces().keySet().stream()
            .anyMatch(
                thread ->
                    thread.isAlive()
                        && thread.getName().startsWith("jbsa-extract-")
                        && thread.getName().contains("-worker-")));
  }

  /** A blocked observer serializes later progress and delays ordered publication. */
  @Test
  void blockingObserverBackpressuresParallelExtraction() throws Exception {
    Path sourceFile = Files.write(directory.resolve("blocked.bin"), new byte[] {3});
    Path archive = directory.resolve("blocked.bsa");
    BethesdaArchives.standard()
        .pack(
            PackRequest.standard(
                archive,
                ArchiveFamily.TES3_BSA,
                ArchiveEncoding.tes3(),
                List.of(
                    new PackSource.NamedFile("Data/A.bin", sourceFile),
                    new PackSource.NamedFile("Data/B.bin", sourceFile)),
                Optional.empty()),
            OperationControl.standard());
    CountDownLatch observerEntered = new CountDownLatch(1);
    CountDownLatch releaseObserver = new CountDownLatch(1);
    AtomicInteger laterSnapshots = new AtomicInteger();
    AtomicReference<Throwable> failure = new AtomicReference<>();
    Path destination = directory.resolve("blocked-output");
    Thread caller =
        Thread.ofPlatform()
            .start(
                () -> {
                  try {
                    BethesdaArchives.standard()
                        .extract(
                            request(archive, destination, 2),
                            new OperationControl(
                                snapshot -> {
                                  if (snapshot.phase() == OperationPhase.PROCESSING
                                      && snapshot.metric() == ProgressMetric.ENTRIES
                                      && snapshot.completed() == 1) {
                                    observerEntered.countDown();
                                    try {
                                      if (!releaseObserver.await(5, TimeUnit.SECONDS))
                                        throw new IllegalStateException("observer not released");
                                    } catch (InterruptedException interrupted) {
                                      Thread.currentThread().interrupt();
                                      throw new IllegalStateException(interrupted);
                                    }
                                  } else if (observerEntered.getCount() == 0) {
                                    laterSnapshots.incrementAndGet();
                                  }
                                },
                                () -> false));
                  } catch (Throwable cause) {
                    failure.set(cause);
                  }
                });
    try {
      assertTrue(observerEntered.await(5, TimeUnit.SECONDS));
      assertEquals(0, laterSnapshots.get());
      assertFalse(Files.exists(destination));
    } finally {
      releaseObserver.countDown();
      caller.join(5000);
    }
    assertFalse(caller.isAlive());
    assertNull(failure.get());
    assertTrue(laterSnapshots.get() > 0);
    assertTrue(Files.exists(destination.resolve("data/a.bin")));
  }

  /**
   * A sparse selection extracts the same files, Artifacts, Validation Extent, progress, and
   * diagnostics whether one worker or several stage it.
   */
  @Test
  void sparseSelectionParallelMatchesSequentialOutcome() throws Exception {
    Path archive = storedArchive("sparse.bsa", 5);
    Path sequential = directory.resolve("sparse-sequential");
    Path parallel = directory.resolve("sparse-parallel");
    List<ProgressSnapshot> oneProgress = new ArrayList<>();
    List<ProgressSnapshot> fourProgress = new ArrayList<>();

    OperationReport one =
        BethesdaArchives.standard()
            .extract(
                request(archive, sequential, SPARSE, 1),
                new OperationControl(oneProgress::add, () -> false));
    OperationReport four =
        BethesdaArchives.standard()
            .extract(
                request(archive, parallel, SPARSE, 4),
                new OperationControl(fourProgress::add, () -> false));

    // Every extracted file reports its archive entry ordinal. The root and the shared parent
    // directory are created for the first selected entry, so they carry that entry's ordinal.
    Set<Artifact> expected = new java.util.HashSet<>();
    expected.add(new Artifact(Path.of(""), SPARSE.ordinals().getFirst(), ArtifactState.PUBLISHED));
    // TES3 orders entries by name hash, so each archive ordinal's name comes from the archive.
    for (EntryMetadata entry : BethesdaArchives.standard().inspect(archive).entries()) {
      // Archive names use backslash separators; extraction resolves them as path separators.
      String name = entry.displayName().replace('\\', '/');
      boolean selected = SPARSE.ordinals().contains(entry.ordinal());
      assertEquals(selected, Files.exists(sequential.resolve(name)), name);
      assertEquals(selected, Files.exists(parallel.resolve(name)), name);
      if (selected) {
        assertArrayEquals(
            Files.readAllBytes(sequential.resolve(name)),
            Files.readAllBytes(parallel.resolve(name)));
        expected.add(new Artifact(Path.of(name), entry.ordinal(), ArtifactState.PUBLISHED));
        expected.add(
            new Artifact(
                Path.of(name).getParent(), SPARSE.ordinals().getFirst(), ArtifactState.PUBLISHED));
      }
    }
    assertEquals(expected, Set.copyOf(relative(sequential, one.artifacts())));
    assertEquals(expected, Set.copyOf(relative(parallel, four.artifacts())));
    assertEquals(
        new ValidationExtent.Payloads(Set.of(1L, 3L, 4L)), one.assessment().orElseThrow().extent());
    assertEquals(one.assessment(), four.assessment());
    assertEquals(one.diagnostics(), four.diagnostics());
    assertEquals(oneProgress, fourProgress);
    assertEquals(relative(sequential, one.artifacts()), relative(parallel, four.artifacts()));
  }

  /**
   * A corrupt payload in a later selected entry fails at that entry's archive ordinal with the same
   * Primary Failure, Secondary Failures, Artifacts, and assessment in both strategies.
   */
  @Test
  void sparseSelectionParallelMatchesSequentialFailureLocation() throws Exception {
    Path archive = compressedArchive("sparse-corrupt.ba2", 5);
    corruptPayload(archive, 4);
    Path sequential = directory.resolve("corrupt-sequential");
    Path parallel = directory.resolve("corrupt-parallel");

    ArchiveException one =
        assertThrows(
            ArchiveException.class,
            () ->
                BethesdaArchives.standard()
                    .extract(request(archive, sequential, SPARSE, 1), OperationControl.standard()));
    ArchiveException four =
        assertThrows(
            ArchiveException.class,
            () ->
                BethesdaArchives.standard()
                    .extract(request(archive, parallel, SPARSE, 4), OperationControl.standard()));

    assertEquals(FailureKind.FORMAT, one.kind());
    assertEquals(OperationPhase.PROCESSING, one.primaryFailure().phase());
    assertEquals(OptionalLong.of(4), one.primaryFailure().ordinal());
    assertEquals(located(one.primaryFailure()), located(four.primaryFailure()));
    assertEquals(
        one.secondaryFailures().stream().map(ParallelExtractTest::located).toList(),
        four.secondaryFailures().stream().map(ParallelExtractTest::located).toList());
    assertEquals(one.diagnostics(), four.diagnostics());
    assertEquals(one.assessment(), four.assessment());
    assertEquals(relative(sequential, one.artifacts()), relative(parallel, four.artifacts()));
    assertFalse(Files.exists(sequential));
    assertFalse(Files.exists(parallel));
  }

  /**
   * Cancellation accepted on entering PROCESSING is located at the first selected entry's archive
   * ordinal in both strategies.
   */
  @Test
  void sparseSelectionParallelMatchesSequentialCancellationLocation() throws Exception {
    Path archive = storedArchive("sparse-cancel.bsa", 5);
    Path sequential = directory.resolve("cancel-sequential");
    Path parallel = directory.resolve("cancel-parallel");

    ArchiveException one =
        assertThrows(
            ArchiveCancelledException.class,
            () ->
                BethesdaArchives.standard()
                    .extract(request(archive, sequential, SPARSE, 1), cancelOnProcessing()));
    ArchiveException four =
        assertThrows(
            ArchiveCancelledException.class,
            () ->
                BethesdaArchives.standard()
                    .extract(request(archive, parallel, SPARSE, 4), cancelOnProcessing()));

    assertEquals(OperationPhase.PROCESSING, one.primaryFailure().phase());
    assertEquals(OptionalLong.of(1), one.primaryFailure().ordinal());
    assertEquals(located(one.primaryFailure()), located(four.primaryFailure()));
    assertEquals(relative(sequential, one.artifacts()), relative(parallel, four.artifacts()));
    assertFalse(Files.exists(sequential));
    assertFalse(Files.exists(parallel));
  }

  /**
   * Cancellation accepted while private workers stage the extraction is the operation's one Primary
   * Failure: it is retained exactly once, never again as its own Secondary Failure.
   */
  @Test
  void parallelExtractCancellationIsRetainedOnce() throws Exception {
    Path archive = storedArchive("cancel-once.bsa", 5);
    Path destination = directory.resolve("cancel-once");
    ArchiveException failure =
        assertThrows(
            ArchiveCancelledException.class,
            () ->
                BethesdaArchives.standard()
                    .extract(request(archive, destination, 4), cancelOnProcessing()));
    assertEquals(OperationPhase.PROCESSING, failure.primaryFailure().phase());
    assertEquals(List.of(), failure.secondaryFailures());
    assertFalse(Files.exists(destination));
  }

  /** Sparse archive ordinals whose selection positions (0, 1, 2) differ from them. */
  private static final EntrySelection.Ordinals SPARSE =
      new EntrySelection.Ordinals(List.of(1L, 3L, 4L));

  /** Packs a stored TES3 archive whose entry {@code i} is named Data/Entry{i}.bin. */
  private Path storedArchive(String name, int count) throws Exception {
    List<PackSource> sources = new ArrayList<>();
    for (int index = 0; index < count; index++) {
      byte value = (byte) index;
      sources.add(
          new PackSource.GeneratedEntry(
              "Data/Entry" + index + ".bin",
              1,
              () -> Channels.newChannel(new ByteArrayInputStream(new byte[] {value}))));
    }
    Path archive = directory.resolve(name);
    BethesdaArchives.standard()
        .pack(
            PackRequest.standard(
                archive, ArchiveFamily.TES3_BSA, ArchiveEncoding.tes3(), sources, Optional.empty()),
            OperationControl.standard());
    return archive;
  }

  /** Packs a zlib-compressed general BA2 whose entry {@code i} is named Data/Entry{i}.bin. */
  private Path compressedArchive(String name, int count) throws Exception {
    List<PackSource> sources = new ArrayList<>();
    for (int index = 0; index < count; index++) {
      byte[] payload =
          ("compressed-payload-" + index).repeat(256).getBytes(StandardCharsets.US_ASCII);
      sources.add(
          new PackSource.NamedFile(
              "Data/Entry" + index + ".bin",
              Files.write(directory.resolve(name + "-source-" + index + ".bin"), payload)));
    }
    Path archive = directory.resolve(name);
    PackRequest standard =
        PackRequest.standard(
            archive,
            ArchiveFamily.FO4_GENERAL_BA2,
            new ArchiveEncoding(
                Optional.of(new WireVersion(1)),
                Optional.of(Ba2Subtype.GNRL),
                OptionalLong.empty()),
            sources,
            Optional.empty());
    PackOptions zlib =
        new PackOptions(
            List.of(),
            PackOptions.Compression.ZLIB,
            false,
            new PackOptions.Splitting.UpToBytes(0),
            FlagSelection.AUTOMATIC,
            FlagSelection.AUTOMATIC);
    BethesdaArchives.standard()
        .pack(
            new PackRequest(
                standard.destination(),
                standard.family(),
                standard.encoding(),
                standard.compatibilityProfile(),
                standard.sources(),
                standard.targetPolicy(),
                standard.diagnosticPolicy(),
                standard.resourceLimits(),
                new WorkerSelection.UpTo(1),
                zlib,
                standard.ddsTarget()),
            OperationControl.standard());
    return archive;
  }

  /**
   * Zeroes one entry's packed zlib stream in place, so its header check fails when the payload is
   * decoded while the archive's structure stays valid for opening.
   */
  private static void corruptPayload(Path archive, long ordinal) throws Exception {
    EntryMetadata metadata =
        BethesdaArchives.standard().inspect(archive).entries().get(Math.toIntExact(ordinal));
    assertEquals(ordinal, metadata.ordinal());
    var general = (EntryMetadata.GeneralBa2) metadata.facts();
    assertTrue(general.packedSize() > 0, "the corrupted entry must be compressed");
    try (var channel =
        java.nio.channels.FileChannel.open(archive, java.nio.file.StandardOpenOption.WRITE)) {
      channel.write(
          java.nio.ByteBuffer.allocate(Math.toIntExact(general.packedSize())),
          general.payloadOffset());
    }
  }

  /** Cancels at the first PROCESSING snapshot, which only the coordinator thread delivers. */
  private static OperationControl cancelOnProcessing() {
    AtomicBoolean cancelled = new AtomicBoolean();
    return new OperationControl(
        snapshot -> {
          if (snapshot.phase() == OperationPhase.PROCESSING) cancelled.set(true);
        },
        cancelled::get);
  }

  /**
   * Reduces a failure to its observable location, dropping the cause because throwables compare by
   * identity.
   */
  private static List<Object> located(Failure failure) {
    return List.of(
        failure.kind(),
        failure.phase(),
        failure.ordinal(),
        failure.diagnosticIdentifier(),
        failure.location());
  }

  /** Re-roots Artifacts under their destination so two destinations can be compared. */
  private static List<Artifact> relative(Path destination, List<Artifact> artifacts) {
    Path root = destination.toAbsolutePath().normalize();
    return artifacts.stream()
        .map(
            artifact ->
                new Artifact(
                    root.relativize(artifact.path()), artifact.ordinal(), artifact.state()))
        .toList();
  }

  /** Detects a named platform worker inside its private stage or payload transfer. */
  private static boolean activeExtractWorker() {
    return Thread.getAllStackTraces().entrySet().stream()
        .anyMatch(
            entry ->
                entry.getKey().isAlive()
                    && entry.getKey().getName().startsWith("jbsa-extract-")
                    && entry.getKey().getName().contains("-worker-")
                    && java.util.Arrays.stream(entry.getValue())
                        .anyMatch(
                            frame ->
                                frame.getMethodName().equals("stageWorker")
                                    || frame.getMethodName().equals("copy")));
  }

  /** Selects a worker limit without changing the public extraction policies under test. */
  private static ExtractRequest request(Path source, Path destination, long workers) {
    return request(source, destination, EntrySelection.ALL, workers);
  }

  /** Selects entries and a worker limit without changing the other public extraction policies. */
  private static ExtractRequest request(
      Path source, Path destination, EntrySelection selection, long workers) {
    return new ExtractRequest(
        source,
        destination,
        selection,
        TargetPolicy.FAIL,
        DiagnosticPolicy.standard(),
        new WorkerSelection.UpTo(workers),
        OpenOptions.standard());
  }

  /** Applies explicit compression and worker count without changing other pack policies. */
  private static PackRequest withOptions(
      PackRequest base, PackOptions.Compression compression, long workers) {
    return new PackRequest(
        base.destination(),
        base.family(),
        base.encoding(),
        base.compatibilityProfile(),
        base.sources(),
        base.targetPolicy(),
        base.diagnosticPolicy(),
        base.resourceLimits(),
        new WorkerSelection.UpTo(workers),
        new PackOptions(
            List.of(),
            compression,
            false,
            new PackOptions.Splitting.UpToBytes(0),
            FlagSelection.AUTOMATIC,
            FlagSelection.AUTOMATIC),
        base.ddsTarget());
  }

  /**
   * Verifies that parallel extraction with {@code workers} produces identical bytes, Archive
   * Assessment, Validation Extent, Conformance Diagnostics, ProgressSnapshots, and Artifacts as
   * sequential extraction, while observing real concurrent decoding ({@code >= 2} workers inside
   * {@code OwnedArchive$Content.read}) on multi-core hosts.
   */
  private void assertConcurrentParallelEquivalence(Path archive, String label, int workers)
      throws Exception {
    Path sequential = directory.resolve(label + "-sequential");
    Path parallel = directory.resolve(label + "-parallel");
    List<ProgressSnapshot> oneProgress = new ArrayList<>();
    List<ProgressSnapshot> parallelProgress = new ArrayList<>();

    OperationReport one =
        BethesdaArchives.standard()
            .extract(
                request(archive, sequential, 1),
                new OperationControl(oneProgress::add, () -> false));

    AtomicInteger peakConcurrent = new AtomicInteger();
    AtomicBoolean sampling = new AtomicBoolean(true);
    Thread sampler =
        Thread.ofPlatform()
            .daemon(true)
            .start(
                () -> {
                  while (sampling.get()) {
                    int active = activeContentReaders();
                    peakConcurrent.accumulateAndGet(active, Math::max);
                    Thread.onSpinWait();
                  }
                });
    OperationReport multi;
    try {
      multi =
          BethesdaArchives.standard()
              .extract(
                  request(archive, parallel, workers),
                  new OperationControl(
                      snapshot -> {
                        parallelProgress.add(snapshot);
                        peakConcurrent.accumulateAndGet(activeContentReaders(), Math::max);
                      },
                      () -> false));
    } finally {
      sampling.set(false);
      sampler.join(5000);
    }

    List<EntryMetadata> entries = BethesdaArchives.standard().inspect(archive).entries();
    Set<Long> expectedOrdinals = new java.util.HashSet<>();
    for (EntryMetadata entry : entries) {
      expectedOrdinals.add(entry.ordinal());
      String relativeName = entry.displayName().replace('\\', '/');
      assertArrayEquals(
          Files.readAllBytes(sequential.resolve(relativeName)),
          Files.readAllBytes(parallel.resolve(relativeName)),
          relativeName);
    }
    assertEquals(
        new ValidationExtent.Payloads(expectedOrdinals), multi.assessment().orElseThrow().extent());
    assertEquals(one.assessment(), multi.assessment());
    assertEquals(one.diagnostics(), multi.diagnostics());
    assertEquals(oneProgress, parallelProgress);
    assertEquals(relative(sequential, one.artifacts()), relative(parallel, multi.artifacts()));
    if (Runtime.getRuntime().availableProcessors() >= 2) {
      assertTrue(
          peakConcurrent.get() >= 2,
          "expected >= 2 concurrent " + label + " decoders, observed " + peakConcurrent.get());
    }
  }

  /** Counts named extraction workers actively reading decoded content past admission. */
  private static int activeContentReaders() {
    int count = 0;
    for (var entry : Thread.getAllStackTraces().entrySet()) {
      Thread thread = entry.getKey();
      if (!thread.isAlive()
          || !thread.getName().startsWith("jbsa-extract-")
          || !thread.getName().contains("-worker-")) {
        continue;
      }
      for (StackTraceElement frame : entry.getValue()) {
        if (frame.getClassName().endsWith("OwnedArchive$Content")
            && frame.getMethodName().equals("read")) {
          count++;
          break;
        }
      }
    }
    return count;
  }

  /** Produces semi-compressible distinct bytes that exercise real zlib decoding work. */
  private static byte[] variedCompressible(int size, int seed) {
    byte[] data = new byte[size];
    var random = new java.util.SplittableRandom(138L + seed * 31L);
    byte[] phrase = new byte[512];
    int offset = 0;
    while (offset < size) {
      random.nextBytes(phrase);
      for (int repeat = 0; repeat < 4 && offset < size; repeat++) {
        int count = Math.min(phrase.length, size - offset);
        System.arraycopy(phrase, 0, data, offset, count);
        offset += count;
      }
    }
    return data;
  }

  /** Produces fast-compressing distinct bytes for raw-LZ4 and BSA-LZ4 tests. */
  private static byte[] fastCompressible(int size, String prefix) {
    byte[] pattern = prefix.getBytes(StandardCharsets.US_ASCII);
    byte[] data = new byte[size];
    for (int index = 0; index < size; index++) {
      data[index] = pattern[index % pattern.length];
    }
    return data;
  }

  /** Produces a distinct compressible BC1 DDS texture per {@code variant}. */
  private static byte[] distinctBc1(int width, int height, int mips, int payloadSize, int variant) {
    byte[] dds = DdsBa2PackTest.bc1(width, height, mips, payloadSize);
    byte salt = (byte) (variant * 17 + 1);
    for (int index = 128; index < dds.length; index++) {
      dds[index] = (byte) (dds[index] ^ salt);
    }
    return dds;
  }
}

package io.github.evildarkarchon.jbsa.internal.io;

import static org.junit.jupiter.api.Assertions.*;

import io.github.evildarkarchon.jbsa.*;
import io.github.evildarkarchon.jbsa.internal.codec.AdmittedCodec;
import io.github.evildarkarchon.jbsa.internal.codec.PayloadCodec;
import java.io.IOException;
import java.nio.ByteBuffer;
import java.nio.MappedByteBuffer;
import java.nio.channels.*;
import java.nio.charset.StandardCharsets;
import java.nio.file.Path;
import java.util.*;
import java.util.concurrent.*;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;
import org.junit.jupiter.api.Test;

/** Barrier-controlled lifetime evidence, without sleeps or format-parser claims. */
final class OwnedArchiveRaceTest {
  /**
   * Long timed wait used by immediate-wakeup tests so a missing {@code notifyAll()} cannot pass via
   * short poll timeouts.
   */
  private static final long IMMEDIATE_WAKEUP_WAIT_MILLIS = 10_000L;

  /** Tight join bound paired with {@link #IMMEDIATE_WAKEUP_WAIT_MILLIS}. */
  private static final long IMMEDIATE_WAKEUP_JOIN_MILLIS = 2_000L;

  /** A failed eager open retains owned-handle cleanup as structured secondary evidence. */
  @Test
  void indexFailureRetainsStructuredCleanup() throws Exception {
    ControlledChannel channel = new ControlledChannel();
    channel.failClose = true;
    IoContext context = IoContext.source(Path.of("synthetic.bin"), Operation.OPEN);
    ArchiveException failure =
        assertThrows(
            ArchiveException.class,
            () ->
                OwnedArchive.load(
                    new ArchiveInput(channel, context),
                    ResourceLimits.standard(),
                    context,
                    session -> {
                      throw context.failure(FailureKind.FORMAT, "test.invalid-index", null);
                    }));
    assertEquals(FailureKind.FORMAT, failure.kind());
    assertEquals(0, failure.getSuppressed().length);
    assertEquals(1, failure.secondaryFailures().size());
    assertEquals(OperationPhase.CLEANUP, failure.secondaryFailures().getFirst().phase());
    assertEquals(FailureKind.SOURCE, failure.secondaryFailures().getFirst().kind());
    assertTrue(failure.secondaryFailures().getFirst().cause().isPresent());
    assertEquals(1, channel.closes);
  }

  /** Cleanup failure cannot replace the required direct-interruption channel exception. */
  @Test
  void interruptionKeepsItsIdentityWhenSharedCloseFails() throws Exception {
    ControlledChannel channel = new ControlledChannel();
    channel.failClose = true;
    try (OpenArchive parent = open(channel)) {
      EntryContent child = parent.entry(0).openContent();
      try {
        Thread.currentThread().interrupt();
        ClosedByInterruptException failure =
            assertThrows(
                ClosedByInterruptException.class, () -> child.read(ByteBuffer.allocate(1)));
        assertEquals(1, failure.getSuppressed().length);
        assertFalse(child.isOpen());
      } finally {
        // This test simulates caller interruption; do not carry it into JUnit cleanup.
        Thread.interrupted();
      }
    }
  }

  /** Close wins over successful, short-EOF and failed provider completions of an admitted read. */
  @org.junit.jupiter.params.ParameterizedTest
  @org.junit.jupiter.params.provider.ValueSource(ints = {0, 1, 2})
  void parentCloseWinsAnInFlightReadAndClosesInputExactlyOnce(int completion) throws Exception {
    ControlledChannel channel = new ControlledChannel();
    channel.block = true;
    channel.completion = completion;
    try (OpenArchive parent = open(channel)) {
      EntryContent child = parent.entry(0).openContent();
      assertEquals(0, channel.reads, "index and child creation must be payload-lazy");
      AtomicReference<Throwable> failure = new AtomicReference<>();
      ByteBuffer destination = ByteBuffer.allocate(1);
      Thread reader =
          new Thread(
              () -> {
                try {
                  child.read(destination);
                } catch (Throwable cause) {
                  failure.set(cause);
                }
              });
      reader.start();
      try {
        assertTrue(channel.entered.await(5, TimeUnit.SECONDS));
        parent.close();
        parent.close();
      } finally {
        channel.release.countDown();
      }
      reader.join(5000);
      assertFalse(reader.isAlive());
      assertInstanceOf(AsynchronousCloseException.class, failure.get());
      assertEquals(0, destination.position(), "close winning a stored read must not advance dst");
      assertThrows(ClosedChannelException.class, () -> child.read(ByteBuffer.allocate(1)));
      assertEquals(1, channel.closes);
      assertFalse(child.isOpen());
    }
  }

  /**
   * Parent close unblocks and wins over in-flight streaming, raw-LZ4, and DDS chunk reads without
   * deadlocking on synchronized codec decoders or throwing NullPointerException on nulled state.
   */
  @org.junit.jupiter.params.ParameterizedTest
  @org.junit.jupiter.params.provider.ValueSource(ints = {0, 1, 2})
  void parentCloseWinsInFlightStreamingRawAndDdsReads(int completion) throws Exception {
    byte[] zlibBytes =
        OwnedArchiveTest.deflate("hello".getBytes(java.nio.charset.StandardCharsets.US_ASCII));
    byte[] rawBytes = HexFormat.of().parseHex("5068656c6c6f");
    byte[] storedBytes = {41, 42};
    byte[] ddsHeader = {68, 68, 83, 32};

    // 1. StreamingSpan (ZLIB)
    assertParentCloseWinsMode(
        zlibBytes,
        completion,
        false,
        false,
        session -> {
          session.declareEntries(1);
          session.add(
              OwnedArchiveTest.syntheticMeta(0, "zlib.bin", 5, zlibBytes.length),
              0,
              zlibBytes.length,
              PayloadCodec.ZLIB);
        });

    // 2. RawLz4Span
    assertParentCloseWinsMode(
        rawBytes,
        completion,
        false,
        false,
        session -> {
          session.declareEntries(1);
          session.add(
              OwnedArchiveTest.syntheticMeta(0, "raw.bin", 5, rawBytes.length),
              0,
              rawBytes.length,
              PayloadCodec.LZ4_RAW);
        });

    // 3. DdsCursor with a packed ZLIB chunk
    assertParentCloseWinsMode(
        zlibBytes,
        completion,
        true,
        false,
        session -> {
          session.declareEntries(1);
          session.addDds(
              OwnedArchiveTest.syntheticMeta(
                  0, "zlib.dds", ddsHeader.length + 5L, zlibBytes.length),
              ddsHeader,
              List.of(new EntryMetadata.DdsChunk(0, zlibBytes.length, 5, 0, 0, 0)),
              PayloadCodec.ZLIB);
        });

    // 4. DdsCursor with a packed raw-LZ4 chunk
    assertParentCloseWinsMode(
        rawBytes,
        completion,
        true,
        false,
        session -> {
          session.declareEntries(1);
          session.addDds(
              OwnedArchiveTest.syntheticMeta(0, "raw.dds", ddsHeader.length + 5L, rawBytes.length),
              ddsHeader,
              List.of(new EntryMetadata.DdsChunk(0, rawBytes.length, 5, 0, 0, 0)),
              PayloadCodec.LZ4_RAW);
        });

    // 5. DdsCursor with two stored chunks (chunk 0 completes just as parent closes)
    assertParentCloseWinsMode(
        storedBytes,
        completion,
        true,
        false,
        session -> {
          session.declareEntries(1);
          session.addDds(
              OwnedArchiveTest.syntheticMeta(
                  0, "stored.dds", ddsHeader.length + 2L, storedBytes.length),
              ddsHeader,
              List.of(
                  new EntryMetadata.DdsChunk(0, 0, 1, 0, 0, 0),
                  new EntryMetadata.DdsChunk(1, 0, 1, 0, 0, 0)),
              PayloadCodec.ZLIB);
        });
  }

  /** Drives one mode into a blocked channel read, closes the parent archive, and checks races. */
  private static void assertParentCloseWinsMode(
      byte[] payload,
      int completion,
      boolean drainDdsHeader,
      boolean waitable,
      IndexPopulator populator)
      throws Exception {
    ControlledChannel channel = new ControlledChannel(payload);
    channel.block = true;
    channel.completion = completion;
    OwnedArchive parent = open(channel, populator);
    try {
      EntryContent child =
          waitable ? parent.openContent(0, () -> {}) : parent.entry(0).openContent();
      if (drainDdsHeader) {
        assertEquals(4, child.read(ByteBuffer.allocate(4)));
      }
      assertEquals(0, channel.reads, "index, child creation, and DDS header must not read chunks");
      AtomicReference<Throwable> failure = new AtomicReference<>();
      Thread reader =
          new Thread(
              () -> {
                try {
                  // Read enough to complete a chunk or hit EOF if completion == 0 succeeds.
                  while (child.read(ByteBuffer.allocate(16)) >= 0) {}
                } catch (Throwable cause) {
                  failure.set(cause);
                }
              });
      reader.start();
      try {
        assertTrue(channel.entered.await(5, TimeUnit.SECONDS));
        AtomicReference<Throwable> closeFailure = new AtomicReference<>();
        Thread closer =
            new Thread(
                () -> {
                  try {
                    parent.close();
                    parent.close();
                  } catch (Throwable cause) {
                    closeFailure.set(cause);
                  }
                });
        closer.start();
        // Parent close must unblock the channel read itself rather than waiting on a decoder lock.
        closer.join(3000);
        assertFalse(closer.isAlive(), "parent.close() deadlocked behind an in-flight decoder read");
        assertNull(closeFailure.get());
      } finally {
        channel.release.countDown();
      }
      reader.join(5000);
      assertFalse(reader.isAlive());
      assertInstanceOf(AsynchronousCloseException.class, failure.get());
      assertThrows(ClosedChannelException.class, () -> child.read(ByteBuffer.allocate(1)));
      assertEquals(1, channel.closes);
      assertFalse(child.isOpen());
    } finally {
      parent.close();
    }
  }

  /**
   * A late short payload closes only the affected child and cannot revoke earlier returned bytes.
   */
  @Test
  void lateEofDoesNotInvalidateParentOrSibling() throws Exception {
    ControlledChannel channel = new ControlledChannel();
    channel.truncate = true;
    try (OpenArchive parent = open(channel)) {
      EntryContent child = parent.entry(0).openContent();
      ByteBuffer first = ByteBuffer.allocate(1);
      assertEquals(1, child.read(first));
      assertEquals(41, first.get(0));
      ArchiveException failure =
          assertThrows(ArchiveException.class, () -> child.read(ByteBuffer.allocate(1)));
      assertEquals(FailureKind.FORMAT, failure.kind());
      assertEquals(Operation.READ_CONTENT, failure.diagnostics().getFirst().operation());
      ArchiveAssessment latest = failure.assessment().orElseThrow();
      assertEquals(ArchiveDisposition.REJECTED, latest.disposition());
      assertEquals(new ValidationExtent.Payloads(Set.of(0L)), latest.extent());
      assertEquals(ArchiveDisposition.CONFORMING, parent.inspection().assessment().disposition());
      assertEquals(new ValidationExtent.Structure(), parent.inspection().assessment().extent());
      assertFalse(child.isOpen());
      assertTrue(child.assessment().isEmpty());
      try (EntryContent sibling = parent.entry(0).openContent()) {
        assertEquals(1, sibling.read(ByteBuffer.allocate(1)));
      }
      assertEquals(0, channel.closes);
    }
  }

  /** Concurrent admission either fails closed or returns a child invalidated by completed close. */
  @Test
  void openingAndClosingShareOneLinearizationPoint() throws Exception {
    for (int iteration = 0; iteration < 50; iteration++) {
      ControlledChannel channel = new ControlledChannel();
      try (OpenArchive parent = open(channel)) {
        ArchiveEntry entry = parent.entry(0);
        CyclicBarrier start = new CyclicBarrier(2);
        AtomicReference<EntryContent> child = new AtomicReference<>();
        AtomicReference<Throwable> failure = new AtomicReference<>();
        Thread opener =
            new Thread(
                () -> {
                  try {
                    start.await(5, TimeUnit.SECONDS);
                    child.set(entry.openContent());
                  } catch (Throwable cause) {
                    failure.set(cause);
                  }
                });
        opener.start();
        start.await(5, TimeUnit.SECONDS);
        parent.close();
        opener.join(5000);
        assertFalse(opener.isAlive());
        if (failure.get() != null) assertInstanceOf(ClosedChannelException.class, failure.get());
        else assertFalse(child.get().isOpen());
        assertEquals(1, channel.closes);
      }
    }
  }

  /**
   * Concurrent waitable admission (including raw-LZ4 dispatch validation and codec admission) and
   * parent close share one linearization point under {@code lifetime}.
   */
  @Test
  void waitableOpeningAndClosingShareOneLinearizationPoint() throws Exception {
    byte[] rawBytes = HexFormat.of().parseHex("5068656c6c6f");
    for (int iteration = 0; iteration < 50; iteration++) {
      ControlledChannel channel = new ControlledChannel(rawBytes);
      OwnedArchive parent =
          open(
              channel,
              session -> {
                session.declareEntries(1);
                session.add(
                    OwnedArchiveTest.syntheticMeta(0, "raw.bin", 5, rawBytes.length),
                    0,
                    rawBytes.length,
                    PayloadCodec.LZ4_RAW);
              });
      try {
        CyclicBarrier start = new CyclicBarrier(2);
        AtomicReference<EntryContent> child = new AtomicReference<>();
        AtomicReference<Throwable> failure = new AtomicReference<>();
        Thread opener =
            new Thread(
                () -> {
                  try {
                    start.await(5, TimeUnit.SECONDS);
                    child.set(parent.openContent(0, () -> {}));
                  } catch (Throwable cause) {
                    failure.set(cause);
                  }
                });
        opener.start();
        start.await(5, TimeUnit.SECONDS);
        parent.close();
        opener.join(5000);
        assertFalse(opener.isAlive());
        if (failure.get() != null) assertInstanceOf(ClosedChannelException.class, failure.get());
        else assertFalse(child.get().isOpen());
        assertEquals(1, channel.closes);
      } finally {
        parent.close();
      }
    }
  }

  /**
   * Waitable {@link OwnedArchive#openContent(long,
   * io.github.evildarkarchon.jbsa.internal.codec.Checkpoint)} parks while a sibling holds the
   * archive's decode capacity and wakes immediately when that sibling closes.
   */
  @Test
  void creditWaitWakesImmediatelyOnChildClose() throws Exception {
    byte[] plain = "hello".getBytes(StandardCharsets.US_ASCII);
    byte[] packed = OwnedArchiveTest.deflate(plain);
    ControlledChannel channel = new ControlledChannel(packed);
    IoContext context = IoContext.source(Path.of("zlib-wait.bin"), Operation.OPEN);
    // Native ceiling admits one ZLIB decoder (65,536 bytes) and forces the second to wait.
    ResourceBudget budget =
        new ResourceBudget(ResourceLimits.standard(), context, 256 * 1024, 100_000, 1);
    try (OwnedArchive archive =
        openWithBudget(
            channel,
            context,
            budget,
            IMMEDIATE_WAKEUP_WAIT_MILLIS,
            session -> {
              session.declareEntries(2);
              session.add(
                  OwnedArchiveTest.syntheticMeta(0, "a.bin", plain.length, packed.length),
                  0,
                  packed.length,
                  PayloadCodec.ZLIB);
              session.add(
                  OwnedArchiveTest.syntheticMeta(1, "b.bin", plain.length, packed.length),
                  0,
                  packed.length,
                  PayloadCodec.ZLIB);
            })) {
      EntryContent first = archive.openContent(0, () -> {});
      CountDownLatch checkpointEntered = new CountDownLatch(1);
      AtomicReference<EntryContent> second = new AtomicReference<>();
      AtomicReference<Throwable> failure = new AtomicReference<>();
      Thread waiter =
          new Thread(
              () -> {
                try {
                  second.set(archive.openContent(1, checkpointEntered::countDown));
                } catch (Throwable cause) {
                  failure.set(cause);
                }
              });
      waiter.start();
      try {
        assertTrue(checkpointEntered.await(5, TimeUnit.SECONDS));
        awaitTimedWaiting(waiter);
        assertNull(second.get());
        assertNull(failure.get());
        first.close();
        waiter.join(IMMEDIATE_WAKEUP_JOIN_MILLIS);
        assertFalse(waiter.isAlive(), "Content.close() must notify parked waiters immediately");
        assertNull(failure.get());
        try (EntryContent opened = second.get()) {
          assertNotNull(opened);
          assertArrayEquals(plain, readAll(opened));
          assertEquals(
              new ValidationExtent.Payloads(Set.of(1L)),
              opened.assessment().orElseThrow().extent());
        }
      } finally {
        first.close();
        waiter.join(5000);
      }
    }
  }

  /**
   * Raw-LZ4 cursors opened via the waitable seam borrow their pre-reserved decode lease and release
   * it immediately after decoding their last raw block, waking parked waiters while the completed
   * cursor remains open (both single-span and multi-chunk DDS).
   */
  @Test
  void rawLz4WaiterWakesEarlyWhenSiblingsLastRawBlockDecodes() throws Exception {
    byte[] rawHello = HexFormat.of().parseHex("5068656c6c6f");
    byte[] storedTail = "ok".getBytes(StandardCharsets.US_ASCII);
    byte[] backing = new byte[rawHello.length + storedTail.length];
    System.arraycopy(rawHello, 0, backing, 0, rawHello.length);
    System.arraycopy(storedTail, 0, backing, rawHello.length, storedTail.length);
    byte[] ddsHeader = {68, 68, 83, 32};

    // 1. Single-span raw-LZ4: 2 entries (1024 index) + 2 cursor leases (1034) + 1 decode lease
    // (<= 4123) <= 7000, while 2 concurrent decode leases (>= 8192) exceed 7000 on both providers.
    IoContext spanContext = IoContext.source(Path.of("raw-span-wait.bin"), Operation.OPEN);
    ResourceBudget spanBudget =
        new ResourceBudget(ResourceLimits.standard(), spanContext, 7000, 1024, 1);
    try (OwnedArchive archive =
        openWithBudget(
            new ControlledChannel(backing),
            spanContext,
            spanBudget,
            IMMEDIATE_WAKEUP_WAIT_MILLIS,
            session -> {
              session.declareEntries(2);
              session.add(
                  OwnedArchiveTest.syntheticMeta(0, "a.bin", 5, rawHello.length),
                  0,
                  rawHello.length,
                  PayloadCodec.LZ4_RAW);
              session.add(
                  OwnedArchiveTest.syntheticMeta(1, "b.bin", 5, rawHello.length),
                  0,
                  rawHello.length,
                  PayloadCodec.LZ4_RAW);
            })) {
      EntryContent first = archive.openContent(0, () -> {});
      CountDownLatch checkpointEntered = new CountDownLatch(1);
      AtomicReference<EntryContent> second = new AtomicReference<>();
      AtomicReference<Throwable> failure = new AtomicReference<>();
      Thread waiter =
          new Thread(
              () -> {
                try {
                  second.set(archive.openContent(1, checkpointEntered::countDown));
                } catch (Throwable cause) {
                  failure.set(cause);
                }
              });
      waiter.start();
      try {
        assertTrue(checkpointEntered.await(5, TimeUnit.SECONDS));
        awaitTimedWaiting(waiter);

        // Reading 1 byte decodes the sole raw block and releases the raw-decode lease early while
        // cursor 0 remains open holding its cursor lease and remaining decoded bytes.
        ByteBuffer oneByte = ByteBuffer.allocate(1);
        assertEquals(1, first.read(oneByte));
        assertEquals('h', oneByte.get(0));

        waiter.join(IMMEDIATE_WAKEUP_JOIN_MILLIS);
        assertFalse(
            waiter.isAlive(),
            "RawLz4Span early decode-lease release must notify parked waiters immediately");
        assertNull(failure.get());
        assertTrue(first.isOpen(), "sibling must stay open after releasing its raw-decode lease");
        try (EntryContent opened = second.get()) {
          assertNotNull(opened);
          assertArrayEquals("hello".getBytes(StandardCharsets.US_ASCII), readAll(opened));
        }
        assertArrayEquals("ello".getBytes(StandardCharsets.US_ASCII), readAll(first));
      } finally {
        first.close();
        waiter.join(5000);
      }
    }

    // 2. Multi-chunk raw-LZ4 DDS (2 packed chunks + 1 trailing stored chunk): raw-decode lease
    // must stay held across chunk 0 and release only once chunk 1 (the last packed chunk) decodes.
    IoContext ddsContext = IoContext.source(Path.of("raw-dds-wait.bin"), Operation.OPEN);
    ResourceBudget ddsBudget =
        new ResourceBudget(ResourceLimits.standard(), ddsContext, 7000, 1024, 1);
    List<EntryMetadata.DdsChunk> chunks =
        List.of(
            new EntryMetadata.DdsChunk(0, rawHello.length, 5, 0, 0, 0),
            new EntryMetadata.DdsChunk(0, rawHello.length, 5, 1, 1, 0),
            new EntryMetadata.DdsChunk(rawHello.length, 0, storedTail.length, 2, 2, 0));
    long ddsDecoded = ddsHeader.length + 5L + 5L + storedTail.length;
    try (OwnedArchive archive =
        openWithBudget(
            new ControlledChannel(backing),
            ddsContext,
            ddsBudget,
            IMMEDIATE_WAKEUP_WAIT_MILLIS,
            session -> {
              session.declareEntries(2);
              session.addDds(
                  OwnedArchiveTest.syntheticMeta(
                      0, "a.dds", ddsDecoded, rawHello.length * 2L + storedTail.length),
                  ddsHeader,
                  chunks,
                  PayloadCodec.LZ4_RAW);
              session.addDds(
                  OwnedArchiveTest.syntheticMeta(
                      1, "b.dds", ddsDecoded, rawHello.length * 2L + storedTail.length),
                  ddsHeader,
                  chunks,
                  PayloadCodec.LZ4_RAW);
            })) {
      EntryContent first = archive.openContent(0, () -> {});
      AtomicInteger waiterChecks = new AtomicInteger();
      CountDownLatch checkpointEntered = new CountDownLatch(1);
      AtomicReference<EntryContent> second = new AtomicReference<>();
      AtomicReference<Throwable> failure = new AtomicReference<>();
      Thread waiter =
          new Thread(
              () -> {
                try {
                  second.set(
                      archive.openContent(
                          1,
                          () -> {
                            waiterChecks.incrementAndGet();
                            checkpointEntered.countDown();
                          }));
                } catch (Throwable cause) {
                  failure.set(cause);
                }
              });
      waiter.start();
      try {
        assertTrue(checkpointEntered.await(5, TimeUnit.SECONDS));
        awaitTimedWaiting(waiter);

        // Drain header (4 bytes) and first packed chunk (5 bytes): raw-decode lease (>= 4096 heap)
        // must remain held so neither the budget nor the parked waiter is released yet.
        ByteBuffer headerAndChunk0 = ByteBuffer.allocate(9);
        while (headerAndChunk0.hasRemaining()) {
          assertTrue(first.read(headerAndChunk0) > 0);
        }
        assertArrayEquals("DDS hello".getBytes(StandardCharsets.US_ASCII), headerAndChunk0.array());
        assertThrows(
            ArchiveException.class,
            () -> {
              try (ResourceBudget.Lease probe = ddsBudget.reserve(2000, 0, 0, 0)) {
                fail("raw-decode lease was released before the last packed chunk: " + probe);
              }
            });
        assertEquals(1, waiterChecks.get(), "chunk 0 must not wake the parked waiter");
        assertEquals(Thread.State.TIMED_WAITING, waiter.getState());
        assertNull(second.get());

        // Reading 1 byte of chunk 1 decodes the last packed chunk and wakes the waiter early while
        // chunk 1's remaining bytes and chunk 2 (stored) are still unread on cursor 0.
        ByteBuffer chunk1FirstByte = ByteBuffer.allocate(1);
        assertEquals(1, first.read(chunk1FirstByte));
        assertEquals('h', chunk1FirstByte.get(0));

        waiter.join(IMMEDIATE_WAKEUP_JOIN_MILLIS);
        assertFalse(
            waiter.isAlive(),
            "DdsCursor early decode-lease release must notify parked waiters immediately");
        assertNull(failure.get());
        assertTrue(first.isOpen());
        try (EntryContent opened = second.get()) {
          assertNotNull(opened);
          assertArrayEquals(
              "DDS hellohellook".getBytes(StandardCharsets.US_ASCII), readAll(opened));
        }
        assertArrayEquals("ellook".getBytes(StandardCharsets.US_ASCII), readAll(first));
      } finally {
        first.close();
        waiter.join(5000);
      }
    }
  }

  /**
   * Cooperative Cancellation ({@link WorkerStopped} and {@link OperationStopped}) is observed
   * promptly during a resource-credit wait with {@code OwnedArchive}'s lifetime monitor released
   * before invoking the checkpoint, and propagates unchanged without invalidating active siblings.
   */
  @Test
  void cooperativeCancellationDuringCreditWaitPropagatesStopSignalOutsideLifetime()
      throws Exception {
    byte[] plain = "hello".getBytes(StandardCharsets.US_ASCII);
    byte[] packed = OwnedArchiveTest.deflate(plain);
    for (boolean workerStop : new boolean[] {true, false}) {
      ControlledChannel channel = new ControlledChannel(packed);
      IoContext context = IoContext.source(Path.of("cancel-wait.bin"), Operation.OPEN);
      ResourceBudget budget =
          new ResourceBudget(ResourceLimits.standard(), context, 256 * 1024, 100_000, 1);
      try (OwnedArchive archive =
          openWithBudget(
              channel,
              context,
              budget,
              session -> {
                session.declareEntries(2);
                session.add(
                    OwnedArchiveTest.syntheticMeta(0, "a.bin", plain.length, packed.length),
                    0,
                    packed.length,
                    PayloadCodec.ZLIB);
                session.add(
                    OwnedArchiveTest.syntheticMeta(1, "b.bin", plain.length, packed.length),
                    0,
                    packed.length,
                    PayloadCodec.ZLIB);
              })) {
        EntryContent first = archive.openContent(0, () -> {});
        AtomicBoolean cancelled = new AtomicBoolean();
        CountDownLatch firstCheck = new CountDownLatch(1);
        CountDownLatch cancelCheckEntered = new CountDownLatch(1);
        CountDownLatch releaseCancelCheck = new CountDownLatch(1);
        StopSignal expectedStop = workerStop ? new WorkerStopped() : new OperationStopped();
        AtomicReference<Throwable> failure = new AtomicReference<>();
        Thread waiter =
            new Thread(
                () -> {
                  try {
                    archive.openContent(
                        1,
                        () -> {
                          firstCheck.countDown();
                          if (cancelled.get()) {
                            cancelCheckEntered.countDown();
                            try {
                              if (!releaseCancelCheck.await(5, TimeUnit.SECONDS)) {
                                throw new AssertionError("cancel check barrier timeout");
                              }
                            } catch (InterruptedException interrupted) {
                              Thread.currentThread().interrupt();
                              throw new AssertionError(interrupted);
                            }
                            throw expectedStop;
                          }
                        });
                  } catch (Throwable cause) {
                    failure.set(cause);
                  }
                });
        waiter.start();
        try {
          assertTrue(firstCheck.await(5, TimeUnit.SECONDS));
          awaitTimedWaiting(waiter);
          cancelled.set(true);
          assertTrue(
              cancelCheckEntered.await(5, TimeUnit.SECONDS),
              "credit wait must poll checkpoint promptly");
          // While the waiter is paused inside checkpoint.check(), first.isOpen() acquires
          // OwnedArchive's lifetime monitor — succeeding proves checkpoint.check() released it.
          assertTrue(first.isOpen(), "checkpoint.check() must not hold OwnedArchive lifetime");
          releaseCancelCheck.countDown();
          waiter.join(5000);
          assertFalse(waiter.isAlive());
          assertSame(expectedStop, failure.get());
          assertEquals(0, channel.closes);
          assertArrayEquals(plain, readAll(first));
        } finally {
          releaseCancelCheck.countDown();
          first.close();
          waiter.join(5000);
        }
      }
    }
  }

  /**
   * Closing the parent {@link OwnedArchive} wakes a parked credit waiter immediately with {@link
   * ClosedChannelException}, even when closing the underlying input throws an {@link IOException}.
   */
  @org.junit.jupiter.params.ParameterizedTest
  @org.junit.jupiter.params.provider.ValueSource(booleans = {false, true})
  void parentCloseWakesParkedWaiterWithClosedChannelException(boolean failClose) throws Exception {
    byte[] plain = "hello".getBytes(StandardCharsets.US_ASCII);
    byte[] packed = OwnedArchiveTest.deflate(plain);
    ControlledChannel channel = new ControlledChannel(packed);
    channel.failClose = failClose;
    IoContext context = IoContext.source(Path.of("close-wait.bin"), Operation.OPEN);
    ResourceBudget budget =
        new ResourceBudget(ResourceLimits.standard(), context, 256 * 1024, 100_000, 1);
    OwnedArchive archive =
        openWithBudget(
            channel,
            context,
            budget,
            IMMEDIATE_WAKEUP_WAIT_MILLIS,
            session -> {
              session.declareEntries(2);
              session.add(
                  OwnedArchiveTest.syntheticMeta(0, "a.bin", plain.length, packed.length),
                  0,
                  packed.length,
                  PayloadCodec.ZLIB);
              session.add(
                  OwnedArchiveTest.syntheticMeta(1, "b.bin", plain.length, packed.length),
                  0,
                  packed.length,
                  PayloadCodec.ZLIB);
            });
    EntryContent first = archive.openContent(0, () -> {});
    CountDownLatch checkpointEntered = new CountDownLatch(1);
    AtomicReference<Throwable> waiterFailure = new AtomicReference<>();
    Thread waiter =
        new Thread(
            () -> {
              try {
                archive.openContent(1, checkpointEntered::countDown);
              } catch (Throwable cause) {
                waiterFailure.set(cause);
              }
            });
    waiter.start();
    try {
      assertTrue(checkpointEntered.await(5, TimeUnit.SECONDS));
      awaitTimedWaiting(waiter);
      if (failClose) {
        assertThrows(IOException.class, archive::close);
      } else {
        archive.close();
      }
      waiter.join(IMMEDIATE_WAKEUP_JOIN_MILLIS);
      assertFalse(waiter.isAlive(), "OwnedArchive.close() must notify parked waiters immediately");
      assertInstanceOf(ClosedChannelException.class, waiterFailure.get());
      assertFalse(first.isOpen());
      assertEquals(1, channel.closes);
    } finally {
      try {
        archive.close();
      } catch (IOException ignored) {
        // Already closed and verified above when failClose is true.
      }
      waiter.join(5000);
    }
  }

  /**
   * Interrupting a thread parked in a credit wait restores its interrupt flag and throws {@link
   * ClosedByInterruptException} without closing the shared {@link OwnedArchive} or invalidating
   * active sibling cursors.
   */
  @Test
  void waitInterruptionRestoresFlagWithoutClosingArchiveOrSiblings() throws Exception {
    byte[] plain = "hello".getBytes(StandardCharsets.US_ASCII);
    byte[] packed = OwnedArchiveTest.deflate(plain);
    ControlledChannel channel = new ControlledChannel(packed);
    IoContext context = IoContext.source(Path.of("interrupt-wait.bin"), Operation.OPEN);
    ResourceBudget budget =
        new ResourceBudget(ResourceLimits.standard(), context, 256 * 1024, 100_000, 1);
    try (OwnedArchive archive =
        openWithBudget(
            channel,
            context,
            budget,
            session -> {
              session.declareEntries(2);
              session.add(
                  OwnedArchiveTest.syntheticMeta(0, "a.bin", plain.length, packed.length),
                  0,
                  packed.length,
                  PayloadCodec.ZLIB);
              session.add(
                  OwnedArchiveTest.syntheticMeta(1, "b.bin", plain.length, packed.length),
                  0,
                  packed.length,
                  PayloadCodec.ZLIB);
            })) {
      EntryContent first = archive.openContent(0, () -> {});
      CountDownLatch checkpointEntered = new CountDownLatch(1);
      AtomicReference<Throwable> waiterFailure = new AtomicReference<>();
      AtomicBoolean interruptFlagPreserved = new AtomicBoolean();
      Thread waiter =
          new Thread(
              () -> {
                try {
                  archive.openContent(1, checkpointEntered::countDown);
                } catch (Throwable cause) {
                  waiterFailure.set(cause);
                  interruptFlagPreserved.set(Thread.currentThread().isInterrupted());
                }
              });
      waiter.start();
      try {
        assertTrue(checkpointEntered.await(5, TimeUnit.SECONDS));
        awaitTimedWaiting(waiter);
        waiter.interrupt();
        waiter.join(5000);
        assertFalse(waiter.isAlive());
        assertInstanceOf(ClosedByInterruptException.class, waiterFailure.get());
        assertTrue(interruptFlagPreserved.get(), "wait interruption must restore interrupt flag");
        assertEquals(0, channel.closes, "wait interruption must not close shared OwnedArchive");
        assertTrue(first.isOpen(), "active sibling cursor must remain valid");
        assertArrayEquals(plain, readAll(first));
        assertEquals(
            new ValidationExtent.Payloads(Set.of(0L)), first.assessment().orElseThrow().extent());
      } finally {
        first.close();
        waiter.join(5000);
      }
      // After sibling closes, the shared archive remains healthy for later entries.
      try (EntryContent next = archive.openContent(1, () -> {})) {
        assertArrayEquals(plain, readAll(next));
      }
    }
  }

  /**
   * Parent close racing an in-flight waitable raw-LZ4 decode (borrowing its pre-reserved decode
   * lease) unblocks cleanly with {@link AsynchronousCloseException} without throwing {@link
   * NullPointerException} on nulled lease state.
   */
  @org.junit.jupiter.params.ParameterizedTest
  @org.junit.jupiter.params.provider.ValueSource(ints = {0, 1, 2})
  void parentCloseWinsInFlightWaitableRawLz4Reads(int completion) throws Exception {
    byte[] rawBytes = HexFormat.of().parseHex("5068656c6c6f");
    byte[] ddsHeader = {68, 68, 83, 32};

    assertParentCloseWinsMode(
        rawBytes,
        completion,
        false,
        true,
        session -> {
          session.declareEntries(1);
          session.add(
              OwnedArchiveTest.syntheticMeta(0, "raw.bin", 5, rawBytes.length),
              0,
              rawBytes.length,
              PayloadCodec.LZ4_RAW);
        });

    assertParentCloseWinsMode(
        rawBytes,
        completion,
        true,
        true,
        session -> {
          session.declareEntries(1);
          session.addDds(
              OwnedArchiveTest.syntheticMeta(0, "raw.dds", ddsHeader.length + 5L, rawBytes.length),
              ddsHeader,
              List.of(new EntryMetadata.DdsChunk(0, rawBytes.length, 5, 0, 0, 0)),
              PayloadCodec.LZ4_RAW);
        });
  }

  /**
   * Sibling cursors opened via the waitable extraction seam decode concurrently across streaming
   * (zlib, BSA LZ4 frame), single-span raw-LZ4, and multi-chunk raw-LZ4 DDS modes without
   * serializing on {@code OwnedArchive.lifetime} or shared decoder locks.
   */
  @Test
  void siblingCursorsDecodeConcurrentlyAcrossAllModes() throws Exception {
    byte[] zlibPlain0 = "zlib-concurrent-entry-0".getBytes(StandardCharsets.US_ASCII);
    byte[] zlibPlain1 = "zlib-concurrent-entry-1".getBytes(StandardCharsets.US_ASCII);
    byte[] zlibPacked0 = OwnedArchiveTest.deflate(zlibPlain0);
    byte[] zlibPacked1 = OwnedArchiveTest.deflate(zlibPlain1);
    assertConcurrentSiblingDecode(
        concat(zlibPacked0, zlibPacked1),
        zlibPlain0,
        zlibPlain1,
        session -> {
          session.declareEntries(2);
          session.add(
              OwnedArchiveTest.syntheticMeta(0, "a.bin", zlibPlain0.length, zlibPacked0.length),
              0,
              zlibPacked0.length,
              PayloadCodec.ZLIB);
          session.add(
              OwnedArchiveTest.syntheticMeta(1, "b.bin", zlibPlain1.length, zlibPacked1.length),
              zlibPacked0.length,
              zlibPacked1.length,
              PayloadCodec.ZLIB);
        });

    byte[] lz4FramePlain0 = "lz4-frame-concurrent-entry-0".getBytes(StandardCharsets.US_ASCII);
    byte[] lz4FramePlain1 = "lz4-frame-concurrent-entry-1".getBytes(StandardCharsets.US_ASCII);
    byte[] lz4FramePacked0 = encodeLz4(PayloadCodec.BSA_LZ4_FRAME, lz4FramePlain0);
    byte[] lz4FramePacked1 = encodeLz4(PayloadCodec.BSA_LZ4_FRAME, lz4FramePlain1);
    assertConcurrentSiblingDecode(
        concat(lz4FramePacked0, lz4FramePacked1),
        lz4FramePlain0,
        lz4FramePlain1,
        session -> {
          session.declareEntries(2);
          session.add(
              OwnedArchiveTest.syntheticMeta(
                  0, "a.bin", lz4FramePlain0.length, lz4FramePacked0.length),
              0,
              lz4FramePacked0.length,
              PayloadCodec.BSA_LZ4_FRAME);
          session.add(
              OwnedArchiveTest.syntheticMeta(
                  1, "b.bin", lz4FramePlain1.length, lz4FramePacked1.length),
              lz4FramePacked0.length,
              lz4FramePacked1.length,
              PayloadCodec.BSA_LZ4_FRAME);
        });

    byte[] rawPlain0 = "raw-lz4-concurrent-entry-0".getBytes(StandardCharsets.US_ASCII);
    byte[] rawPlain1 = "raw-lz4-concurrent-entry-1".getBytes(StandardCharsets.US_ASCII);
    byte[] rawPacked0 = encodeLz4(PayloadCodec.LZ4_RAW, rawPlain0);
    byte[] rawPacked1 = encodeLz4(PayloadCodec.LZ4_RAW, rawPlain1);
    assertConcurrentSiblingDecode(
        concat(rawPacked0, rawPacked1),
        rawPlain0,
        rawPlain1,
        session -> {
          session.declareEntries(2);
          session.add(
              OwnedArchiveTest.syntheticMeta(0, "a.bin", rawPlain0.length, rawPacked0.length),
              0,
              rawPacked0.length,
              PayloadCodec.LZ4_RAW);
          session.add(
              OwnedArchiveTest.syntheticMeta(1, "b.bin", rawPlain1.length, rawPacked1.length),
              rawPacked0.length,
              rawPacked1.length,
              PayloadCodec.LZ4_RAW);
        });

    byte[] ddsHeader = {68, 68, 83, 32};
    assertConcurrentSiblingDecode(
        concat(rawPacked0, rawPacked1),
        concat(ddsHeader, rawPlain0),
        concat(ddsHeader, rawPlain1),
        session -> {
          session.declareEntries(2);
          session.addDds(
              OwnedArchiveTest.syntheticMeta(
                  0, "a.dds", ddsHeader.length + (long) rawPlain0.length, rawPacked0.length),
              ddsHeader,
              List.of(new EntryMetadata.DdsChunk(0, rawPacked0.length, rawPlain0.length, 0, 0, 0)),
              PayloadCodec.LZ4_RAW);
          session.addDds(
              OwnedArchiveTest.syntheticMeta(
                  1, "b.dds", ddsHeader.length + (long) rawPlain1.length, rawPacked1.length),
              ddsHeader,
              List.of(
                  new EntryMetadata.DdsChunk(
                      rawPacked0.length, rawPacked1.length, rawPlain1.length, 0, 0, 0)),
              PayloadCodec.LZ4_RAW);
        });
  }

  /**
   * Proves with a 2-party read barrier that two sibling cursors enter {@code Content.read} and
   * decode simultaneously on the shared {@link OwnedArchive}.
   */
  private static void assertConcurrentSiblingDecode(
      byte[] backing, byte[] expected0, byte[] expected1, IndexPopulator populator)
      throws Exception {
    ControlledChannel channel = new ControlledChannel(backing);
    channel.firstReadBarrier = new CyclicBarrier(2);
    try (OwnedArchive archive = open(channel, populator)) {
      AtomicReference<byte[]> actual0 = new AtomicReference<>();
      AtomicReference<byte[]> actual1 = new AtomicReference<>();
      AtomicReference<Throwable> failure0 = new AtomicReference<>();
      AtomicReference<Throwable> failure1 = new AtomicReference<>();
      Thread first =
          Thread.ofPlatform()
              .start(
                  () -> {
                    try (EntryContent content = archive.openContent(0, () -> {})) {
                      actual0.set(readAll(content));
                      assertEquals(
                          new ValidationExtent.Payloads(Set.of(0L)),
                          content.assessment().orElseThrow().extent());
                    } catch (Throwable cause) {
                      failure0.set(cause);
                    }
                  });
      Thread second =
          Thread.ofPlatform()
              .start(
                  () -> {
                    try (EntryContent content = archive.openContent(1, () -> {})) {
                      actual1.set(readAll(content));
                      assertEquals(
                          new ValidationExtent.Payloads(Set.of(1L)),
                          content.assessment().orElseThrow().extent());
                    } catch (Throwable cause) {
                      failure1.set(cause);
                    }
                  });
      first.join(5000);
      second.join(5000);
      assertFalse(first.isAlive(), "first sibling decoder stalled");
      assertFalse(second.isAlive(), "second sibling decoder stalled");
      assertNull(failure0.get());
      assertNull(failure1.get());
      assertEquals(2, channel.barrierThreads.size(), "both siblings must reach the read barrier");
      assertArrayEquals(expected0, actual0.get());
      assertArrayEquals(expected1, actual1.get());
    }
  }

  /** Encodes a synthetic LZ4 fixture with the active provider so both Windows and Linux run it. */
  private static byte[] encodeLz4(PayloadCodec codec, byte[] plain) throws IOException {
    IoContext context = IoContext.source(Path.of("lz4-fixture.bin"), Operation.PACK);
    AdmittedCodec admitted = AdmittedCodec.admit(codec, "encode", context);
    AdmittedCodec.Cost cost = admitted.encodeCost(plain.length);
    try (ResourceBudget budget = new ResourceBudget(ResourceLimits.standard(), context);
        ResourceBudget.Lease lease = budget.reserve(cost.heapBytes(), cost.nativeBytes(), 0, 0)) {
      var out = new java.io.ByteArrayOutputStream();
      admitted.encode(
          (offset, dst) -> {
            int count = dst.remaining();
            dst.put(plain, Math.toIntExact(offset), count);
          },
          plain.length,
          (offset, src) -> {
            byte[] slice = new byte[src.remaining()];
            src.get(slice);
            out.write(slice);
          },
          () -> {},
          lease,
          context);
      return out.toByteArray();
    }
  }

  /** Concatenates two small test byte arrays. */
  private static byte[] concat(byte[] first, byte[] second) {
    byte[] combined = new byte[first.length + second.length];
    System.arraycopy(first, 0, combined, 0, first.length);
    System.arraycopy(second, 0, combined, first.length, second.length);
    return combined;
  }

  /** Supplies a structural index directly to the unexported constructor seam. */
  private static OpenArchive open(ControlledChannel channel) throws Exception {
    return open(
        channel,
        session -> {
          session.declareEntries(1);
          session.add(OwnedArchiveTest.syntheticMeta(0, "a", 2, 2), 0, 2, PayloadCodec.STORED);
        });
  }

  /** Supplies a custom single-entry index backed by {@code channel}. */
  private static OwnedArchive open(ControlledChannel channel, IndexPopulator populator)
      throws Exception {
    IoContext context = IoContext.source(Path.of("synthetic.bin"), Operation.OPEN);
    return openWithBudget(
        channel, context, new ResourceBudget(ResourceLimits.standard(), context), populator);
  }

  /** Supplies a custom index backed by {@code channel} and an explicit {@link ResourceBudget}. */
  private static OwnedArchive openWithBudget(
      ControlledChannel channel, IoContext context, ResourceBudget budget, IndexPopulator populator)
      throws Exception {
    return OwnedArchive.load(
        new ArchiveInput(channel, context),
        ResourceLimits.standard(),
        context,
        budget,
        syntheticLoader(populator));
  }

  /**
   * Supplies a custom index backed by {@code channel}, an explicit {@link ResourceBudget}, and a
   * custom credit-wait poll interval.
   */
  private static OwnedArchive openWithBudget(
      ControlledChannel channel,
      IoContext context,
      ResourceBudget budget,
      long creditWaitMillis,
      IndexPopulator populator)
      throws Exception {
    return OwnedArchive.load(
        new ArchiveInput(channel, context),
        ResourceLimits.standard(),
        context,
        budget,
        creditWaitMillis,
        syntheticLoader(populator));
  }

  /** Wraps an {@link IndexPopulator} in a conforming TES3 structural inspection loader. */
  private static OwnedArchive.IndexLoader syntheticLoader(IndexPopulator populator) {
    ArchiveDetection detection =
        new ArchiveDetection(
            DetectionStatus.SUPPORTED_FAMILY,
            new WireName(new byte[] {0, 1, 0, 0}),
            Optional.of(ArchiveFamily.TES3_BSA),
            Optional.empty(),
            Optional.empty(),
            OptionalLong.empty());
    return session -> {
      populator.populate(session);
      return new ArchiveInspection(
          detection,
          new ArchiveMetadata.Tes3(session.entries().size(), 0, 0),
          new ArchiveAssessment(
              ArchiveDisposition.CONFORMING, new ValidationExtent.Structure(), List.of()));
    };
  }

  /** Waits without sleeping until {@code thread} parks inside {@code Object.wait(long)}. */
  private static void awaitTimedWaiting(Thread thread) {
    long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(5);
    while (thread.getState() != Thread.State.TIMED_WAITING && System.nanoTime() < deadline) {
      assertTrue(thread.isAlive(), "waiter exited before parking");
      Thread.onSpinWait();
    }
    assertEquals(Thread.State.TIMED_WAITING, thread.getState());
  }

  /** Reads every remaining byte of {@code content} to EOF. */
  private static byte[] readAll(EntryContent content) throws IOException {
    var out = new java.io.ByteArrayOutputStream();
    ByteBuffer window = ByteBuffer.allocate(16);
    while (true) {
      int count = content.read(window.clear());
      if (count < 0) return out.toByteArray();
      out.write(window.array(), 0, count);
    }
  }

  /** Populates one test entry on an {@link IndexSession}. */
  @FunctionalInterface
  private interface IndexPopulator {
    void populate(IndexSession session) throws IOException;
  }

  /**
   * Models a provider completing after close and a late truncation, independently of cursor code.
   */
  private static final class ControlledChannel extends FileChannel {
    final CountDownLatch entered = new CountDownLatch(1);
    final CountDownLatch release = new CountDownLatch(1);
    final Set<Long> barrierThreads = ConcurrentHashMap.newKeySet();
    private final byte[] bytes;
    CyclicBarrier firstReadBarrier;
    boolean block;
    boolean truncate;
    boolean failClose;
    int completion;
    volatile int closes;
    volatile int reads;

    private ControlledChannel() {
      this(new byte[] {41, 42});
    }

    private ControlledChannel(byte[] bytes) {
      this.bytes = bytes.clone();
    }

    /** Signals read admission and optionally waits for the parent-close barrier. */
    @Override
    public int read(ByteBuffer dst, long position) throws IOException {
      reads++;
      entered.countDown();
      if (firstReadBarrier != null && barrierThreads.add(Thread.currentThread().threadId())) {
        try {
          firstReadBarrier.await(5, TimeUnit.SECONDS);
        } catch (InterruptedException cause) {
          Thread.currentThread().interrupt();
          throw new ClosedByInterruptException();
        } catch (BrokenBarrierException | TimeoutException cause) {
          throw new IOException("concurrent decode barrier failed", cause);
        }
      }
      if (block) {
        try {
          if (!release.await(5, TimeUnit.SECONDS)) throw new IOException("test barrier timeout");
        } catch (InterruptedException cause) {
          Thread.currentThread().interrupt();
          throw new ClosedByInterruptException();
        }
      }
      if (completion == 1) return -1;
      if (completion == 2) throw new IOException("simulated provider read failure");
      int limit = truncate ? Math.min(1, bytes.length) : bytes.length;
      if (position >= limit) return -1;
      dst.put(bytes[Math.toIntExact(position)]);
      return 1;
    }

    @Override
    public long size() {
      return bytes.length;
    }

    /** Releases the simulated blocked read, as a real interruptible handle close would. */
    @Override
    protected void implCloseChannel() throws IOException {
      closes++;
      release.countDown();
      if (failClose) throw new IOException("simulated close failure");
    }

    @Override
    public int read(ByteBuffer dst) {
      throw new AssertionError("relative read");
    }

    @Override
    public long read(ByteBuffer[] dsts, int offset, int length) {
      throw new AssertionError("relative read");
    }

    @Override
    public int write(ByteBuffer src) {
      throw new UnsupportedOperationException();
    }

    @Override
    public int write(ByteBuffer src, long position) {
      throw new UnsupportedOperationException();
    }

    @Override
    public long write(ByteBuffer[] srcs, int offset, int length) {
      throw new UnsupportedOperationException();
    }

    @Override
    public long position() {
      throw new AssertionError("shared position");
    }

    @Override
    public FileChannel position(long position) {
      throw new AssertionError("shared position");
    }

    @Override
    public FileChannel truncate(long size) {
      throw new UnsupportedOperationException();
    }

    @Override
    public void force(boolean metadata) {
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
  }
}

package io.github.evildarkarchon.jbsa.internal.io;

import static org.junit.jupiter.api.Assertions.*;

import io.github.evildarkarchon.jbsa.ArchiveException;
import io.github.evildarkarchon.jbsa.FailureKind;
import io.github.evildarkarchon.jbsa.Operation;
import io.github.evildarkarchon.jbsa.ResourceLimits;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import org.junit.jupiter.api.Test;

/**
 * Qualifies internal reservations independently of host memory and archive-format implementations.
 */
final class ResourceBudgetTest {
  private static final IoContext CONTEXT =
      IoContext.destination(Path.of("archive.bin"), Operation.OPEN);

  /**
   * A growing scratch owner reuses one token, rejects over-limit growth, and returns all credit.
   */
  @Test
  void growsScratchLeaseWithoutOvercountingTheExistingExtent() throws Exception {
    try (ResourceBudget budget = new ResourceBudget(limits(100, 100, 10), CONTEXT, 0, 0, 0)) {
      ResourceBudget.Lease scratch = budget.reserve(0, 0, 0, 4);
      scratch.growScratch(6);
      ArchiveException exceeded =
          assertThrows(ArchiveException.class, () -> scratch.growScratch(1));
      assertEquals("11", exceeded.diagnostics().getFirst().values().get("observed"));
      assertThrows(IllegalArgumentException.class, () -> scratch.growScratch(-1));
      scratch.close();
      assertThrows(IllegalStateException.class, () -> scratch.growScratch(1));
      try (ResourceBudget.Lease all = budget.reserve(0, 0, 0, 10)) {
        assertNotNull(all);
      }
    }
  }

  /** Mutation bounds parallel handles, largest codec state, and identity window. */
  @Test
  void mutationCapacityRemainsBoundedAndReleasesWithTheOperation() throws Exception {
    try (ResourceBudget budget = ResourceBudget.forMutation(ResourceLimits.standard(), CONTEXT)) {
      // 34 144 561 is one native raw-LZ4 encode at the dispatch limit, the largest single call.
      try (ResourceBudget.Lease owners = budget.reserve(64 * 1024, 34_144_561, 36, 0)) {
        assertNotNull(owners);
        assertThrows(ArchiveException.class, () -> budget.reserve(0, 0, 1, 0));
        assertThrows(ArchiveException.class, () -> budget.reserve(0, 1, 0, 0));
      }
      try (ResourceBudget.Lease returned = budget.reserve(64 * 1024, 34_144_561, 36, 0)) {
        assertNotNull(returned);
      }
    }
  }

  /**
   * An exhausted dimension rejects the whole reservation; closing a lease releases every credit.
   */
  @Test
  void reservesAtomicallyAndReleasesIdempotently() throws Exception {
    try (ResourceBudget budget = new ResourceBudget(limits(100, 100, 100), CONTEXT, 10, 20, 1)) {
      ResourceBudget.Lease first = budget.reserve(4, 5, 1, 6);
      ArchiveException exhausted =
          assertThrows(ArchiveException.class, () -> budget.reserve(6, 15, 1, 94));
      assertEquals(FailureKind.POLICY, exhausted.kind());
      assertEquals(
          "io.resource-capacity", exhausted.primaryFailure().diagnosticIdentifier().orElseThrow());
      assertTrue(exhausted.diagnostics().getFirst().values().isEmpty());
      try (ResourceBudget.Lease remainder = budget.reserve(6, 15, 0, 94)) {
        assertNotNull(remainder);
      }
      first.close();
      first.close();
      try (ResourceBudget.Lease all = budget.reserve(10, 20, 1, 100)) {
        assertNotNull(all);
        assertThrows(ArchiveException.class, () -> budget.reserve(1, 0, 0, 0));
      }
    }
  }

  /**
   * Encoded metadata accumulates semantically while admission reserves parsed storage in advance.
   */
  @Test
  void countsMetadataAndRetainsItsHeapReservation() throws Exception {
    try (ResourceBudget budget = new ResourceBudget(limits(100, 10, 100), CONTEXT, 80, 0, 1)) {
      budget.metadata(4);
      budget.metadata(6);
      ArchiveException semantic = assertThrows(ArchiveException.class, () -> budget.metadata(1));
      assertEquals("maxMetadataBytes", semantic.diagnostics().getFirst().values().get("field"));
      assertEquals("10", semantic.diagnostics().getFirst().values().get("ceiling"));
      assertEquals("11", semantic.diagnostics().getFirst().values().get("observed"));
      assertThrows(ArchiveException.class, () -> budget.reserve(1, 0, 0, 0));
    }
    try (ResourceBudget budget = new ResourceBudget(limits(100, 10, 100), CONTEXT, 8, 0, 1)) {
      assertThrows(ArchiveException.class, () -> budget.metadata(2));
      budget.metadata(1);
    }
  }

  /** Entry counts are checked before reserving the full eager index, and equality is admissible. */
  @Test
  void boundsTheEntryIndexBeforeAllocation() throws Exception {
    try (ResourceBudget budget = new ResourceBudget(limits(2, 100, 100), CONTEXT, 1024, 0, 1)) {
      budget.checkEntries(2);
      ArchiveException semantic = assertThrows(ArchiveException.class, () -> budget.entryIndex(3));
      assertEquals("maxEntries", semantic.diagnostics().getFirst().values().get("field"));
      assertEquals("3", semantic.diagnostics().getFirst().values().get("observed"));
      budget.entryIndex(2);
      assertThrows(ArchiveException.class, () -> budget.reserve(1, 0, 0, 0));
    }
  }

  /** Scratch is a peak retained extent and reports exact decimal evidence beyond signed long. */
  @Test
  void reportsScratchOverflowAndReusesReleasedPeakCapacity() throws Exception {
    try (ResourceBudget budget =
        new ResourceBudget(
            limits(Long.MAX_VALUE, Long.MAX_VALUE, Long.MAX_VALUE),
            CONTEXT,
            Long.MAX_VALUE,
            0,
            1)) {
      try (ResourceBudget.Lease maximum = budget.reserve(0, 0, 0, Long.MAX_VALUE)) {
        assertNotNull(maximum);
        ArchiveException overflow =
            assertThrows(ArchiveException.class, () -> budget.reserve(1, 0, 0, Long.MAX_VALUE));
        assertEquals("maxScratchBytes", overflow.diagnostics().getFirst().values().get("field"));
        assertEquals(
            "18446744073709551614", overflow.diagnostics().getFirst().values().get("observed"));
      }
      try (ResourceBudget.Lease again = budget.reserve(Long.MAX_VALUE, 0, 0, Long.MAX_VALUE)) {
        assertNotNull(again);
      }
      ArchiveException index =
          assertThrows(ArchiveException.class, () -> budget.entryIndex(Long.MAX_VALUE));
      assertEquals(
          "io.resource-capacity", index.primaryFailure().diagnosticIdentifier().orElseThrow());
      assertTrue(index.diagnostics().getFirst().values().isEmpty());
      ArchiveException metadata =
          assertThrows(ArchiveException.class, () -> budget.metadata(Long.MAX_VALUE));
      assertEquals(
          "io.resource-capacity", metadata.primaryFailure().diagnosticIdentifier().orElseThrow());
    }
  }

  /** Closing the budget invalidates new allocations and tolerates outstanding lease cleanup. */
  @Test
  void closesOutstandingReservationsAndRejectsNegativeRequests() throws Exception {
    ResourceBudget budget = new ResourceBudget(limits(100, 100, 100), CONTEXT, 10, 10, 1);
    ResourceBudget.Lease lease = budget.reserve(1, 1, 1, 1);
    assertThrows(IllegalArgumentException.class, () -> budget.reserve(-1, 0, 0, 0));
    assertThrows(IllegalArgumentException.class, () -> budget.reserve(0, -1, 0, 0));
    assertThrows(IllegalArgumentException.class, () -> budget.reserve(0, 0, -1, 0));
    assertThrows(IllegalArgumentException.class, () -> budget.reserve(0, 0, 0, -1));
    assertThrows(IllegalArgumentException.class, () -> budget.metadata(-1));
    assertThrows(IllegalArgumentException.class, () -> budget.entryIndex(-1));
    budget.close();
    lease.close();
    lease.close();
    budget.close();
    assertThrows(IllegalStateException.class, () -> budget.reserve(0, 0, 0, 0));
    assertThrows(IllegalStateException.class, () -> budget.metadata(0));
    assertThrows(IllegalStateException.class, () -> budget.entryIndex(0));
  }

  /** Competing children cannot admit the same handle credit while the winner retains its lease. */
  @Test
  void admitsOnlyOneConcurrentOwnerOfTheLastHandle() throws Exception {
    try (ResourceBudget budget = new ResourceBudget(limits(100, 100, 100), CONTEXT, 100, 0, 1);
        var executor = Executors.newFixedThreadPool(12)) {
      CountDownLatch start = new CountDownLatch(1);
      CountDownLatch attempted = new CountDownLatch(12);
      CountDownLatch release = new CountDownLatch(1);
      AtomicInteger admitted = new AtomicInteger();
      var tasks = new ArrayList<Future<?>>();
      try {
        for (int i = 0; i < 12; i++) {
          tasks.add(
              executor.submit(
                  () -> {
                    start.await();
                    ResourceBudget.Lease lease = null;
                    try {
                      lease = budget.reserve(1, 0, 1, 0);
                      admitted.incrementAndGet();
                    } catch (ArchiveException exhausted) {
                      assertEquals(
                          "io.resource-capacity",
                          exhausted.primaryFailure().diagnosticIdentifier().orElseThrow());
                    } finally {
                      attempted.countDown();
                    }
                    try {
                      assertTrue(release.await(5, TimeUnit.SECONDS));
                    } finally {
                      if (lease != null) lease.close();
                    }
                    return null;
                  }));
        }
        start.countDown();
        assertTrue(attempted.await(5, TimeUnit.SECONDS));
        assertEquals(1, admitted.get());
      } finally {
        // Release workers even when an assertion fails so executor cleanup cannot deadlock.
        start.countDown();
        release.countDown();
      }
      for (Future<?> task : tasks) task.get(5, TimeUnit.SECONDS);
      try (ResourceBudget.Lease remaining = budget.reserve(100, 0, 1, 100)) {
        assertNotNull(remaining);
      }
    }
  }

  /**
   * An owned input permits one handle and the largest bounded decoder state, with credits returned.
   */
  @Test
  void defaultCapacityAdmitsOneHandleAndBoundedDecoderState() throws Exception {
    try (ResourceBudget budget = new ResourceBudget(ResourceLimits.standard(), CONTEXT)) {
      // 33 620 257 is one native raw-LZ4 decode at the dispatch limit, the largest single call.
      assertThrows(ArchiveException.class, () -> budget.reserve(0, 33_620_257 + 1, 0, 0));
      try (ResourceBudget.Lease input = budget.reserve(512, 33_620_257, 1, 0)) {
        assertNotNull(input);
        assertThrows(ArchiveException.class, () -> budget.reserve(0, 0, 1, 0));
        assertThrows(ArchiveException.class, () -> budget.reserve(0, 1, 0, 0));
      }
      try (ResourceBudget.Lease returned = budget.reserve(512, 33_620_257, 1, 0)) {
        assertNotNull(returned);
      }
    }
  }

  /**
   * Reader reservation charges exact index, metadata, cursor, extra, and handle credits in one
   * lease and returns all of them idempotently on close without billing semantic limits.
   */
  @Test
  void reservesExactReaderCreditsAndReleasesIdempotently() throws Exception {
    // 3 entries * 512 + 10 metadata * 8 + 512 cursor + 100 extra = 2228 heap; 250 native; 1 handle.
    try (ResourceBudget budget = new ResourceBudget(limits(0, 0, 0), CONTEXT, 2228, 250, 1)) {
      ResourceBudget.Lease lease = OwnedArchive.reserveForRead(budget, 3, 10, 100, 250);
      assertThrows(ArchiveException.class, () -> budget.reserve(1, 0, 0, 0));
      assertThrows(ArchiveException.class, () -> budget.reserve(0, 1, 0, 0));
      assertThrows(ArchiveException.class, () -> budget.reserve(0, 0, 1, 0));
      lease.close();
      lease.close();
      try (ResourceBudget.Lease all = budget.reserve(2228, 250, 1, 0)) {
        assertNotNull(all);
      }
    }
    // Zero entries, metadata, and extras still charge the 512-byte open cursor and 1 handle.
    try (ResourceBudget budget = new ResourceBudget(limits(0, 0, 0), CONTEXT, 512, 0, 1)) {
      try (ResourceBudget.Lease minimal = OwnedArchive.reserveForRead(budget, 0, 0, 0, 0)) {
        assertNotNull(minimal);
        assertThrows(ArchiveException.class, () -> budget.reserve(1, 0, 0, 0));
        assertThrows(ArchiveException.class, () -> budget.reserve(0, 0, 1, 0));
      }
      try (ResourceBudget.Lease all = budget.reserve(512, 0, 1, 0)) {
        assertNotNull(all);
      }
    }
  }

  /**
   * Reader reservation rejects null budgets and negative quantities before arithmetic or mutation.
   */
  @Test
  void rejectsNullBudgetAndNegativeReaderQuantitiesWithoutMutatingState() throws Exception {
    assertThrows(NullPointerException.class, () -> OwnedArchive.reserveForRead(null, 0, 0, 0, 0));
    try (ResourceBudget budget = new ResourceBudget(limits(100, 100, 100), CONTEXT, 1024, 16, 1)) {
      // Negative entries/metadata must fail even when other terms would make the sum nonnegative.
      assertThrows(
          IllegalArgumentException.class, () -> OwnedArchive.reserveForRead(budget, -1, 0, 512, 0));
      assertThrows(
          IllegalArgumentException.class, () -> OwnedArchive.reserveForRead(budget, 0, -1, 512, 0));
      assertThrows(
          IllegalArgumentException.class, () -> OwnedArchive.reserveForRead(budget, 1, 0, -1, 0));
      assertThrows(
          IllegalArgumentException.class, () -> OwnedArchive.reserveForRead(budget, 0, 0, 0, -1));
      // Negative validation must precede overflow arithmetic.
      assertThrows(
          IllegalArgumentException.class,
          () -> OwnedArchive.reserveForRead(budget, Long.MAX_VALUE, 0, 0, -1));
      // Budget remains completely unconsumed after every rejected request.
      try (ResourceBudget.Lease all = budget.reserve(1024, 16, 1, 0)) {
        assertNotNull(all);
      }
    }
  }

  /**
   * Any signed-long overflow in reader heap estimation maps to POLICY io.resource-capacity even
   * when the budget's heap ceiling is Long.MAX_VALUE.
   */
  @Test
  void rejectsReaderHeapOverflowAsCapacityExhaustionUnderMaxHeapCeiling() throws Exception {
    try (ResourceBudget budget =
        new ResourceBudget(
            limits(Long.MAX_VALUE, Long.MAX_VALUE, Long.MAX_VALUE),
            CONTEXT,
            Long.MAX_VALUE,
            Long.MAX_VALUE,
            1)) {
      long[][] overflowing = {
        {Long.MAX_VALUE / 512 + 1, 0, 0, 0},
        {Long.MAX_VALUE, 0, 0, 0},
        {0, Long.MAX_VALUE / 8 + 1, 0, 0},
        {0, Long.MAX_VALUE, 0, 0},
        {Long.MAX_VALUE / 1024 + 1, Long.MAX_VALUE / 16 + 1, 0, 0},
        // (Long.MAX_VALUE / 512) * 512 = Long.MAX_VALUE - 511; adding the 512-byte cursor wraps.
        {Long.MAX_VALUE / 512, 0, 0, 0},
        // 512 cursor + (Long.MAX_VALUE - 511) wraps to Long.MIN_VALUE.
        {0, 0, Long.MAX_VALUE - 511, 0},
      };
      for (long[] args : overflowing) {
        ArchiveException overflow =
            assertThrows(
                ArchiveException.class,
                () -> OwnedArchive.reserveForRead(budget, args[0], args[1], args[2], args[3]));
        assertEquals(FailureKind.POLICY, overflow.kind());
        assertEquals(
            "io.resource-capacity", overflow.primaryFailure().diagnosticIdentifier().orElseThrow());
        assertTrue(overflow.diagnostics().getFirst().values().isEmpty());
      }
      // Exact Long.MAX_VALUE total heap remains admissible after every rejected overflow.
      try (ResourceBudget.Lease max =
          OwnedArchive.reserveForRead(budget, 0, 0, Long.MAX_VALUE - 512, Long.MAX_VALUE)) {
        assertNotNull(max);
      }
    }
  }

  /**
   * Reader reservation rolls back atomically when any single dimension is exhausted and rejects a
   * closed budget even when quantities would overflow.
   */
  @Test
  void rejectsExhaustedReaderDimensionAtomicallyAndRejectsClosedBudget() throws Exception {
    ResourceBudget budget = new ResourceBudget(limits(100, 100, 100), CONTEXT, 1500, 100, 1);
    // Heap exhausted (2 * 512 + 10 * 8 + 512 + 100 = 1716 > 1500); native and handle untouched.
    ArchiveException heapExhausted =
        assertThrows(
            ArchiveException.class, () -> OwnedArchive.reserveForRead(budget, 2, 10, 100, 100));
    assertEquals(FailureKind.POLICY, heapExhausted.kind());
    assertEquals(
        "io.resource-capacity",
        heapExhausted.primaryFailure().diagnosticIdentifier().orElseThrow());
    assertTrue(heapExhausted.diagnostics().getFirst().values().isEmpty());
    // Native exhausted (101 > 100); heap and handle untouched.
    ArchiveException nativeExhausted =
        assertThrows(
            ArchiveException.class, () -> OwnedArchive.reserveForRead(budget, 1, 10, 100, 101));
    assertEquals(FailureKind.POLICY, nativeExhausted.kind());
    assertEquals(
        "io.resource-capacity",
        nativeExhausted.primaryFailure().diagnosticIdentifier().orElseThrow());
    assertTrue(nativeExhausted.diagnostics().getFirst().values().isEmpty());
    // Handle exhausted while held by another lease; heap and native remain completely free.
    try (ResourceBudget.Lease heldHandle = budget.reserve(0, 0, 1, 0)) {
      assertNotNull(heldHandle);
      ArchiveException handleExhausted =
          assertThrows(
              ArchiveException.class, () -> OwnedArchive.reserveForRead(budget, 1, 10, 100, 100));
      assertEquals(FailureKind.POLICY, handleExhausted.kind());
      assertEquals(
          "io.resource-capacity",
          handleExhausted.primaryFailure().diagnosticIdentifier().orElseThrow());
      assertTrue(handleExhausted.diagnostics().getFirst().values().isEmpty());
      try (ResourceBudget.Lease remaining = budget.reserve(1500, 100, 0, 0)) {
        assertNotNull(remaining);
      }
    }
    try (ResourceBudget.Lease all = budget.reserve(1500, 100, 1, 0)) {
      assertNotNull(all);
    }
    budget.close();
    assertThrows(
        IllegalStateException.class, () -> OwnedArchive.reserveForRead(budget, 0, 0, 0, 0));
    assertThrows(
        IllegalStateException.class,
        () -> OwnedArchive.reserveForRead(budget, Long.MAX_VALUE, 0, 0, 0));
  }

  /** Constructs semantic limits with unrelated ceilings left at their documented defaults. */
  private static ResourceLimits limits(long entries, long metadata, long scratch) {
    ResourceLimits standard = ResourceLimits.standard();
    return new ResourceLimits(
        entries,
        metadata,
        standard.maxDecodedBytes(),
        scratch,
        standard.maxOutputs(),
        standard.maxDiagnostics(),
        standard.maxSecondaryFailures());
  }
}

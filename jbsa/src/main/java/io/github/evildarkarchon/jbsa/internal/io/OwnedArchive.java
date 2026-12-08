package io.github.evildarkarchon.jbsa.internal.io;

import io.github.evildarkarchon.jbsa.*;
import io.github.evildarkarchon.jbsa.internal.codec.AdmittedCodec;
import io.github.evildarkarchon.jbsa.internal.codec.Checkpoint;
import io.github.evildarkarchon.jbsa.internal.codec.PayloadCodec;
import io.github.evildarkarchon.jbsa.internal.codec.PayloadDecoder;
import java.io.IOException;
import java.nio.ByteBuffer;
import java.nio.channels.AsynchronousCloseException;
import java.nio.channels.ClosedByInterruptException;
import java.nio.channels.ClosedChannelException;
import java.nio.file.Path;
import java.util.Collections;
import java.util.IdentityHashMap;
import java.util.List;
import java.util.Objects;
import java.util.Optional;
import java.util.OptionalLong;
import java.util.Set;

/** Parent-owned input and eager payload index; no storage seam is exported through JPMS. */
public final class OwnedArchive implements OpenArchive {
  /** Backing file handles owned by one live archive instance. */
  private static final long OPEN_HANDLES = 1;

  /** Base heap allowance reserved for each open sequential content cursor. */
  private static final long OPEN_CURSOR_HEAP_BYTES = 512;

  /**
   * Default bounded timed wait between cooperative cancellation checks while awaiting decode
   * credits.
   */
  private static final long DEFAULT_CREDIT_WAIT_MILLIS = 20L;

  private final Object lifetime = new Object();
  private final ArchiveInput input;
  private final ResourceLimits limits;
  private final IoContext context;
  private final ResourceBudget budget;
  private final ArchiveInspection inspection;
  private final List<StoredEntry> entries;
  private final long metadataBytes;
  private final long creditWaitMillis;
  private final Set<Content> children = Collections.newSetFromMap(new IdentityHashMap<>());

  /**
   * The codecs admitted across index loading and content cursors, inherited from {@link
   * IndexSession}; guarded by {@link #lifetime}.
   */
  private final ReadCodecs codecs;

  private boolean closed;

  /** Adopts the validated index, admitted codecs, and sole backing handle after load completes. */
  private OwnedArchive(
      ArchiveInput input,
      ResourceLimits limits,
      IoContext context,
      ResourceBudget budget,
      ArchiveInspection inspection,
      List<StoredEntry> entries,
      long metadataBytes,
      ReadCodecs codecs,
      long creditWaitMillis) {
    this.input = input;
    this.limits = limits;
    this.context = context;
    this.budget = budget;
    this.inspection = inspection;
    this.entries = List.copyOf(entries);
    this.metadataBytes = metadataBytes;
    this.codecs = codecs;
    this.creditWaitMillis = creditWaitMillis;
  }

  /** Internal format integration seam; loaders validate metadata without reading payloads. */
  @FunctionalInterface
  public interface IndexLoader {
    /**
     * Returns detached structural evidence after populating the complete bounded index. A
     * production loader returns {@link IndexSession#read}'s inspection; any other evidence is
     * validated by the session before the archive is adopted.
     */
    ArchiveInspection load(IndexSession session) throws IOException;
  }

  /**
   * Atomically reserves peak non-codec reader credits for opening and reading an archive with the
   * given entry count and encoded metadata extent, plus any caller-owned decode buffers and codec
   * working set.
   *
   * <p>Charges {@code ResourceBudget}'s per-entry index width, its encoded-metadata multiplier, one
   * open cursor, {@code extraHeap}, {@code extraNative}, and one backing handle in a single atomic
   * lease. Unlike {@link ResourceBudget#entryIndex} and {@link ResourceBudget#metadata}, this does
   * not bill semantic limits and returns all credits when the lease closes.
   *
   * @throws NullPointerException if {@code budget} is null
   * @throws IllegalArgumentException if any quantity is negative
   * @throws IllegalStateException if {@code budget} is closed
   * @throws ArchiveException {@code POLICY io.resource-capacity} if any dimension is exhausted or
   *     the heap estimate overflows signed {@code long}
   */
  public static ResourceBudget.Lease reserveForRead(
      ResourceBudget budget, long entries, long metadataBytes, long extraHeap, long extraNative)
      throws ArchiveException {
    Objects.requireNonNull(budget, "budget");
    return budget.reserveReader(
        entries, metadataBytes, OPEN_CURSOR_HEAP_BYTES, extraHeap, extraNative, OPEN_HANDLES);
  }

  /** Opens exactly one input and closes it if eager index construction fails. */
  public static OwnedArchive load(
      Path path, ResourceLimits limits, Operation operation, IndexLoader loader)
      throws IOException {
    IoContext source = IoContext.source(path, operation);
    return load(ArchiveInput.open(source), limits, source, loader);
  }

  /**
   * Applies a mutation's warning policy before retained structural evidence can be truncated.
   *
   * @param location the archive's path, with the role every failure of this archive reports: a
   *     source, or a destination when the operation reads back its own staged output
   */
  public static OwnedArchive load(
      IoContext location, ResourceLimits limits, DiagnosticPolicy policy, IndexLoader loader)
      throws IOException {
    return load(ArchiveInput.open(location), limits, location, policy, loader);
  }

  /** Adopts an input for internal format integration and deterministic fault-injection tests. */
  static OwnedArchive load(
      ArchiveInput input, ResourceLimits limits, IoContext context, IndexLoader loader)
      throws IOException {
    return load(
        input,
        limits,
        context,
        DiagnosticPolicy.standard(),
        new ResourceBudget(limits, context),
        DEFAULT_CREDIT_WAIT_MILLIS,
        loader);
  }

  /**
   * Adopts an input with an explicit budget for deterministic tight-ceiling concurrency and
   * exhaustion tests.
   */
  static OwnedArchive load(
      ArchiveInput input,
      ResourceLimits limits,
      IoContext context,
      ResourceBudget budget,
      IndexLoader loader)
      throws IOException {
    return load(input, limits, context, budget, DEFAULT_CREDIT_WAIT_MILLIS, loader);
  }

  /**
   * Adopts an input with an explicit budget and credit-wait poll interval for deterministic wakeup
   * tests.
   */
  static OwnedArchive load(
      ArchiveInput input,
      ResourceLimits limits,
      IoContext context,
      ResourceBudget budget,
      long creditWaitMillis,
      IndexLoader loader)
      throws IOException {
    return load(
        input,
        limits,
        context,
        DiagnosticPolicy.standard(),
        Objects.requireNonNull(budget, "budget"),
        creditWaitMillis,
        loader);
  }

  /** Owns the same failure-safe lifetime with an explicitly selected diagnostic policy. */
  private static OwnedArchive load(
      ArchiveInput input,
      ResourceLimits limits,
      IoContext context,
      DiagnosticPolicy policy,
      IndexLoader loader)
      throws IOException {
    return load(
        input,
        limits,
        context,
        policy,
        new ResourceBudget(limits, context),
        DEFAULT_CREDIT_WAIT_MILLIS,
        loader);
  }

  /**
   * Owns the same failure-safe lifetime with an explicit policy, resource budget, and credit wait.
   */
  private static OwnedArchive load(
      ArchiveInput input,
      ResourceLimits limits,
      IoContext context,
      DiagnosticPolicy policy,
      ResourceBudget budget,
      long creditWaitMillis,
      IndexLoader loader)
      throws IOException {
    if (creditWaitMillis <= 0) {
      throw new IllegalArgumentException("Credit wait interval must be positive");
    }
    try {
      budget.reserve(0, 0, OPEN_HANDLES, 0);
      IndexSession session = new IndexSession(input, budget, context, limits, policy);
      ArchiveInspection inspection = session.complete(Objects.requireNonNull(loader.load(session)));
      return new OwnedArchive(
          input,
          limits,
          context,
          budget,
          inspection,
          session.entries(),
          budget.metadataBytes(),
          session.codecs(),
          creditWaitMillis);
    } catch (IOException | RuntimeException | Error cause) {
      // The input closes before the failure is handed over, so even a rethrown stop releases it.
      IOException closing = null;
      try {
        input.close();
      } catch (IOException cleanup) {
        closing = cleanup;
      }
      budget.close();
      if (!(cause instanceof IOException failure)) {
        // Unchecked VM/programmer failures have no structured operation outcome to own cleanup.
        if (closing != null) cause.addSuppressed(closing);
        throw cause;
      }
      // Its own bounded fold (ADR-0005): the archive is a primitive with a standalone contract.
      FailureRetention failures = new FailureRetention(limits, context.operation());
      ArchiveException primary;
      try {
        primary = context.structure(failure);
      } catch (StopSignal stop) {
        if (closing != null) stop.addSuppressed(closing);
        throw stop;
      }
      failures.accept(primary);
      if (closing != null) failures.accept(context.at(OperationPhase.CLEANUP).structure(closing));
      throw failures.finish(List.of());
    }
  }

  /**
   * An indexed payload's storage layout; each open cursor owns independent decode state and never
   * caches decoded bytes on the archive. {@link IndexSession} populates the table during load.
   */
  sealed interface StoredEntry permits StoredEntry.Span, StoredEntry.Dds {
    /** Returns the entry's detached metadata. */
    EntryMetadata metadata();

    /** Returns the entry's payload codec, or {@link PayloadCodec#STORED} if no byte is packed. */
    PayloadCodec codec();

    /**
     * Charges whole General blocks but only the largest independently decoded DDS chunk.
     *
     * <p>This is the cursor's own decoded copy of a whole-block codec's payload (raw LZ4), which it
     * charges on top of the admitted codec's cost; a streaming codec's cursor holds no copy, so it
     * charges nothing here. {@link PayloadCodec#decodedCopyBytes} decides which codecs hold one.
     */
    long decodedCopyHeap();

    /**
     * Returns the streaming decoder cost charged when opening a cursor for an admitted non-raw
     * codec. Whole-block codecs ({@link PayloadCodec#LZ4_RAW}) reserve their decode cost per block
     * rather than through this method.
     */
    AdmittedCodec.Cost openDecodeCost(AdmittedCodec admitted);

    /** Returns whether this entry has at least one whole-block raw-LZ4 payload to decode. */
    boolean hasRawLz4Blocks();

    /**
     * Validates every whole-block raw-LZ4 span or packed DDS chunk against the codec dispatch limit
     * before codec admission or budget reservation.
     */
    void checkRawDecodeSizes(IoContext context) throws ArchiveException;

    /** Returns the peak per-block decode cost across every packed raw-LZ4 block of this entry. */
    AdmittedCodec.Cost maxRawBlockDecodeCost(AdmittedCodec admitted);

    /** A single contiguous payload span (TES3, Versioned BSA, General BA2). */
    record Span(EntryMetadata metadata, long offset, long streamSize, PayloadCodec codec)
        implements StoredEntry {
      /** Validates required components. */
      public Span {
        Objects.requireNonNull(metadata, "metadata");
        Objects.requireNonNull(codec, "codec");
      }

      @Override
      public long decodedCopyHeap() {
        return codec.decodedCopyBytes(metadata.decodedSize());
      }

      @Override
      public AdmittedCodec.Cost openDecodeCost(AdmittedCodec admitted) {
        return admitted.decodeCost(streamSize, metadata.decodedSize());
      }

      @Override
      public boolean hasRawLz4Blocks() {
        return codec.decodesWholeBlocks();
      }

      @Override
      public void checkRawDecodeSizes(IoContext context) throws ArchiveException {
        if (codec.decodesWholeBlocks()) {
          AdmittedCodec.checkDecodeSize(codec, streamSize, metadata.decodedSize(), context);
        }
      }

      @Override
      public AdmittedCodec.Cost maxRawBlockDecodeCost(AdmittedCodec admitted) {
        return admitted.decodeCost(streamSize, metadata.decodedSize());
      }
    }

    /**
     * A DX10 texture entry: a reconstructed DDS header followed by independently bounded chunks.
     */
    record Dds(
        EntryMetadata metadata,
        byte[] header,
        List<EntryMetadata.DdsChunk> chunks,
        PayloadCodec codec)
        implements StoredEntry {
      /** Defensively copies the generated header and chunk list. */
      public Dds {
        Objects.requireNonNull(metadata, "metadata");
        header = Objects.requireNonNull(header, "header").clone();
        chunks = List.copyOf(Objects.requireNonNull(chunks, "chunks"));
        Objects.requireNonNull(codec, "codec");
      }

      @Override
      public long decodedCopyHeap() {
        long largestChunk =
            chunks.stream()
                .filter(chunk -> chunk.packedSize() != 0)
                .mapToLong(EntryMetadata.DdsChunk::unpackedSize)
                .max()
                .orElse(0);
        return codec.decodedCopyBytes(largestChunk);
      }

      @Override
      public AdmittedCodec.Cost openDecodeCost(AdmittedCodec admitted) {
        // Streaming DDS chunks use ZLIB or STORED, whose decode cost is constant across chunk
        // sizes.
        return admitted.maxDecodeCost();
      }

      @Override
      public boolean hasRawLz4Blocks() {
        return codec.decodesWholeBlocks()
            && chunks.stream().anyMatch(chunk -> chunk.packedSize() != 0);
      }

      @Override
      public void checkRawDecodeSizes(IoContext context) throws ArchiveException {
        if (!codec.decodesWholeBlocks()) return;
        for (EntryMetadata.DdsChunk chunk : chunks) {
          if (chunk.packedSize() != 0) {
            AdmittedCodec.checkDecodeSize(codec, chunk.packedSize(), chunk.unpackedSize(), context);
          }
        }
      }

      @Override
      public AdmittedCodec.Cost maxRawBlockDecodeCost(AdmittedCodec admitted) {
        long maxHeap = 0;
        long maxNative = 0;
        for (EntryMetadata.DdsChunk chunk : chunks) {
          if (chunk.packedSize() != 0) {
            AdmittedCodec.Cost cost = admitted.decodeCost(chunk.packedSize(), chunk.unpackedSize());
            maxHeap = Math.max(maxHeap, cost.heapBytes());
            maxNative = Math.max(maxNative, cost.nativeBytes());
          }
        }
        return new AdmittedCodec.Cost(maxHeap, maxNative);
      }
    }
  }

  /** Returns detached structural evidence, including after the owned input has closed. */
  @Override
  public ArchiveInspection inspection() {
    return inspection;
  }

  /** Returns the validated long entry count without requiring a live backing handle. */
  @Override
  public long entryCount() {
    return entries.size();
  }

  /**
   * Returns the exact wire metadata bytes billed by {@link IndexSession} while loading this index,
   * including after the owned input has closed.
   */
  public long metadataBytes() {
    return metadataBytes;
  }

  /**
   * Retrieves a parent-bound capability while leaving its detached metadata independently usable.
   */
  @Override
  public ArchiveEntry entry(long ordinal) {
    synchronized (lifetime) {
      if (closed) throw new IllegalStateException("Archive is closed");
      if (ordinal < 0 || ordinal >= entries.size())
        throw new IndexOutOfBoundsException("Entry ordinal");
      StoredEntry stored = entries.get(Math.toIntExact(ordinal));
      return new ArchiveEntry() {
        /** Returns detached entry facts without extending the parent handle's lifetime. */
        @Override
        public EntryMetadata metadata() {
          return stored.metadata();
        }

        /** Atomically admits a fresh child against parent close. */
        @Override
        public EntryContent openContent() throws IOException {
          synchronized (lifetime) {
            if (closed) throw new ClosedChannelException();
            IoContext payloadContext = contentContext(stored);
            try {
              OpenPlan plan = prepareOpen(stored, payloadContext, false);
              ResourceBudget.Lease credit =
                  reserve(plan.cursorHeap(), plan.cursorNative(), payloadContext);
              return adoptContent(stored, credit, null, plan.codec(), payloadContext);
            } catch (ArchiveException failure) {
              throw contentFailure(ordinal, inspection.assessment(), failure);
            }
          }
        }
      };
    }
  }

  /**
   * Opens one entry for internal extraction, waiting on {@link #lifetime} when sibling cursors hold
   * releasable decode capacity and reserving raw-LZ4 cursor and decode leases atomically to avoid
   * two-phase deadlocks.
   *
   * <p>Unlike public {@link ArchiveEntry#openContent()}, this seam is package-private and driven by
   * a {@link Checkpoint} invoked strictly outside {@link #lifetime}. If capacity is exhausted while
   * no sibling cursor holds releasable credits, it fails immediately with {@code POLICY
   * io.resource-capacity}.
   *
   * @throws IndexOutOfBoundsException if {@code ordinal} is outside {@code [0, entryCount())}
   * @throws ClosedChannelException if the archive is closed before or while waiting
   * @throws ClosedByInterruptException if interrupted while waiting, restoring the interrupt flag
   *     without closing the shared archive
   * @throws ArchiveException for decoded-size, codec-dispatch, codec-capability, decoder-creation,
   *     or impossible-fit capacity failures
   * @throws IOException including any {@link StopSignal} raised by {@code checkpoint}
   */
  EntryContent openContent(long ordinal, Checkpoint checkpoint) throws IOException {
    Objects.requireNonNull(checkpoint, "checkpoint");
    StoredEntry stored;
    IoContext payloadContext;
    OpenPlan plan;
    synchronized (lifetime) {
      if (closed) throw new ClosedChannelException();
      if (ordinal < 0 || ordinal >= entries.size())
        throw new IndexOutOfBoundsException("Entry ordinal");
      stored = entries.get(Math.toIntExact(ordinal));
      payloadContext = contentContext(stored);
      try {
        plan = prepareOpen(stored, payloadContext, true);
      } catch (ArchiveException failure) {
        throw contentFailure(ordinal, inspection.assessment(), failure);
      }
    }

    while (true) {
      checkpoint.check();
      synchronized (lifetime) {
        if (closed) throw new ClosedChannelException();
        ResourceBudget.Lease cursorLease = null;
        ResourceBudget.Lease rawDecodeLease = null;
        try {
          cursorLease = reserve(plan.cursorHeap(), plan.cursorNative(), payloadContext);
          if (plan.rawCost() != null) {
            rawDecodeLease =
                reserve(plan.rawCost().heapBytes(), plan.rawCost().nativeBytes(), payloadContext);
          }
        } catch (ArchiveException capacity) {
          if (cursorLease != null) cursorLease.close();
          if (!isResourceCapacity(capacity) || children.isEmpty()) {
            throw contentFailure(ordinal, inspection.assessment(), capacity);
          }
          try {
            lifetime.wait(creditWaitMillis);
          } catch (InterruptedException interrupted) {
            Thread.currentThread().interrupt();
            throw new ClosedByInterruptException();
          }
          if (closed) throw new ClosedChannelException();
          continue;
        }
        try {
          return adoptContent(stored, cursorLease, rawDecodeLease, plan.codec(), payloadContext);
        } catch (ArchiveException failure) {
          throw contentFailure(ordinal, inspection.assessment(), failure);
        }
      }
    }
  }

  /**
   * Validated admission plan shared by public {@link ArchiveEntry#openContent()} and waitable
   * {@link #openContent(long, Checkpoint)}.
   */
  private record OpenPlan(
      AdmittedCodec codec, long cursorHeap, long cursorNative, AdmittedCodec.Cost rawCost) {}

  /**
   * Validates decoded size, optional eager raw-LZ4 block dispatch bounds, codec admission, and
   * overflow-checked cursor heap estimates; must run under {@link #lifetime} while the archive is
   * open.
   */
  private OpenPlan prepareOpen(StoredEntry stored, IoContext payloadContext, boolean eagerRawLz4)
      throws ArchiveException {
    if (stored.metadata().decodedSize() > limits.maxDecodedBytes()) {
      throw payloadContext.limit(
          "maxDecodedBytes",
          limits.maxDecodedBytes(),
          Long.toString(stored.metadata().decodedSize()));
    }
    if (eagerRawLz4 && stored.hasRawLz4Blocks()) {
      stored.checkRawDecodeSizes(payloadContext);
      AdmittedCodec codec = admitted(stored.codec(), payloadContext);
      long cursorHeap = addHeap(OPEN_CURSOR_HEAP_BYTES, stored.decodedCopyHeap(), payloadContext);
      return new OpenPlan(codec, cursorHeap, 0, stored.maxRawBlockDecodeCost(codec));
    }
    // The archive admits each codec the first time a cursor needs it (inheriting IndexSession's
    // admitted codecs). A BSA frame pins its provider here before its credit is reserved, so the
    // credit charges the decoder that will run. On the lazy public path, raw LZ4 defers admission
    // to first block decode in read() so single-threaded callers only charge the decoded copy at
    // open; each raw decode's working set is reserved transiently in decodeRawLz4.
    AdmittedCodec codec =
        stored.codec().decodesWholeBlocks() ? null : admitted(stored.codec(), payloadContext);
    AdmittedCodec.Cost openCost =
        codec == null ? new AdmittedCodec.Cost(0, 0) : stored.openDecodeCost(codec);
    long cursorHeap =
        addHeap(
            addHeap(OPEN_CURSOR_HEAP_BYTES, stored.decodedCopyHeap(), payloadContext),
            openCost.heapBytes(),
            payloadContext);
    return new OpenPlan(codec, cursorHeap, openCost.nativeBytes(), null);
  }

  /**
   * Constructs and registers a new cursor under {@link #lifetime}, releasing its reserved leases
   * and waking parked credit waiters if decoder creation fails.
   */
  private Content adoptContent(
      StoredEntry stored,
      ResourceBudget.Lease cursorLease,
      ResourceBudget.Lease rawDecodeLease,
      AdmittedCodec codec,
      IoContext payloadContext)
      throws ArchiveException {
    Content content;
    try {
      content = new Content(stored, cursorLease, rawDecodeLease, codec, payloadContext);
    } catch (Throwable failure) {
      if (rawDecodeLease != null) rawDecodeLease.close();
      cursorLease.close();
      lifetime.notifyAll();
      throw failure;
    }
    children.add(content);
    return content;
  }

  /**
   * Returns {@code codec} admitted for this archive's cursors, admitting it the first time any
   * cursor needs it. A failed admission is not remembered, so every later attempt fails again at
   * its own entry's {@code context}.
   *
   * <p>Takes {@link #lifetime}, which callers may already hold. Admission can load the portable
   * provider's library, but it never reads the input, so the lifetime lock's rule still holds.
   *
   * @throws ArchiveException {@code CAPABILITY codec.unavailable} when no LZ4 provider can be
   *     admitted
   */
  private AdmittedCodec admitted(PayloadCodec codec, IoContext context) throws ArchiveException {
    synchronized (lifetime) {
      return codecs.admit(codec, context);
    }
  }

  /** Returns how many codec admissions this archive has performed; a test seam. */
  int codecAdmissions() {
    synchronized (lifetime) {
      return codecs.admissions();
    }
  }

  /**
   * Sums nonnegative heap estimates against the archive's budget, relocating any signed-long
   * overflow onto {@code location}.
   */
  private long addHeap(long left, long right, IoContext location) throws ArchiveException {
    try {
      return budget.addHeap(left, right);
    } catch (ArchiveException capacity) {
      throw location.relocated(capacity);
    }
  }

  /** Returns whether {@code failure} is a retryable budget exhaustion capacity fault. */
  private static boolean isResourceCapacity(ArchiveException failure) {
    return failure.kind() == FailureKind.POLICY
        && failure
            .primaryFailure()
            .diagnosticIdentifier()
            .equals(Optional.of("io.resource-capacity"));
  }

  /**
   * Reserves cursor or decode credits from the archive's budget, relocating any capacity failure
   * onto {@code location} so its operation, phase, ordinal, and entry display name match the
   * failing entry.
   */
  private ResourceBudget.Lease reserve(long heapBytes, long nativeBytes, IoContext location)
      throws ArchiveException {
    try {
      return budget.reserve(heapBytes, nativeBytes, 0, 0);
    } catch (ArchiveException capacity) {
      throw location.relocated(capacity);
    }
  }

  /**
   * Retains structural or prior validation evidence on an entry-scoped failure and records a
   * corrupt payload as REJECTED at {@code ordinal} without mutating the detached structural
   * assessment. Non-FORMAT failures make no new content-validity claim.
   */
  private ArchiveException contentFailure(
      long ordinal, ArchiveAssessment prior, ArchiveException cause) {
    FailureRetention retention = new FailureRetention(limits, contentOperation());
    retention.assessment(prior);
    retention.accept(cause);
    if (cause.kind() == FailureKind.FORMAT) {
      retention.latestAssessment(
          new ArchiveAssessment(
              ArchiveDisposition.REJECTED,
              new ValidationExtent.Payloads(Set.of(ordinal)),
              retention.diagnostics()));
    }
    return retention.finish(List.of());
  }

  /**
   * Creates the consumer-thread operation location for entry-scoped open and read failures,
   * carrying the entry's display name alongside the archive path and role.
   */
  private IoContext contentContext(StoredEntry stored) {
    return new IoContext(
        context.role(),
        context.path(),
        Optional.of(stored.metadata().displayName()),
        contentOperation(),
        OperationPhase.PROCESSING,
        OptionalLong.of(stored.metadata().ordinal()));
  }

  /**
   * Public query children are separate operations; mutation children belong to their invocation.
   */
  private Operation contentOperation() {
    return context.operation() == Operation.PACK || context.operation() == Operation.EXTRACT
        ? context.operation()
        : Operation.READ_CONTENT;
  }

  /**
   * Invalidates children and closes the shared handle before releasing per-mode codec state, so an
   * in-flight streaming decoder blocked in {@link #input} unblocks before its synchronized {@code
   * close()} runs; concurrent closers observe completed cleanup, and any parked credit waiter wakes
   * immediately even if closing {@link #input} fails.
   */
  @Override
  public void close() throws IOException {
    synchronized (lifetime) {
      if (closed) return;
      closed = true;
      for (Content child : children) {
        child.open = false;
      }
      try {
        input.close();
      } finally {
        try {
          for (Content child : children) {
            child.release();
          }
          children.clear();
        } finally {
          try {
            budget.close();
          } finally {
            lifetime.notifyAll();
          }
        }
      }
    }
  }

  /** Selects and initializes the per-mode decode cursor state for an indexed entry. */
  private CursorMode openMode(
      StoredEntry stored,
      AdmittedCodec codec,
      ResourceBudget.Lease credit,
      ResourceBudget.Lease rawDecodeLease,
      IoContext payloadContext)
      throws ArchiveException {
    return switch (stored) {
      case StoredEntry.Span span ->
          switch (span.codec()) {
            case STORED -> new StoredSpan(span, payloadContext);
            case ZLIB, BSA_LZ4_FRAME -> new StreamingSpan(span, codec, credit, payloadContext);
            case LZ4_RAW -> new RawLz4Span(span, codec, rawDecodeLease, payloadContext);
          };
      case StoredEntry.Dds dds -> new DdsCursor(dds, codec, credit, rawDecodeLease, payloadContext);
    };
  }

  /** Byte extent of one whole-block raw-LZ4 span or packed DDS chunk. */
  private record RawBlock(long offset, long streamSize, long decodedSize) {}

  /**
   * Mutable raw-LZ4 block state shared by {@link RawLz4Span} and {@link DdsCursor}.
   *
   * <p>Owns the optional pre-reserved decode lease (waitable extraction path) and the currently
   * decoded block buffer; both fields are guarded by {@link #lifetime} so cursor or parent close
   * releases them deterministically.
   */
  private final class RawBlockState {
    private final PayloadCodec codec;
    private final AdmittedCodec preAdmitted;
    private final IoContext payloadContext;
    private ResourceBudget.Lease decodeLease;
    private ByteBuffer decoded;

    private RawBlockState(
        PayloadCodec codec,
        AdmittedCodec preAdmitted,
        ResourceBudget.Lease decodeLease,
        IoContext payloadContext) {
      this.codec = codec;
      this.preAdmitted = preAdmitted;
      this.decodeLease = decodeLease;
      this.payloadContext = payloadContext;
    }

    /**
     * Serves the next bounded window of {@code block} into {@code destination}, decoding the block
     * on first access and optionally releasing the pre-reserved decode lease immediately after
     * decoding completes.
     */
    private int readWindow(
        Content content, RawBlock block, ByteBuffer destination, boolean releaseLeaseAfterDecode)
        throws IOException {
      ByteBuffer current;
      ResourceBudget.Lease borrowed;
      synchronized (lifetime) {
        content.requireOpenForCompletion();
        current = decoded;
        borrowed = current == null ? decodeLease : null;
      }
      if (current == null) {
        try {
          current = decodeRawLz4(content, this, block, borrowed);
        } finally {
          if (borrowed != null && releaseLeaseAfterDecode) {
            synchronized (lifetime) {
              if (decodeLease != null) {
                decodeLease.close();
                decodeLease = null;
                lifetime.notifyAll();
              }
            }
          }
        }
        synchronized (lifetime) {
          content.requireOpenForCompletion();
          decoded = current;
        }
      }
      return copyDecoded(current, destination);
    }

    /** Discards the exhausted decoded buffer and verifies the cursor remained open. */
    private void clearDecoded(Content content) throws AsynchronousCloseException {
      synchronized (lifetime) {
        decoded = null;
        content.requireOpenForCompletion();
      }
    }

    /** Releases any retained decode lease and decoded buffer under {@link #lifetime}. */
    private void release() {
      if (decodeLease != null) {
        decodeLease.close();
        decodeLease = null;
      }
      decoded = null;
    }
  }

  /**
   * Decodes one exact raw-LZ4 block into the heap credit owned by {@code content}.
   *
   * <p>When {@code preReserved} is non-null (waitable extraction path), size validation, codec
   * admission, and the whole-block decode lease were already reserved atomically at open, so this
   * call borrows {@code preReserved} without a second budget reservation. When {@code preReserved}
   * is null (lazy public path), the raw codec is admitted on first raw decode and its working set
   * is reserved transiently under {@link #lifetime} for this call only.
   */
  private ByteBuffer decodeRawLz4(
      Content content, RawBlockState state, RawBlock block, ResourceBudget.Lease preReserved)
      throws IOException {
    if (preReserved == null) {
      AdmittedCodec.checkDecodeSize(
          state.codec, block.streamSize(), block.decodedSize(), state.payloadContext);
    }
    ByteBuffer decoded = ByteBuffer.allocate(Math.toIntExact(block.decodedSize()));
    Checkpoint interruption =
        () -> {
          if (Thread.currentThread().isInterrupted()) throw new ClosedByInterruptException();
        };
    // On the lazy public path: admission, then interruption, then the charge, so a capability
    // failure or an interrupt still wins over capacity exhaustion.
    AdmittedCodec raw =
        state.preAdmitted != null ? state.preAdmitted : admitted(state.codec, state.payloadContext);
    interruption.check();
    ResourceBudget.Lease transientLease = null;
    ResourceBudget.Lease lease;
    if (preReserved != null) {
      lease = preReserved;
    } else {
      AdmittedCodec.Cost cost = raw.decodeCost(block.streamSize(), block.decodedSize());
      synchronized (lifetime) {
        content.requireOpenForCompletion();
        transientLease = reserve(cost.heapBytes(), cost.nativeBytes(), state.payloadContext);
      }
      lease = transientLease;
    }
    try {
      raw.decode(
          (relative, bytes) ->
              input.readExact(Math.addExact(block.offset(), relative), bytes, state.payloadContext),
          block.streamSize(),
          block.decodedSize(),
          (relative, bytes) -> {
            if (relative != decoded.position())
              throw state.payloadContext.failure(
                  FailureKind.INTERNAL, "codec.nonsequential-output", null);
            decoded.put(bytes);
          },
          interruption,
          lease,
          state.payloadContext);
    } finally {
      if (transientLease != null) {
        synchronized (lifetime) {
          transientLease.close();
          lifetime.notifyAll();
        }
      }
    }
    return decoded.flip();
  }

  /**
   * Serves the next bounded window of {@code decoded} into {@code destination}, which has room.
   * Window copying is cursor logic, shared by {@link RawLz4Span} and {@link DdsCursor}.
   *
   * @return the bytes copied, or -1 once the decoded block is exhausted
   */
  private static int copyDecoded(ByteBuffer decoded, ByteBuffer destination) {
    if (!decoded.hasRemaining()) return -1;
    int count = Math.min(destination.remaining(), decoded.remaining());
    ByteBuffer window = decoded.slice();
    window.limit(count);
    destination.put(window);
    decoded.position(decoded.position() + count);
    return count;
  }

  /**
   * Independent sequential cursor shell owning serialization, close linearization, terminal EOF
   * publication, and budget release; per-mode decode state lives in {@link CursorMode}.
   */
  private final class Content implements EntryContent {
    private final long ordinal;
    private final ResourceBudget.Lease credit;
    private final CursorMode mode;
    private final Object reads = new Object();
    private boolean open = true;
    private volatile ArchiveAssessment assessment;

    /**
     * Adopts reserved credits and initializes the entry's per-mode decode state.
     *
     * @param rawDecodeLease pre-reserved whole-block decode lease on the waitable path, or null on
     *     the lazy public path
     * @param codec the codec openContent admitted, or null for lazy raw LZ4
     * @param payloadContext the entry-scoped location for every failure from this cursor
     * @throws ArchiveException if a streaming decoder cannot be created
     */
    private Content(
        StoredEntry stored,
        ResourceBudget.Lease credit,
        ResourceBudget.Lease rawDecodeLease,
        AdmittedCodec codec,
        IoContext payloadContext)
        throws ArchiveException {
      this.ordinal = stored.metadata().ordinal();
      this.credit = credit;
      this.mode = openMode(stored, codec, credit, rawDecodeLease, payloadContext);
    }

    /** Returns terminal EOF evidence when established, retaining it after any subsequent close. */
    @Override
    public Optional<ArchiveAssessment> assessment() {
      return Optional.ofNullable(assessment);
    }

    /** Observes child validity under the same lock that linearizes parent and child close. */
    @Override
    public boolean isOpen() {
      synchronized (lifetime) {
        return open;
      }
    }

    /**
     * Serializes reads of this cursor, while allowing independent sibling reads and parent close.
     */
    @Override
    public int read(ByteBuffer destination) throws IOException {
      Objects.requireNonNull(destination);
      synchronized (reads) {
        synchronized (lifetime) {
          if (!open || closed) throw new ClosedChannelException();
        }
        try {
          if (Thread.currentThread().isInterrupted()) {
            // Even an empty stored entry must not hide a caller-interrupted shared-input lifetime.
            throw new ClosedByInterruptException();
          }
          if (destination.isReadOnly()) throw new java.nio.ReadOnlyBufferException();
          return mode.read(this, destination);
        } catch (ClosedByInterruptException cause) {
          try {
            OwnedArchive.this.close();
          } catch (IOException cleanup) {
            cause.addSuppressed(cleanup);
          }
          throw cause;
        } catch (ClosedChannelException cause) {
          synchronized (lifetime) {
            if (!input.isOpen()) OwnedArchive.this.close();
          }
          throw new AsynchronousCloseException();
        } catch (ArchiveException cause) {
          synchronized (lifetime) {
            // Failed provider completions must honor the same close decision as successful reads.
            if (!open || closed) throw new AsynchronousCloseException();
            close();
            throw contentFailure(
                ordinal, assessment == null ? inspection.assessment() : assessment, cause);
          }
        }
      }
    }

    /**
     * Requires both this cursor and its parent archive to remain open; must be called under {@link
     * #lifetime}.
     */
    private void requireOpenForCompletion() throws AsynchronousCloseException {
      if (!open || closed) throw new AsynchronousCloseException();
    }

    /** Records terminal payload validation evidence once under {@link #lifetime} and returns -1. */
    private int publishEof() {
      if (assessment == null) {
        assessment =
            new ArchiveAssessment(
                inspection.assessment().disposition(),
                new ValidationExtent.Payloads(Set.of(ordinal)),
                inspection.assessment().diagnostics());
      }
      return -1;
    }

    /**
     * Linearizes decoder completion, EOF evidence, and parent close at one publication boundary.
     */
    private int publishRead(int count) throws AsynchronousCloseException {
      synchronized (lifetime) {
        requireOpenForCompletion();
        return count < 0 ? publishEof() : count;
      }
    }

    /** Releases this cursor's mode state and budget lease under {@link #lifetime}. */
    private void release() {
      open = false;
      mode.release();
      credit.close();
    }

    /**
     * Releases this cursor alone and wakes any extraction thread awaiting freed decode credits; it
     * never closes the shared input or creates an EOF assessment.
     */
    @Override
    public void close() {
      synchronized (lifetime) {
        boolean wasOpen = open;
        children.remove(this);
        release();
        if (wasOpen) lifetime.notifyAll();
      }
    }
  }

  /**
   * Per-mode sequential decode state owned by one {@link Content} cursor.
   *
   * <p>Every {@link #read} call runs under the owning cursor's {@code reads} lock and must never
   * hold {@link #lifetime} across an input read or decode call. {@link #release} always runs under
   * {@link #lifetime} from {@link Content#close()} or {@link OwnedArchive#close()}.
   */
  private sealed interface CursorMode permits StoredSpan, StreamingSpan, RawLz4Span, DdsCursor {
    /**
     * Reads the next bounded window into {@code destination}, linearizing completion and terminal
     * EOF evidence with close through {@code content}.
     */
    int read(Content content, ByteBuffer destination) throws IOException;

    /**
     * Releases any live decoder or decoded buffer owned by this mode; called under {@link
     * #lifetime} and idempotent.
     */
    void release();
  }

  /** Copies bounded windows from an uncompressed single-span entry. */
  private final class StoredSpan implements CursorMode {
    private final StoredEntry.Span span;
    private final IoContext payloadContext;
    private long position;

    private StoredSpan(StoredEntry.Span span, IoContext payloadContext) {
      this.span = span;
      this.payloadContext = payloadContext;
    }

    @Override
    public int read(Content content, ByteBuffer destination) throws IOException {
      int count =
          (int)
              Math.min(
                  Math.min(destination.remaining(), ExactIo.WINDOW_BYTES),
                  span.metadata().decodedSize() - position);
      ByteBuffer window = destination.slice();
      window.limit(count);
      if (count > 0) {
        input.readExact(Math.addExact(span.offset(), position), window, payloadContext);
      }
      synchronized (lifetime) {
        // Completion and close share a linearization point even if the native read succeeded.
        content.requireOpenForCompletion();
        if (!destination.hasRemaining()) return 0;
        if (count == 0) return content.publishEof();
        position += count;
        destination.position(destination.position() + count);
        return count;
      }
    }

    @Override
    public void release() {
      // Stored spans hold no decoder or decoded buffer beyond the cursor's base lease.
    }
  }

  /** Streams one compressed single-span entry (zlib or versioned BSA LZ4 frame). */
  private final class StreamingSpan implements CursorMode {
    private PayloadDecoder decoder;

    private StreamingSpan(
        StoredEntry.Span span,
        AdmittedCodec codec,
        ResourceBudget.Lease credit,
        IoContext payloadContext)
        throws ArchiveException {
      this.decoder =
          codec.decoder(
              (offset, bytes) ->
                  input.readExact(Math.addExact(span.offset(), offset), bytes, payloadContext),
              span.streamSize(),
              span.metadata().decodedSize(),
              credit,
              payloadContext);
    }

    @Override
    public int read(Content content, ByteBuffer destination) throws IOException {
      PayloadDecoder current;
      synchronized (lifetime) {
        content.requireOpenForCompletion();
        current = decoder;
      }
      return content.publishRead(current.read(destination));
    }

    @Override
    public void release() {
      if (decoder != null) {
        decoder.close();
        decoder = null;
      }
    }
  }

  /** Decodes a single raw-LZ4 span on first read and serves bounded windows from its heap copy. */
  private final class RawLz4Span implements CursorMode {
    private final RawBlock block;
    private final RawBlockState rawBlock;

    private RawLz4Span(
        StoredEntry.Span span,
        AdmittedCodec preAdmitted,
        ResourceBudget.Lease rawDecodeLease,
        IoContext payloadContext) {
      this.block = new RawBlock(span.offset(), span.streamSize(), span.metadata().decodedSize());
      this.rawBlock = new RawBlockState(span.codec(), preAdmitted, rawDecodeLease, payloadContext);
    }

    @Override
    public int read(Content content, ByteBuffer destination) throws IOException {
      if (!destination.hasRemaining()) return content.publishRead(0);
      return content.publishRead(rawBlock.readWindow(content, block, destination, true));
    }

    @Override
    public void release() {
      rawBlock.release();
    }
  }

  /**
   * Streams a generated DDS header followed by independently decoded texture chunks: packed raw-LZ4
   * chunks decode whole into a per-chunk buffer, while packed zlib and stored chunks stream through
   * one per-chunk decoder created and closed under {@link #lifetime}.
   */
  private final class DdsCursor implements CursorMode {
    private final StoredEntry.Dds entry;
    private final AdmittedCodec codec;
    private final ResourceBudget.Lease credit;
    private final IoContext payloadContext;
    private final int lastPackedChunkIndex;
    private final RawBlockState rawBlock;
    private int headerPosition;
    private int chunkIndex;
    private PayloadDecoder decoder;

    private DdsCursor(
        StoredEntry.Dds entry,
        AdmittedCodec codec,
        ResourceBudget.Lease credit,
        ResourceBudget.Lease rawDecodeLease,
        IoContext payloadContext) {
      this.entry = entry;
      this.codec = codec;
      this.credit = credit;
      this.payloadContext = payloadContext;
      int lastPacked = -1;
      if (entry.codec().decodesWholeBlocks()) {
        List<EntryMetadata.DdsChunk> chunks = entry.chunks();
        for (int index = 0; index < chunks.size(); index++) {
          if (chunks.get(index).packedSize() != 0) lastPacked = index;
        }
        this.rawBlock = new RawBlockState(entry.codec(), codec, rawDecodeLease, payloadContext);
      } else {
        this.rawBlock = null;
      }
      this.lastPackedChunkIndex = lastPacked;
    }

    @Override
    public int read(Content content, ByteBuffer destination) throws IOException {
      return content.publishRead(readDds(content, destination));
    }

    /** Serves header bytes first, then advances sequentially across texture chunks. */
    private int readDds(Content content, ByteBuffer destination) throws IOException {
      if (!destination.hasRemaining()) return 0;
      byte[] header = entry.header();
      if (headerPosition < header.length) {
        int count = Math.min(destination.remaining(), header.length - headerPosition);
        destination.put(header, headerPosition, count);
        headerPosition += count;
        return count;
      }
      List<EntryMetadata.DdsChunk> chunks = entry.chunks();
      while (chunkIndex < chunks.size()) {
        EntryMetadata.DdsChunk chunk = chunks.get(chunkIndex);
        int count =
            chunk.packedSize() > 0 && entry.codec().decodesWholeBlocks()
                ? readRawChunk(content, chunk, destination)
                : readStreamingChunk(content, chunk, destination);
        if (count >= 0) return count;
        chunkIndex++;
      }
      return -1;
    }

    /** Decodes one packed raw-LZ4 DDS chunk once and copies bounded windows until exhausted. */
    private int readRawChunk(Content content, EntryMetadata.DdsChunk chunk, ByteBuffer destination)
        throws IOException {
      RawBlock block =
          new RawBlock(chunk.payloadOffset(), chunk.packedSize(), chunk.unpackedSize());
      int count =
          rawBlock.readWindow(content, block, destination, chunkIndex == lastPackedChunkIndex);
      if (count >= 0) return count;
      rawBlock.clearDecoded(content);
      return -1;
    }

    /** Streams one packed zlib or stored DDS chunk through a live decoder guarded by lifetime. */
    private int readStreamingChunk(
        Content content, EntryMetadata.DdsChunk chunk, ByteBuffer destination) throws IOException {
      // A stored chunk holds its unpacked bytes verbatim, whatever the entry's codec.
      AdmittedCodec chunkCodec =
          chunk.packedSize() > 0 ? codec : admitted(PayloadCodec.STORED, payloadContext);
      PayloadDecoder current;
      synchronized (lifetime) {
        // Decoder creation shares close's lock so parent close cannot miss new native state.
        content.requireOpenForCompletion();
        if (decoder == null) {
          decoder =
              chunkCodec.decoder(
                  (offset, bytes) ->
                      input.readExact(
                          Math.addExact(chunk.payloadOffset(), offset), bytes, payloadContext),
                  chunk.packedSize(),
                  chunk.unpackedSize(),
                  credit,
                  payloadContext);
        }
        current = decoder;
      }
      int count = current.read(destination);
      if (count >= 0) return count;
      synchronized (lifetime) {
        if (decoder != null) {
          decoder.close();
          decoder = null;
        }
        content.requireOpenForCompletion();
      }
      return -1;
    }

    @Override
    public void release() {
      if (decoder != null) {
        decoder.close();
        decoder = null;
      }
      if (rawBlock != null) {
        rawBlock.release();
      }
    }
  }
}

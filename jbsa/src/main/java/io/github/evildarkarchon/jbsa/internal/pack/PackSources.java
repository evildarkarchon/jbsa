package io.github.evildarkarchon.jbsa.internal.pack;

import io.github.evildarkarchon.jbsa.*;
import io.github.evildarkarchon.jbsa.internal.io.*;
import java.io.IOException;
import java.nio.ByteBuffer;
import java.nio.channels.ReadableByteChannel;
import java.nio.charset.Charset;
import java.nio.file.*;
import java.nio.file.attribute.BasicFileAttributes;
import java.util.*;

/** Complete source discovery and ordered overlays, before any payload factory is invoked. */
public final class PackSources {
  private PackSources() {}

  /**
   * Consumes one planned source at its logical processing slot, structuring raw consumption I/O
   * faults while passing structured failures and stop signals through unchanged.
   *
   * @param context the entry's PROCESSING location, at its source (ADR-0006)
   */
  static void consume(Entry entry, Reader reader, IoContext context) throws IOException {
    if (entry.payload == null) throw new IllegalStateException("Entry carries no payload");
    try {
      entry.payload.consume(reader, context);
    } catch (IOException failure) {
      // A reader's checkpoint stop or an already structured failure comes back unchanged from the
      // entry.
      throw context.structure(failure);
    }
  }

  /**
   * Plans names under a format-selected encoding while retaining Unicode overlay identity. The
   * format writer must still validate encoded-byte qualification and wire-name aliases.
   */
  static List<Entry> plan(
      PackRequest request, OperationSession operation, ResourceBudget budget, Charset encoding)
      throws IOException {
    Map<NormalizedNameIdentity, Entry> overlay = new LinkedHashMap<>();
    boolean omitUnusable = request.options().unusableSources() == PackOptions.UnusableSources.OMIT;
    for (PackSource source : request.sources()) {
      operation.checkpoint(OperationPhase.PREFLIGHT, OptionalLong.empty());
      if (source instanceof PackSource.GeneratedEntry generated) {
        admit(
            entry(
                generated.name(),
                generated.length(),
                (reader, processing) -> consumeGenerated(generated, reader, processing, operation),
                IoContext.generated(generated.name(), Operation.PACK),
                encoding),
            overlay,
            request,
            operation,
            budget);
      } else if (source instanceof PackSource.NamedFile named) {
        Path path = named.path().toAbsolutePath().normalize();
        rejectOutput(path, request.destination(), IoContext.source(path, Operation.PACK));
        admit(
            loose(named.name(), SourceFile.plan(path), encoding),
            overlay,
            request,
            operation,
            budget);
      } else if (source instanceof PackSource.DetectedPath detected) {
        Path path = detected.path().toAbsolutePath().normalize();
        // Each check is located at the path it examined, here the detected root itself.
        IoContext context = IoContext.source(path, Operation.PACK);
        rejectOutput(path, request.destination(), context);
        PathIdentity.Snapshot shape;
        try {
          shape = PathIdentity.inspect(path, context);
        } catch (ArchiveException failure) {
          if (omitUnusable && failure.kind() == FailureKind.SOURCE) continue;
          throw failure;
        }
        if (shape == null || shape.indirection()) {
          if (omitUnusable) continue;
          throw context.roleFailure("source.not-regular", null);
        }
        if (shape.directory()) {
          List<Entry> discovered = new ArrayList<>();
          boolean rootUnreadable;
          try {
            rootUnreadable =
                walk(path, discovered, request, operation, budget, encoding, omitUnusable);
          } catch (IOException failure) {
            // A raw tree-walk fault, such as an unreadable directory, is SOURCE at the walked root.
            throw context.structure(failure);
          }
          if (rootUnreadable) continue;
          discovered.sort(
              Comparator.comparing((Entry entry) -> entry.identity().value())
                  .thenComparing(Entry::displayName));
          for (Entry entry : discovered)
            if (included(entry.displayName, request.options())) overlay.put(entry.identity, entry);
        } else if (shape.regular()) {
          SourceFile stable = SourceFile.fromSnapshot(path, shape);
          ArchiveDetection detection;
          try {
            detection = detectSource(context);
          } catch (ArchiveException failure) {
            if (omitUnusable && failure.kind() == FailureKind.SOURCE) continue;
            throw failure;
          }
          if (detection.status() == DetectionStatus.UNRECOGNIZED) {
            admit(
                loose(path.getFileName().toString(), stable, encoding),
                overlay,
                request,
                operation,
                budget);
          } else {
            OwnedArchive opened;
            try {
              opened =
                  ArchiveReaders.open(
                      path,
                      new OpenOptions(
                          request.compatibilityProfile(),
                          request.resourceLimits(),
                          Optional.empty()),
                      Operation.PACK,
                      request.diagnosticPolicy());
            } catch (ArchiveException failure) {
              if (omitUnusable && isOmissibleArchiveFailure(failure.kind())) continue;
              throw failure;
            }
            try (OwnedArchive archive = opened) {
              operation.assessment(archive.inspection().assessment());
              // Each closed source index releases its own memory, while parsed metadata remains
              // charged to this pack invocation even when all its entries are later overlaid.
              budget.consumedMetadata(archive.metadataBytes());
              for (long ordinal = 0; ordinal < archive.entryCount(); ordinal++) {
                EntryMetadata metadata = archive.entry(ordinal).metadata();
                if (metadata.normalizedNameIdentity().isEmpty())
                  throw context.failure(FailureKind.POLICY, "pack.invalid-encode-name", null);
                long selected = ordinal;
                admit(
                    entry(
                        metadata.displayName(),
                        metadata.decodedSize(),
                        (reader, processing) ->
                            stable.consume(
                                ignored -> {
                                  try (OpenArchive reopened =
                                          ArchiveReaders.open(
                                              processing,
                                              new OpenOptions(
                                                  request.compatibilityProfile(),
                                                  request.resourceLimits(),
                                                  Optional.empty()),
                                              request.diagnosticPolicy());
                                      EntryContent content =
                                          reopened.entry(selected).openContent()) {
                                    reader.read(content);
                                  }
                                  return null;
                                },
                                processing),
                        context,
                        encoding),
                    overlay,
                    request,
                    operation,
                    budget);
              }
            }
          }
        } else if (!omitUnusable) {
          throw context.roleFailure("source.not-regular", null);
        }
      }
    }
    return new ArrayList<>(overlay.values());
  }

  /**
   * Reads bounded selector bytes for one detected regular file under Operation.PACK without
   * following a final-component indirection.
   */
  private static ArchiveDetection detectSource(IoContext context) throws IOException {
    ByteBuffer prefix;
    try (ArchiveInput source = ArchiveInput.openSource(context)) {
      prefix = ByteBuffer.allocate((int) Math.min(36L, source.size()));
      source.readExact(0, prefix);
    } catch (IOException cause) {
      throw context.structure(cause);
    }
    return Detection.recognize(Arrays.copyOf(prefix.array(), prefix.position()));
  }

  /**
   * Whether an archive-open failure marks an unusable archive source under UnusableSources.OMIT.
   */
  private static boolean isOmissibleArchiveFailure(FailureKind kind) {
    return kind == FailureKind.SOURCE
        || kind == FailureKind.FORMAT
        || kind == FailureKind.UNSUPPORTED;
  }

  /**
   * Discovers one directory root's regular files. Each file is planned as a loose source at its own
   * path; structured failures and stop signals pass through, and a raw walk fault reaches the
   * caller, which locates it at the root. Under {@code omitUnusable}, a failure to open or list the
   * declared root itself (before any descendant is accounted) returns {@code true} so the caller
   * omits the root instead of failing.
   */
  private static boolean walk(
      Path root,
      List<Entry> discovered,
      PackRequest request,
      OperationSession operation,
      ResourceBudget budget,
      Charset encoding,
      boolean omitUnusable)
      throws IOException {
    boolean[] rootUnreadable = {false};
    Files.walkFileTree(
        root,
        new SimpleFileVisitor<>() {
          /** Omits directory indirections before any descendants can enter the source plan. */
          @Override
          public FileVisitResult preVisitDirectory(Path directory, BasicFileAttributes attributes)
              throws IOException {
            operation.checkpoint(OperationPhase.PREFLIGHT, OptionalLong.empty());
            var current =
                PathIdentity.inspect(directory, IoContext.source(directory, Operation.PACK));
            return current != null && current.directory() && !current.indirection()
                ? FileVisitResult.CONTINUE
                : FileVisitResult.SKIP_SUBTREE;
          }

          /** Admits only no-follow regular files after output exclusion and resource accounting. */
          @Override
          public FileVisitResult visitFile(Path file, BasicFileAttributes attributes)
              throws IOException {
            if (PublicationTransaction.isArchivePart(file, request.destination()))
              return FileVisitResult.CONTINUE;
            var current = PathIdentity.inspect(file, IoContext.source(file, Operation.PACK));
            if (current != null && current.regular() && !current.indirection()) {
              Entry entry =
                  loose(
                      root.relativize(file).toString(),
                      SourceFile.fromSnapshot(file, current),
                      encoding);
              // Count candidates before retaining them, even if a later overlay replaces
              // them.
              account(entry, operation, budget);
              discovered.add(entry);
            }
            return FileVisitResult.CONTINUE;
          }

          /**
           * Omits only a root open/list failure before any descendant is accounted; descendant
           * faults always propagate.
           */
          @Override
          public FileVisitResult visitFileFailed(Path file, IOException exc) throws IOException {
            if (omitUnusable && file.equals(root) && discovered.isEmpty()) {
              rootUnreadable[0] = true;
              return FileVisitResult.TERMINATE;
            }
            return super.visitFileFailed(file, exc);
          }
        });
    return rootUnreadable[0];
  }

  /**
   * Settles transferred generated channels explicitly so close errors remain structured evidence. A
   * read and a close failure fold into one failure for the caller to throw.
   *
   * @param processing the entry's PROCESSING location: a generated source has no path, so it is
   *     located by its entry ordinal and name
   * @param operation the pack's session, which takes a close failure directly when the read was
   *     stopped by the session, because the stop signal carries no evidence to fold it into
   */
  private static void consumeGenerated(
      PackSource.GeneratedEntry generated,
      Reader reader,
      IoContext processing,
      OperationSession operation)
      throws IOException {
    ReadableByteChannel channel = null;
    Throwable read = null;
    try {
      channel = generated.contentFactory().open();
      if (channel == null) throw processing.roleFailure("source.invalid-channel", null);
      reader.read(channel);
    } catch (IOException | RuntimeException | Error failure) {
      read = failure;
    }
    List<ArchiveException> cleanup = new ArrayList<>(1);
    if (channel != null) {
      try {
        channel.close();
      } catch (IOException | RuntimeException | AssertionError failure) {
        cleanup.add(processing.at(OperationPhase.CLEANUP).structure(failure));
      }
    }
    if (read == null) {
      if (!cleanup.isEmpty()) throw cleanup.getFirst();
      return;
    }
    if (read instanceof OperationStopped stopped) {
      // The session's stop has no evidence to fold the close failure into, so it goes straight in.
      cleanup.forEach(operation::accept);
      throw stopped;
    }
    // A worker's stop carries the close failure to its runner; anything else folds with it.
    throw processing.settle(read, cleanup);
  }

  /** Rejects explicit output aliases before source detection or archive expansion. */
  private static void rejectOutput(Path source, Path target, IoContext context)
      throws ArchiveException {
    if (PublicationTransaction.isArchivePart(source, target))
      throw context.failure(FailureKind.POLICY, "source.output-overlap", null);
  }

  /** Wraps one planned loose source with revalidated, bounded, deny-write consumption. */
  private static Entry loose(String name, SourceFile source, Charset encoding)
      throws ArchiveException {
    return entry(
        name,
        source.size(),
        (reader, processing) ->
            source.consume(
                input -> {
                  reader.read(PayloadWindows.channel(input::readExact, 0, input.size()));
                  return null;
                },
                processing),
        IoContext.source(source.path(), Operation.PACK),
        encoding);
  }

  /**
   * Normalizes and admits an eligible Unicode name under the selected encoding before it can
   * participate in an overlay.
   *
   * @param location the entry's source location, which also locates a name it cannot encode
   */
  private static Entry entry(
      String name, long size, Payload payload, IoContext location, Charset encoding)
      throws ArchiveException {
    var identity = NormalizedNameIdentity.from(name, encoding);
    if (identity.isEmpty())
      throw location.failure(FailureKind.POLICY, "pack.invalid-encode-name", null);
    return new Entry(name, identity.orElseThrow(), size, payload, location);
  }

  /** Counts source candidates before filtering or replacement, then admits a matching entry. */
  private static void admit(
      Entry entry,
      Map<NormalizedNameIdentity, Entry> overlay,
      PackRequest request,
      OperationSession operation,
      ResourceBudget budget)
      throws IOException {
    account(entry, operation, budget);
    if (included(entry.displayName, request.options())) overlay.put(entry.identity, entry);
  }

  /** Reserves candidate objects and identity metadata before growing the source plan. */
  private static void account(Entry entry, OperationSession operation, ResourceBudget budget)
      throws IOException {
    operation.advance(ProgressMetric.ENTRIES, 1);
    budget.reserve(512L + entry.identity.value().length() * 8L, 0, 0, 0);
  }

  /** Applies union masks to the complete basename using locale-independent ASCII folding. */
  private static boolean included(String name, PackOptions options) {
    if (options.inclusionMasks().isEmpty()) return true;
    String mapped = name.replace('/', '\\');
    String basename = mapped.substring(mapped.lastIndexOf('\\') + 1);
    return options.inclusionMasks().stream().anyMatch(mask -> matches(mask, basename));
  }

  /** Uses a backtracking wildcard scan; TES3 admitted names contain only ASCII scalar values. */
  private static boolean matches(String mask, String name) {
    int[] pattern = mask.codePoints().map(PackSources::fold).toArray();
    int[] value = name.codePoints().map(PackSources::fold).toArray();
    int p = 0, n = 0, star = -1, retry = 0;
    while (n < value.length) {
      if (p < pattern.length && (pattern[p] == '?' || pattern[p] == value[n])) {
        p++;
        n++;
      } else if (p < pattern.length && pattern[p] == '*') {
        star = p++;
        retry = n;
      } else if (star >= 0) {
        p = star + 1;
        n = ++retry;
      } else return false;
    }
    while (p < pattern.length && pattern[p] == '*') p++;
    return p == pattern.length;
  }

  private static int fold(int scalar) {
    return scalar >= 'A' && scalar <= 'Z' ? scalar + 32 : scalar;
  }

  /**
   * Detached, canonical input with pure metadata exposed across the family-adapter seam and
   * package-private repeatable consumption inside the pack pipeline.
   */
  public static final class Entry {
    private final String displayName;
    private final NormalizedNameIdentity identity;
    private final long size;
    private final Payload payload;
    private final IoContext location;

    /**
     * Creates a pure data-only entry with no I/O payload, for pure family-adapter planning tests.
     *
     * @param location the Operation Source the entry is read from, in PREFLIGHT: a loose file or a
     *     repacked archive at its path, or a generated source located by its name (ADR-0006)
     */
    public Entry(
        String displayName, NormalizedNameIdentity identity, long size, IoContext location) {
      this(displayName, identity, size, null, location);
    }

    /** Creates a planned entry carrying its package-private consumption contract. */
    Entry(
        String displayName,
        NormalizedNameIdentity identity,
        long size,
        Payload payload,
        IoContext location) {
      this.displayName = displayName;
      this.identity = Objects.requireNonNull(identity, "identity");
      this.size = size;
      this.payload = payload;
      this.location = Objects.requireNonNull(location, "location");
    }

    /** Returns the entry's original display name before overlay normalization. */
    public String displayName() {
      return displayName;
    }

    /** Returns the entry's canonical normalized name identity. */
    public NormalizedNameIdentity identity() {
      return identity;
    }

    /** Returns the entry's declared uncompressed byte length. */
    public long size() {
      return size;
    }

    /** Returns the entry's PREFLIGHT Operation Source location. */
    public IoContext location() {
      return location;
    }

    /** Returns the entry's PROCESSING location at its source, for one operation-wide ordinal. */
    IoContext processing(long ordinal) {
      return location.at(OperationPhase.PROCESSING, OptionalLong.of(ordinal));
    }

    @Override
    public String toString() {
      return "Entry[displayName="
          + displayName
          + ", identity="
          + identity
          + ", size="
          + size
          + ", location="
          + location
          + "]";
    }
  }

  /** Owns source handles only for a synchronous consumption, including final source validation. */
  @FunctionalInterface
  interface Payload {
    /**
     * Consumes the stable source and closes all source-owned resources before returning.
     *
     * @param processing the entry's PROCESSING location, where the payload locates failures it
     *     structures itself
     */
    void consume(Reader reader, IoContext processing) throws IOException;
  }

  /** Borrows a source channel until returning; callers must not retain or close that channel. */
  @FunctionalInterface
  interface Reader {
    /** Reads a borrowed sequential source without retaining it after this call. */
    void read(ReadableByteChannel channel) throws IOException;
  }
}

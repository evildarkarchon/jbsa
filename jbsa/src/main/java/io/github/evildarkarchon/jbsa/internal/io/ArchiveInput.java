package io.github.evildarkarchon.jbsa.internal.io;

import com.sun.nio.file.ExtendedOpenOption;
import io.github.evildarkarchon.jbsa.*;
import java.io.IOException;
import java.nio.ByteBuffer;
import java.nio.channels.FileChannel;
import java.nio.file.FileSystems;
import java.nio.file.LinkOption;
import java.nio.file.OpenOption;
import java.nio.file.Path;
import java.nio.file.StandardOpenOption;
import java.util.HashSet;
import java.util.Set;

/**
 * One owned positional file handle with Windows deny-write/delete sharing for its entire lifetime.
 *
 * <p>Off Windows the default provider has no mandatory sharing modes, so the handle is a plain
 * read. Pack sources still revalidate identity, size, and time around consumption, which detects
 * but cannot prevent a concurrent writer; that weaker lifetime is the documented off-baseline one.
 */
public final class ArchiveInput implements AutoCloseable {
  private final FileChannel channel;
  private final long size;
  private final IoContext context;

  /**
   * Takes ownership of a channel; construction failure also closes it. Internal fault-test seam.
   */
  ArchiveInput(FileChannel channel, IoContext context) throws IOException {
    this.channel = channel;
    this.context = context;
    try {
      size = channel.size();
    } catch (IOException cause) {
      try {
        channel.close();
      } catch (IOException cleanup) {
        cause.addSuppressed(cleanup);
      }
      throw context.structure(cause);
    }
  }

  /** Opens an archive on the qualified provider; unsupported sharing never falls back silently. */
  public static ArchiveInput open(Path path, Operation operation) throws IOException {
    return open(path, IoContext.source(path, operation), false);
  }

  /**
   * Opens an archive at a location whose role locates its failures, such as a destination for a
   * read of the operation's own staged output, which is never a source read (ADR-0006).
   *
   * @param location the path to open, with the role and operation its failures report
   */
  public static ArchiveInput open(IoContext location) throws IOException {
    return open(location.path().orElseThrow(), location, false);
  }

  /**
   * Opens a revalidated pack source without following a last-moment final-component indirection.
   *
   * @param location the path to open, with the role, operation, phase, and ordinal its failures
   *     report
   */
  public static ArchiveInput openSource(IoContext location) throws IOException {
    return open(location.path().orElseThrow(), location, true);
  }

  /**
   * Applies extended sharing only on the Windows baseline, where its semantics are qualified. Any
   * other host opens plainly by design rather than after a sharing failure, and a non-default
   * provider is refused everywhere because its handle semantics are unknown.
   */
  private static ArchiveInput open(Path path, IoContext context, boolean noFollow)
      throws IOException {
    if (path.getFileSystem() != FileSystems.getDefault()) {
      throw context.failure(FailureKind.CAPABILITY, "io.input-sharing-unavailable", null);
    }
    Set<OpenOption> options = new HashSet<>(Set.of(StandardOpenOption.READ));
    if (System.getProperty("os.name", "").startsWith("Windows")) {
      options.add(ExtendedOpenOption.NOSHARE_WRITE);
      options.add(ExtendedOpenOption.NOSHARE_DELETE);
    }
    if (noFollow) options.add(LinkOption.NOFOLLOW_LINKS);
    try {
      return new ArchiveInput(FileChannel.open(path, options), context);
    } catch (UnsupportedOperationException cause) {
      throw context.failure(FailureKind.CAPABILITY, "io.input-sharing-unavailable", cause);
    } catch (SecurityException cause) {
      throw context.ioFailure(cause);
    } catch (IOException cause) {
      throw context.structure(cause);
    }
  }

  /** Returns the extent captured under sharing denial, without narrowing large input lengths. */
  public long size() {
    return size;
  }

  /** Reads a checked input span exactly; channel lifetime exceptions remain unwrapped. */
  public void readExact(long offset, ByteBuffer destination) throws IOException {
    readExact(offset, destination, context);
  }

  /**
   * Reads a checked input span exactly, structuring faults at {@code location}; channel lifetime
   * exceptions remain unwrapped.
   */
  void readExact(long offset, ByteBuffer destination, IoContext location) throws IOException {
    ExactIo.read(channel, size, offset, destination, location);
  }

  /** Observes whether a direct interruption or explicit close invalidated the shared channel. */
  boolean isOpen() {
    return channel.isOpen();
  }

  /** Closes the sole handle, releasing its sharing denials; FileChannel makes this idempotent. */
  @Override
  public void close() throws IOException {
    try {
      channel.close();
    } catch (IOException cause) {
      throw context.at(OperationPhase.CLEANUP).structure(cause);
    }
  }
}

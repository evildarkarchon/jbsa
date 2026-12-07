package io.github.evildarkarchon.jbsa.internal.io;

import static org.junit.jupiter.api.Assertions.*;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.attribute.FileTime;
import java.time.Instant;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.condition.EnabledOnOs;
import org.junit.jupiter.api.condition.OS;
import org.junit.jupiter.api.io.TempDir;

/** Exercises Windows extraction containment against real operating-system handles. */
// Exercises the kernel32 identity provider directly.
@EnabledOnOs(OS.WINDOWS)
final class WindowsPathIdentityTest {
  @TempDir Path directory;

  /** An open pin blocks directory replacement until its owner releases it. */
  @Test
  void pinsDirectoryUntilClosed() throws Exception {
    Path root = Files.createDirectory(directory.resolve("root"));
    Path moved = directory.resolve("moved");
    try (WindowsPathIdentity.Pin pin = WindowsPathIdentity.pin(root)) {
      assertTrue(pin.snapshot().directory());
      assertFalse(pin.snapshot().indirection());
      assertEquals(pin.snapshot().identity(), WindowsPathIdentity.inspect(root).identity());
      assertThrows(IOException.class, () -> Files.move(root, moved));
    }
    Files.move(root, moved);
    assertTrue(Files.isDirectory(moved));
  }

  /** Matching content and timestamps cannot disguise a different entry occupying the same name. */
  @Test
  void distinguishesReplacementAndAbsence() throws Exception {
    Path file = Files.writeString(directory.resolve("entry.txt"), "same");
    var original = WindowsPathIdentity.inspect(file);
    var modified = Files.getLastModifiedTime(file);
    Files.move(file, directory.resolve("original.txt"));
    assertNull(WindowsPathIdentity.inspect(file));
    Files.writeString(file, "same");
    Files.setLastModifiedTime(file, modified);
    var replacement = WindowsPathIdentity.inspect(file);
    assertNotEquals(original.identity(), replacement.identity());
    assertTrue(replacement.regular());
    assertFalse(replacement.directory());
  }

  /** A junction is identified as the reparse entry, including when its target has disappeared. */
  @Test
  void inspectsJunctionWithoutFollowingIt() throws Exception {
    Path target = Files.createDirectory(directory.resolve("target"));
    Path junction = directory.resolve("junction");
    Process process =
        new ProcessBuilder("cmd.exe", "/c", "mklink", "/J", junction.toString(), target.toString())
            .redirectErrorStream(true)
            .start();
    String output = new String(process.getInputStream().readAllBytes());
    assertEquals(0, process.waitFor(), output);
    try {
      var snapshot = WindowsPathIdentity.inspect(junction);
      assertTrue(snapshot.indirection());
      assertFalse(snapshot.regular());
      assertNotEquals(WindowsPathIdentity.inspect(target).identity(), snapshot.identity());
      Files.delete(target);
      assertEquals(snapshot.identity(), WindowsPathIdentity.inspect(junction).identity());
    } finally {
      Files.delete(junction);
    }
  }

  /**
   * Native handle inspection captures exact byte length and 100-nanosecond last-write time matching
   * NIO, including pre-1970 timestamps.
   */
  @Test
  void capturesSizeAndHundredNanosecondLastModifiedParityWithNio() throws Exception {
    Path file = directory.resolve("timed.bin");
    byte[] payload = "windows-filetime-100ns-parity".getBytes(StandardCharsets.UTF_8);
    Files.write(file, payload);
    for (Instant instant :
        new Instant[] {
          Instant.ofEpochSecond(1_712_345_678L, 123_456_700L),
          Instant.ofEpochSecond(-1L, 999_999_900L),
          Instant.EPOCH
        }) {
      FileTime expected = FileTime.from(instant);
      Files.setLastModifiedTime(file, expected);
      PathIdentity.Snapshot snapshot = WindowsPathIdentity.inspect(file);
      assertNotNull(snapshot);
      assertEquals(payload.length, snapshot.size());
      assertEquals(Files.size(file), snapshot.size());
      assertEquals(expected, snapshot.lastModified());
      assertEquals(Files.getLastModifiedTime(file), snapshot.lastModified());
    }
  }
}

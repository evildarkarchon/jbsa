package io.github.evildarkarchon.jbsa.cli;

import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

import io.github.evildarkarchon.jbsa.ArchiveCancelledException;
import io.github.evildarkarchon.jbsa.ArchiveException;
import io.github.evildarkarchon.jbsa.Artifact;
import io.github.evildarkarchon.jbsa.ArtifactState;
import io.github.evildarkarchon.jbsa.Diagnostic;
import io.github.evildarkarchon.jbsa.DiagnosticLocation;
import io.github.evildarkarchon.jbsa.DiagnosticSeverity;
import io.github.evildarkarchon.jbsa.Failure;
import io.github.evildarkarchon.jbsa.FailureKind;
import io.github.evildarkarchon.jbsa.Operation;
import io.github.evildarkarchon.jbsa.OperationPhase;
import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.PrintStream;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Comparator;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.OptionalLong;
import java.util.TreeMap;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import java.util.stream.Stream;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.condition.EnabledOnOs;
import org.junit.jupiter.api.condition.OS;
import org.junit.jupiter.api.io.TempDir;

/**
 * Deterministic in-process CLI Observation tests closing Progress Snapshot coalescing, Cooperative
 * Cancellation, unavailable console capability, Secondary Failure, and Residual Artifact paths.
 */
final class CliObservationTest {
  private static final Pattern PROGRESS_LINE =
      Pattern.compile(
          "^Progress: operation=(PACK|EXTRACT) phase=(PREFLIGHT|PROCESSING|PUBLISHING|CLEANUP)"
              + " metric=(ENTRIES|BYTES|ARTIFACTS) completed=(\\d+)(?: total=(\\d+))?$");

  @TempDir Path temporary;

  private record Outcome(int status, String output, String error) {}

  private record ParsedProgress(
      String operation, String phase, String metric, long completed, Long total) {}

  private static Outcome invoke(Console console, String... arguments) {
    ByteArrayOutputStream stdout = new ByteArrayOutputStream();
    ByteArrayOutputStream stderr = new ByteArrayOutputStream();
    return invokeWithBuffers(console, stdout, stderr, arguments);
  }

  private static Outcome invokeWithBuffers(
      Console console,
      ByteArrayOutputStream stdout,
      ByteArrayOutputStream stderr,
      String... arguments) {
    int status;
    try (PrintStream out = new PrintStream(stdout, true, StandardCharsets.UTF_8);
        PrintStream err = new PrintStream(stderr, true, StandardCharsets.UTF_8)) {
      status = CliApplication.run(arguments, out, err, console);
    }
    return new Outcome(
        status, stdout.toString(StandardCharsets.UTF_8), stderr.toString(StandardCharsets.UTF_8));
  }

  private Path createMultiFileSource(String directoryName, int fileCount) throws IOException {
    Path source = Files.createDirectory(temporary.resolve(directoryName));
    Path meshes = Files.createDirectory(source.resolve("meshes"));
    for (int i = 1; i <= fileCount; i++) {
      Files.writeString(
          meshes.resolve("item" + i + ".nif"),
          "payload-" + i + "-" + "x".repeat(i * 16),
          StandardCharsets.UTF_8);
    }
    return source;
  }

  private Path packTes3Archive(String archiveName, Path source) {
    Path archive = temporary.resolve(archiveName);
    Outcome packed =
        invoke(TestConsole.detached(), "pack", source.toString(), archive.toString(), "-tes3");
    assertEquals(0, packed.status(), packed.error());
    return archive;
  }

  private static List<ParsedProgress> parseProgressLines(String stderr, String expectedOperation) {
    List<String> lines = stderr.lines().filter(line -> !line.isEmpty()).toList();
    assertFalse(lines.isEmpty(), "Expected progress lines on stderr");
    return lines.stream()
        .map(
            line -> {
              Matcher matcher = PROGRESS_LINE.matcher(line);
              assertTrue(matcher.matches(), "Unexpected progress line: " + line);
              assertEquals(expectedOperation, matcher.group(1), line);
              Long total = matcher.group(5) == null ? null : Long.parseLong(matcher.group(5));
              return new ParsedProgress(
                  matcher.group(1),
                  matcher.group(2),
                  matcher.group(3),
                  Long.parseLong(matcher.group(4)),
                  total);
            })
        .toList();
  }

  private static void assertMonotonicProgressOrder(List<ParsedProgress> snapshots) {
    List<String> phaseOrder = List.of("PREFLIGHT", "PROCESSING", "PUBLISHING", "CLEANUP");
    int maxPhaseIndex = -1;
    Map<String, Long> lastCompletedByPhaseMetric = new HashMap<>();
    for (ParsedProgress snapshot : snapshots) {
      int phaseIndex = phaseOrder.indexOf(snapshot.phase());
      assertTrue(phaseIndex >= maxPhaseIndex, "Phase regressed: " + snapshots);
      maxPhaseIndex = phaseIndex;
      String key = snapshot.phase() + ":" + snapshot.metric();
      long previous = lastCompletedByPhaseMetric.getOrDefault(key, -1L);
      assertTrue(
          snapshot.completed() >= previous, "Completed regressed for " + key + ": " + snapshots);
      if (snapshot.total() != null) {
        assertTrue(snapshot.total() >= snapshot.completed(), "Total < completed: " + snapshot);
      }
      lastCompletedByPhaseMetric.put(key, snapshot.completed());
    }
  }

  /**
   * Pack progress renders strictly on stderr, coalesces consecutive indeterminate snapshots within
   * 100 ms in the same phase and metric, and still emits snapshots at >= 100 ms, on phase or metric
   * transitions, and whenever total is present (JBSA-CLI-012).
   */
  @Test
  void packProgressCoalescesIndeterminateSnapshotsUnderHundredMillisAndEmitsBoundaries()
      throws Exception {
    Path source = createMultiFileSource("progress-pack-src", 5);
    Path coalescedArchive = temporary.resolve("coalesced.bsa");

    // Drive exact fake clock timestamps across the 6 PREFLIGHT/ENTRIES indeterminate snapshots:
    // #1 (completed=0): t=0 -> emitted
    // #2 (completed=1): t=50 ms (< 100 ms) -> coalesced
    // #3 (completed=2): t=99_999_999 ns (< 100 ms boundary) -> coalesced
    // #4 (completed=3): t=100_000_000 ns (== 100 ms boundary) -> emitted
    // #5 (completed=4): t=110 ms (10 ms since #4) -> coalesced
    // #6 (completed=5, indeterminate): t=120 ms (20 ms since #4) -> coalesced
    // #7+ (PREFLIGHT total=5, PROCESSING/ENTRIES, PROCESSING/BYTES, PUBLISHING, CLEANUP):
    //     clock stays frozen at 120 ms (0 ns elapsed), proving present total and phase/metric
    //     transitions always emit.
    long[] timestamps = {
      0L, 50_000_000L, 99_999_999L, 100_000_000L, 110_000_000L, 120_000_000L,
    };
    AtomicInteger callIndex = new AtomicInteger();
    TestConsole coalescingConsole = TestConsole.attached();
    coalescingConsole.onNanoTime(
        () -> {
          int index = callIndex.getAndIncrement();
          if (index < timestamps.length) {
            coalescingConsole.setNanos(timestamps[index]);
          }
        });

    Outcome coalesced =
        invoke(
            coalescingConsole,
            "pack",
            source.toString(),
            coalescedArchive.toString(),
            "-tes3",
            "-mt:no");
    assertEquals(0, coalesced.status(), coalesced.error());
    assertFalse(coalesced.output().contains("Progress:"), coalesced.output());
    assertTrue(coalesced.output().contains("Archive part: "), coalesced.output());

    List<ParsedProgress> parsed = parseProgressLines(coalesced.error(), "PACK");
    assertMonotonicProgressOrder(parsed);

    List<ParsedProgress> preflightEntries =
        parsed.stream()
            .filter(s -> s.phase().equals("PREFLIGHT") && s.metric().equals("ENTRIES"))
            .toList();
    assertEquals(
        List.of(
            new ParsedProgress("PACK", "PREFLIGHT", "ENTRIES", 0L, null),
            new ParsedProgress("PACK", "PREFLIGHT", "ENTRIES", 3L, null),
            new ParsedProgress("PACK", "PREFLIGHT", "ENTRIES", 5L, 5L)),
        preflightEntries,
        coalesced.error());

    // Even with a frozen clock after PREFLIGHT, phase transitions, metric transitions, and
    // determinate completion totals must still emit.
    assertTrue(
        parsed.stream()
            .anyMatch(s -> s.phase().equals("PROCESSING") && s.metric().equals("ENTRIES")),
        coalesced.error());
    assertTrue(
        parsed.stream().anyMatch(s -> s.phase().equals("PROCESSING") && s.metric().equals("BYTES")),
        coalesced.error());
    assertTrue(
        parsed.stream()
            .anyMatch(
                s ->
                    s.phase().equals("PUBLISHING")
                        && s.metric().equals("ARTIFACTS")
                        && Long.valueOf(1L).equals(s.total())),
        coalesced.error());
    assertTrue(
        parsed.stream()
            .anyMatch(
                s ->
                    s.phase().equals("CLEANUP")
                        && s.metric().equals("ARTIFACTS")
                        && s.total() != null),
        coalesced.error());

    // Advancing >= 100 ms on every snapshot prevents coalescing: every indeterminate
    // PREFLIGHT/ENTRIES increment 0..5 plus total=5 must appear.
    Path uncoalescedArchive = temporary.resolve("uncoalesced.bsa");
    TestConsole uncoalescedConsole = TestConsole.attached();
    uncoalescedConsole.onNanoTime(() -> uncoalescedConsole.advanceMillis(100));
    Outcome uncoalesced =
        invoke(
            uncoalescedConsole,
            "pack",
            source.toString(),
            uncoalescedArchive.toString(),
            "-tes3",
            "-mt:no");
    assertEquals(0, uncoalesced.status(), uncoalesced.error());
    assertFalse(uncoalesced.output().contains("Progress:"), uncoalesced.output());

    List<ParsedProgress> uncoalescedPreflight =
        parseProgressLines(uncoalesced.error(), "PACK").stream()
            .filter(s -> s.phase().equals("PREFLIGHT") && s.metric().equals("ENTRIES"))
            .toList();
    assertEquals(
        List.of(
            new ParsedProgress("PACK", "PREFLIGHT", "ENTRIES", 0L, null),
            new ParsedProgress("PACK", "PREFLIGHT", "ENTRIES", 1L, null),
            new ParsedProgress("PACK", "PREFLIGHT", "ENTRIES", 2L, null),
            new ParsedProgress("PACK", "PREFLIGHT", "ENTRIES", 3L, null),
            new ParsedProgress("PACK", "PREFLIGHT", "ENTRIES", 4L, null),
            new ParsedProgress("PACK", "PREFLIGHT", "ENTRIES", 5L, null),
            new ParsedProgress("PACK", "PREFLIGHT", "ENTRIES", 5L, 5L)),
        uncoalescedPreflight,
        uncoalesced.error());
  }

  /**
   * Unpack progress renders strictly on stderr, coalesces consecutive indeterminate snapshots under
   * 100 ms, and emits >= 100 ms updates, phase/metric transitions, and present totals
   * (JBSA-CLI-012).
   */
  @Test
  void unpackProgressCoalescesIndeterminateSnapshotsAndRendersOnlyToStderr() throws Exception {
    Path source = createMultiFileSource("progress-unpack-src", 3);
    Path archive = packTes3Archive("progress-unpack.bsa", source);

    Path coalescedOut = Files.createDirectory(temporary.resolve("unpack-coalesced"));
    AtomicInteger coalescedCall = new AtomicInteger();
    TestConsole coalescingConsole = TestConsole.attached();
    coalescingConsole.onNanoTime(
        () -> {
          if (coalescedCall.getAndIncrement() == 1) {
            coalescingConsole.setNanos(99_999_999L);
          }
        });

    Outcome coalesced =
        invoke(coalescingConsole, "unpack", archive.toString(), coalescedOut.toString(), "-mt:no");
    assertEquals(0, coalesced.status(), coalesced.error());
    assertFalse(coalesced.output().contains("Progress:"), coalesced.output());
    assertTrue(coalesced.output().contains("Published entries: 3"), coalesced.output());

    List<ParsedProgress> parsedCoalesced = parseProgressLines(coalesced.error(), "EXTRACT");
    assertMonotonicProgressOrder(parsedCoalesced);
    List<ParsedProgress> coalescedPreflight =
        parsedCoalesced.stream()
            .filter(s -> s.phase().equals("PREFLIGHT") && s.metric().equals("ENTRIES"))
            .toList();
    assertEquals(
        List.of(
            new ParsedProgress("EXTRACT", "PREFLIGHT", "ENTRIES", 0L, null),
            new ParsedProgress("EXTRACT", "PREFLIGHT", "ENTRIES", 3L, 3L)),
        coalescedPreflight,
        coalesced.error());
    assertTrue(
        parsedCoalesced.stream()
            .anyMatch(s -> s.phase().equals("PROCESSING") && s.metric().equals("ENTRIES")),
        coalesced.error());
    assertTrue(
        parsedCoalesced.stream()
            .anyMatch(s -> s.phase().equals("PROCESSING") && s.metric().equals("BYTES")),
        coalesced.error());
    assertTrue(
        parsedCoalesced.stream()
            .anyMatch(s -> s.phase().equals("PROCESSING") && s.metric().equals("ARTIFACTS")),
        coalesced.error());
    assertTrue(
        parsedCoalesced.stream()
            .anyMatch(
                s ->
                    s.phase().equals("CLEANUP")
                        && s.metric().equals("ARTIFACTS")
                        && s.total() != null),
        coalesced.error());

    Path uncoalescedOut = Files.createDirectory(temporary.resolve("unpack-uncoalesced"));
    TestConsole uncoalescedConsole = TestConsole.attached();
    uncoalescedConsole.onNanoTime(() -> uncoalescedConsole.advanceMillis(100));
    Outcome uncoalesced =
        invoke(
            uncoalescedConsole, "unpack", archive.toString(), uncoalescedOut.toString(), "-mt:no");
    assertEquals(0, uncoalesced.status(), uncoalesced.error());
    assertFalse(uncoalesced.output().contains("Progress:"), uncoalesced.output());

    List<ParsedProgress> uncoalescedPreflight =
        parseProgressLines(uncoalesced.error(), "EXTRACT").stream()
            .filter(s -> s.phase().equals("PREFLIGHT") && s.metric().equals("ENTRIES"))
            .toList();
    assertEquals(
        List.of(
            new ParsedProgress("EXTRACT", "PREFLIGHT", "ENTRIES", 0L, null),
            new ParsedProgress("EXTRACT", "PREFLIGHT", "ENTRIES", 3L, null),
            new ParsedProgress("EXTRACT", "PREFLIGHT", "ENTRIES", 3L, 3L)),
        uncoalescedPreflight,
        uncoalesced.error());
  }

  /**
   * Both --no-progress and detached stderr suppress all progress output without changing packed
   * archive bytes, extracted file bytes, or stdout records (JBSA-CLI-012).
   */
  @Test
  void noProgressFlagAndDetachedStderrSuppressProgressWithoutChangingOutputs() throws Exception {
    Path source = createMultiFileSource("suppress-src", 3);
    Path targetArchive = temporary.resolve("suppress.bsa");

    TestConsole attached = TestConsole.attached();
    attached.onNanoTime(() -> attached.advanceMillis(100));
    Outcome packBaseline =
        invoke(attached, "pack", source.toString(), targetArchive.toString(), "-tes3");
    assertEquals(0, packBaseline.status(), packBaseline.error());
    assertFalse(packBaseline.error().isEmpty());
    byte[] baselineArchiveBytes = Files.readAllBytes(targetArchive);

    Files.delete(targetArchive);
    TestConsole attachedNoProgress = TestConsole.attached();
    Outcome packNoProgress =
        invoke(
            attachedNoProgress,
            "pack",
            source.toString(),
            targetArchive.toString(),
            "-tes3",
            "--no-progress");
    assertEquals(0, packNoProgress.status(), packNoProgress.error());
    assertEquals("", packNoProgress.error());
    assertEquals(0, attachedNoProgress.nanoTimeCount());
    assertEquals(packBaseline.output(), packNoProgress.output());
    assertArrayEquals(baselineArchiveBytes, Files.readAllBytes(targetArchive));

    Files.delete(targetArchive);
    TestConsole detached = TestConsole.detached();
    Outcome packDetached =
        invoke(detached, "pack", source.toString(), targetArchive.toString(), "-tes3");
    assertEquals(0, packDetached.status(), packDetached.error());
    assertEquals("", packDetached.error());
    assertEquals(0, detached.nanoTimeCount());
    assertEquals(packBaseline.output(), packDetached.output());
    assertArrayEquals(baselineArchiveBytes, Files.readAllBytes(targetArchive));

    // Verify identical suppression behavior for unpack.
    Path unpackDir = Files.createDirectory(temporary.resolve("suppress-unpack"));
    TestConsole unpackAttached = TestConsole.attached();
    unpackAttached.onNanoTime(() -> unpackAttached.advanceMillis(100));
    Outcome unpackBaseline =
        invoke(unpackAttached, "unpack", targetArchive.toString(), unpackDir.toString());
    assertEquals(0, unpackBaseline.status(), unpackBaseline.error());
    assertFalse(unpackBaseline.error().isEmpty());
    byte[] baselineEntry1 = Files.readAllBytes(unpackDir.resolve("meshes").resolve("item1.nif"));
    byte[] baselineEntry2 = Files.readAllBytes(unpackDir.resolve("meshes").resolve("item2.nif"));
    byte[] baselineEntry3 = Files.readAllBytes(unpackDir.resolve("meshes").resolve("item3.nif"));

    clearDirectory(unpackDir);
    TestConsole unpackNoProgressConsole = TestConsole.attached();
    Outcome unpackNoProgress =
        invoke(
            unpackNoProgressConsole,
            "unpack",
            targetArchive.toString(),
            unpackDir.toString(),
            "--no-progress");
    assertEquals(0, unpackNoProgress.status(), unpackNoProgress.error());
    assertEquals("", unpackNoProgress.error());
    assertEquals(0, unpackNoProgressConsole.nanoTimeCount());
    assertEquals(unpackBaseline.output(), unpackNoProgress.output());
    assertArrayEquals(
        baselineEntry1, Files.readAllBytes(unpackDir.resolve("meshes").resolve("item1.nif")));
    assertArrayEquals(
        baselineEntry2, Files.readAllBytes(unpackDir.resolve("meshes").resolve("item2.nif")));
    assertArrayEquals(
        baselineEntry3, Files.readAllBytes(unpackDir.resolve("meshes").resolve("item3.nif")));

    clearDirectory(unpackDir);
    TestConsole unpackDetachedConsole = TestConsole.detached();
    Outcome unpackDetached =
        invoke(unpackDetachedConsole, "unpack", targetArchive.toString(), unpackDir.toString());
    assertEquals(0, unpackDetached.status(), unpackDetached.error());
    assertEquals("", unpackDetached.error());
    assertEquals(0, unpackDetachedConsole.nanoTimeCount());
    assertEquals(unpackBaseline.output(), unpackDetached.output());
    assertArrayEquals(
        baselineEntry1, Files.readAllBytes(unpackDir.resolve("meshes").resolve("item1.nif")));
    assertArrayEquals(
        baselineEntry2, Files.readAllBytes(unpackDir.resolve("meshes").resolve("item2.nif")));
    assertArrayEquals(
        baselineEntry3, Files.readAllBytes(unpackDir.resolve("meshes").resolve("item3.nif")));
  }

  private static void clearDirectory(Path directory) throws IOException {
    try (Stream<Path> entries = Files.walk(directory)) {
      List<Path> toDelete =
          entries
              .filter(path -> !path.equals(directory))
              .sorted(Comparator.reverseOrder())
              .toList();
      for (Path path : toDelete) {
        Files.delete(path);
      }
    }
  }

  private static List<Path> directoryEntries(Path directory) throws IOException {
    try (Stream<Path> entries = Files.list(directory)) {
      return entries.toList();
    }
  }

  /**
   * Pre-Publication-Commit Cooperative Cancellation on pack and unpack exits 130, renders the
   * structured cancellation failure to the profile-appropriate diagnostics stream, leaves no
   * published archive or extracted files, and closes the registration cleanly (JBSA-CLI-013,
   * JBSA-CLI-014).
   */
  @Test
  void preCommitCancellationOnPackAndUnpackExits130AndPublishesNothing() throws Exception {
    Path source = createMultiFileSource("cancel-src", 3);

    // Safe default pack: cancel during PROCESSING before Publication Commit.
    Path packOutDir = Files.createDirectory(temporary.resolve("cancel-pack-out"));
    Path packTarget = packOutDir.resolve("cancelled.bsa");
    ByteArrayOutputStream packStdout = new ByteArrayOutputStream();
    ByteArrayOutputStream packStderr = new ByteArrayOutputStream();
    AtomicBoolean packTriggered = new AtomicBoolean();
    TestConsole packConsole = TestConsole.attached();
    packConsole.onNanoTime(
        () -> {
          packConsole.advanceMillis(100);
          if (!packTriggered.get()
              && packStderr.toString(StandardCharsets.UTF_8).contains("phase=PROCESSING")) {
            assertTrue(packConsole.triggerCtrlC());
            packTriggered.set(true);
          }
        });
    Outcome packCancelled =
        invokeWithBuffers(
            packConsole,
            packStdout,
            packStderr,
            "pack",
            source.toString(),
            packTarget.toString(),
            "-tes3",
            "-mt:no");
    assertTrue(packTriggered.get(), "Expected Ctrl+C trigger during pack PROCESSING");
    assertEquals(130, packCancelled.status(), packCancelled.error());
    assertEquals("", packCancelled.output());
    assertTrue(
        packCancelled.error().contains("Error: [cancelled] role=primary"), packCancelled.error());
    assertTrue(Files.notExists(packTarget));
    assertEquals(List.of(), directoryEntries(packOutDir));
    assertEquals(1, packConsole.registrationCount());
    assertEquals(1, packConsole.closeCount());
    assertFalse(packConsole.hasActiveRegistration());

    // Safe default unpack: cancel at PROCESSING entry before entry 0 commits.
    Path archive = packTes3Archive("cancel-unpack-source.bsa", source);
    Path unpackDir = Files.createDirectory(temporary.resolve("cancel-unpack-out"));
    ByteArrayOutputStream unpackStdout = new ByteArrayOutputStream();
    ByteArrayOutputStream unpackStderr = new ByteArrayOutputStream();
    AtomicBoolean unpackTriggered = new AtomicBoolean();
    TestConsole unpackConsole = TestConsole.attached();
    unpackConsole.onNanoTime(
        () -> {
          unpackConsole.advanceMillis(100);
          if (!unpackTriggered.get()
              && unpackStderr
                  .toString(StandardCharsets.UTF_8)
                  .contains("phase=PROCESSING metric=ENTRIES completed=0")) {
            assertTrue(unpackConsole.triggerCtrlC());
            unpackTriggered.set(true);
          }
        });
    Outcome unpackCancelled =
        invokeWithBuffers(
            unpackConsole,
            unpackStdout,
            unpackStderr,
            "unpack",
            archive.toString(),
            unpackDir.toString(),
            "-mt:no");
    assertTrue(unpackTriggered.get(), "Expected Ctrl+C trigger during unpack PROCESSING");
    assertEquals(130, unpackCancelled.status(), unpackCancelled.error());
    assertEquals("", unpackCancelled.output());
    assertTrue(
        unpackCancelled.error().contains("Error: [cancelled] role=primary"),
        unpackCancelled.error());
    assertEquals(List.of(), directoryEntries(unpackDir));
    assertEquals(1, unpackConsole.registrationCount());
    assertEquals(1, unpackConsole.closeCount());
    assertFalse(unpackConsole.hasActiveRegistration());

    // Compatibility profile bsarch-1.0/v1: pre-commit cancellation before GetACP routes the
    // structured cancellation record to stdout and keeps stderr empty (portable across OSes).
    Path profilePackOutDir = Files.createDirectory(temporary.resolve("cancel-profile-pack-out"));
    Path profilePackTarget = profilePackOutDir.resolve("profile-cancelled.bsa");
    TestConsole profilePackConsole = TestConsole.detached();
    profilePackConsole.onRegister(() -> assertTrue(profilePackConsole.triggerCtrlC()));
    Outcome profilePackCancelled =
        invoke(
            profilePackConsole,
            "--compatibility-profile=bsarch-1.0/v1",
            "pack",
            source.toString(),
            profilePackTarget.toString(),
            "-tes3");
    assertEquals(130, profilePackCancelled.status(), profilePackCancelled.output());
    assertTrue(
        profilePackCancelled.output().contains("Error: [cancelled] role=primary"),
        profilePackCancelled.output());
    assertEquals("", profilePackCancelled.error());
    assertTrue(Files.notExists(profilePackTarget));
    assertEquals(List.of(), directoryEntries(profilePackOutDir));
    assertEquals(1, profilePackConsole.registrationCount());
    assertEquals(1, profilePackConsole.closeCount());
    assertFalse(profilePackConsole.hasActiveRegistration());

    Path profileUnpackDir = Files.createDirectory(temporary.resolve("cancel-profile-unpack-out"));
    TestConsole profileUnpackConsole = TestConsole.detached();
    profileUnpackConsole.onRegister(() -> assertTrue(profileUnpackConsole.triggerCtrlC()));
    Outcome profileUnpackCancelled =
        invoke(
            profileUnpackConsole,
            "--compatibility-profile=bsarch-1.0/v1",
            "unpack",
            archive.toString(),
            profileUnpackDir.toString());
    assertEquals(130, profileUnpackCancelled.status(), profileUnpackCancelled.output());
    assertTrue(
        profileUnpackCancelled.output().contains("Error: [cancelled] role=primary"),
        profileUnpackCancelled.output());
    assertEquals("", profileUnpackCancelled.error());
    assertEquals(List.of(), directoryEntries(profileUnpackDir));
    assertEquals(1, profileUnpackConsole.registrationCount());
    assertEquals(1, profileUnpackConsole.closeCount());
    assertFalse(profileUnpackConsole.hasActiveRegistration());
  }

  // The compatibility profile reads the Windows active ANSI code page (GetACP).
  @Test
  @EnabledOnOs(OS.WINDOWS)
  void profileMidOperationCancellationRoutesDiagnosticsToStdoutAndProgressToStderr()
      throws Exception {
    Path source = createMultiFileSource("profile-cancel-mid-src", 3);
    Path packOutDir = Files.createDirectory(temporary.resolve("profile-cancel-mid-pack"));
    Path packTarget = packOutDir.resolve("mid.bsa");

    ByteArrayOutputStream packStdout = new ByteArrayOutputStream();
    ByteArrayOutputStream packStderr = new ByteArrayOutputStream();
    AtomicBoolean packTriggered = new AtomicBoolean();
    TestConsole packConsole = TestConsole.attached();
    packConsole.onNanoTime(
        () -> {
          packConsole.advanceMillis(100);
          if (!packTriggered.get()
              && packStderr.toString(StandardCharsets.UTF_8).contains("phase=PROCESSING")) {
            assertTrue(packConsole.triggerCtrlC());
            packTriggered.set(true);
          }
        });
    Outcome packCancelled =
        invokeWithBuffers(
            packConsole,
            packStdout,
            packStderr,
            "--compatibility-profile=bsarch-1.0/v1",
            "pack",
            source.toString(),
            packTarget.toString(),
            "-tes3",
            "-mt:no");
    assertTrue(packTriggered.get());
    assertEquals(130, packCancelled.status(), packCancelled.output() + packCancelled.error());
    assertTrue(
        packCancelled.output().contains("Error: [cancelled] role=primary"), packCancelled.output());
    assertFalse(packCancelled.output().contains("Progress:"), packCancelled.output());
    assertTrue(packCancelled.error().contains("Progress: operation=PACK"), packCancelled.error());
    assertFalse(packCancelled.error().contains("Error:"), packCancelled.error());
    assertEquals(List.of(), directoryEntries(packOutDir));
    assertEquals(1, packConsole.registrationCount());
    assertEquals(1, packConsole.closeCount());
    assertFalse(packConsole.hasActiveRegistration());

    Path archive = packTes3Archive("profile-cancel-mid.bsa", source);
    Path unpackDir = Files.createDirectory(temporary.resolve("profile-cancel-mid-unpack"));
    ByteArrayOutputStream unpackStdout = new ByteArrayOutputStream();
    ByteArrayOutputStream unpackStderr = new ByteArrayOutputStream();
    AtomicBoolean unpackTriggered = new AtomicBoolean();
    TestConsole unpackConsole = TestConsole.attached();
    unpackConsole.onNanoTime(
        () -> {
          unpackConsole.advanceMillis(100);
          if (!unpackTriggered.get()
              && unpackStderr
                  .toString(StandardCharsets.UTF_8)
                  .contains("phase=PROCESSING metric=ENTRIES completed=0")) {
            assertTrue(unpackConsole.triggerCtrlC());
            unpackTriggered.set(true);
          }
        });
    Outcome unpackCancelled =
        invokeWithBuffers(
            unpackConsole,
            unpackStdout,
            unpackStderr,
            "--compatibility-profile=bsarch-1.0/v1",
            "unpack",
            archive.toString(),
            unpackDir.toString(),
            "-mt:no");
    assertTrue(unpackTriggered.get());
    assertEquals(130, unpackCancelled.status(), unpackCancelled.output() + unpackCancelled.error());
    assertTrue(
        unpackCancelled.output().contains("Error: [cancelled] role=primary"),
        unpackCancelled.output());
    assertFalse(unpackCancelled.output().contains("Progress:"), unpackCancelled.output());
    assertTrue(
        unpackCancelled.error().contains("Progress: operation=EXTRACT"), unpackCancelled.error());
    assertFalse(unpackCancelled.error().contains("Error:"), unpackCancelled.error());
    assertEquals(List.of(), directoryEntries(unpackDir));
    assertEquals(1, unpackConsole.registrationCount());
    assertEquals(1, unpackConsole.closeCount());
    assertFalse(unpackConsole.hasActiveRegistration());
  }

  /**
   * Repeated Ctrl+C signals remain idempotent on both pack and unpack: exit status stays 130, only
   * one primary cancellation record is emitted, and rollback leaves no published artifacts
   * (JBSA-CLI-013, JBSA-CLI-014).
   */
  @Test
  void repeatedCtrlCSignalsAreIdempotentOnPackAndUnpack() throws Exception {
    Path source = createMultiFileSource("repeat-ctrlc-src", 3);
    Path packOutDir = Files.createDirectory(temporary.resolve("repeat-ctrlc-pack"));
    Path packTarget = packOutDir.resolve("repeat.bsa");

    ByteArrayOutputStream packStdout = new ByteArrayOutputStream();
    ByteArrayOutputStream packStderr = new ByteArrayOutputStream();
    AtomicInteger packSignals = new AtomicInteger();
    TestConsole packConsole = TestConsole.attached();
    packConsole.onNanoTime(
        () -> {
          packConsole.advanceMillis(100);
          if (packStderr.toString(StandardCharsets.UTF_8).contains("phase=PROCESSING")) {
            for (int i = 0; i < 3; i++) {
              assertTrue(packConsole.triggerCtrlC());
              packSignals.incrementAndGet();
            }
          }
        });
    Outcome packOutcome =
        invokeWithBuffers(
            packConsole,
            packStdout,
            packStderr,
            "pack",
            source.toString(),
            packTarget.toString(),
            "-tes3",
            "-mt:no");
    assertTrue(packSignals.get() >= 3, "Expected repeated Ctrl+C deliveries");
    assertEquals(130, packOutcome.status(), packOutcome.error());
    assertEquals("", packOutcome.output());
    long packCancelledLines =
        packOutcome.error().lines().filter(l -> l.startsWith("Error: [cancelled]")).count();
    assertEquals(1L, packCancelledLines, packOutcome.error());
    assertEquals(List.of(), directoryEntries(packOutDir));
    assertEquals(1, packConsole.registrationCount());
    assertEquals(1, packConsole.closeCount());
    assertFalse(packConsole.hasActiveRegistration());

    Path archive = packTes3Archive("repeat-ctrlc.bsa", source);
    Path unpackDir = Files.createDirectory(temporary.resolve("repeat-ctrlc-unpack"));
    ByteArrayOutputStream unpackStdout = new ByteArrayOutputStream();
    ByteArrayOutputStream unpackStderr = new ByteArrayOutputStream();
    AtomicInteger unpackSignals = new AtomicInteger();
    TestConsole unpackConsole = TestConsole.attached();
    unpackConsole.onNanoTime(
        () -> {
          unpackConsole.advanceMillis(100);
          if (unpackStderr
              .toString(StandardCharsets.UTF_8)
              .contains("phase=PROCESSING metric=ENTRIES completed=0")) {
            for (int i = 0; i < 3; i++) {
              assertTrue(unpackConsole.triggerCtrlC());
              unpackSignals.incrementAndGet();
            }
          }
        });
    Outcome unpackOutcome =
        invokeWithBuffers(
            unpackConsole,
            unpackStdout,
            unpackStderr,
            "unpack",
            archive.toString(),
            unpackDir.toString(),
            "-mt:no");
    assertTrue(unpackSignals.get() >= 3, "Expected repeated Ctrl+C deliveries");
    assertEquals(130, unpackOutcome.status(), unpackOutcome.error());
    assertEquals("", unpackOutcome.output());
    long unpackCancelledLines =
        unpackOutcome.error().lines().filter(l -> l.startsWith("Error: [cancelled]")).count();
    assertEquals(1L, unpackCancelledLines, unpackOutcome.error());
    assertEquals(List.of(), directoryEntries(unpackDir));
    assertEquals(1, unpackConsole.registrationCount());
    assertEquals(1, unpackConsole.closeCount());
    assertFalse(unpackConsole.hasActiveRegistration());
  }

  /**
   * Late Ctrl+C arriving after Publication Commit (triggered on CLEANUP progress) preserves the
   * committed exit status 0 and published outputs instead of returning 130 (JBSA-CLI-014).
   */
  @Test
  void lateCancellationAfterPublicationCommitPreservesExitZero() throws Exception {
    Path source = createMultiFileSource("late-cancel-src", 3);
    Path packTarget = temporary.resolve("late-cancel.bsa");

    ByteArrayOutputStream packStdout = new ByteArrayOutputStream();
    ByteArrayOutputStream packStderr = new ByteArrayOutputStream();
    AtomicBoolean packLateTriggered = new AtomicBoolean();
    TestConsole packConsole = TestConsole.attached();
    packConsole.onNanoTime(
        () -> {
          packConsole.advanceMillis(100);
          if (!packLateTriggered.get()
              && packStderr.toString(StandardCharsets.UTF_8).contains("phase=CLEANUP")) {
            assertTrue(packConsole.triggerCtrlC());
            packLateTriggered.set(true);
          }
        });
    Outcome packOutcome =
        invokeWithBuffers(
            packConsole,
            packStdout,
            packStderr,
            "pack",
            source.toString(),
            packTarget.toString(),
            "-tes3");
    assertTrue(packLateTriggered.get(), "Expected late Ctrl+C trigger during pack CLEANUP");
    assertEquals(0, packOutcome.status(), packOutcome.error());
    assertTrue(packOutcome.output().contains("Archive part: "), packOutcome.output());
    assertFalse(packOutcome.error().contains("Error:"), packOutcome.error());
    assertTrue(Files.isRegularFile(packTarget));
    assertEquals(1, packConsole.registrationCount());
    assertEquals(1, packConsole.closeCount());
    assertFalse(packConsole.hasActiveRegistration());

    Path unpackDir = Files.createDirectory(temporary.resolve("late-cancel-unpack"));
    ByteArrayOutputStream unpackStdout = new ByteArrayOutputStream();
    ByteArrayOutputStream unpackStderr = new ByteArrayOutputStream();
    AtomicBoolean unpackLateTriggered = new AtomicBoolean();
    TestConsole unpackConsole = TestConsole.attached();
    unpackConsole.onNanoTime(
        () -> {
          unpackConsole.advanceMillis(100);
          if (!unpackLateTriggered.get()
              && unpackStderr.toString(StandardCharsets.UTF_8).contains("phase=CLEANUP")) {
            assertTrue(unpackConsole.triggerCtrlC());
            unpackLateTriggered.set(true);
          }
        });
    Outcome unpackOutcome =
        invokeWithBuffers(
            unpackConsole,
            unpackStdout,
            unpackStderr,
            "unpack",
            packTarget.toString(),
            unpackDir.toString());
    assertTrue(unpackLateTriggered.get(), "Expected late Ctrl+C trigger during unpack CLEANUP");
    assertEquals(0, unpackOutcome.status(), unpackOutcome.error());
    assertTrue(unpackOutcome.output().contains("Published entries: 3"), unpackOutcome.output());
    assertFalse(unpackOutcome.error().contains("Error:"), unpackOutcome.error());
    assertTrue(Files.isRegularFile(unpackDir.resolve("meshes").resolve("item1.nif")));
    assertTrue(Files.isRegularFile(unpackDir.resolve("meshes").resolve("item3.nif")));
    assertEquals(1, unpackConsole.registrationCount());
    assertEquals(1, unpackConsole.closeCount());
    assertFalse(unpackConsole.hasActiveRegistration());
  }

  /**
   * Cancellation registration close() runs on success, operational failure, and cancellation for
   * both pack and unpack, allowing subsequent invocations to reuse the same console cleanly.
   */
  @Test
  void cancellationRegistrationClosesOnSuccessFailureAndCancellation() throws Exception {
    Path source = createMultiFileSource("lifecycle-src", 2);
    Path archive = temporary.resolve("lifecycle.bsa");
    Path unpackDir = Files.createDirectory(temporary.resolve("lifecycle-unpack"));
    TestConsole console = TestConsole.detached();

    // 1. pack success (exit 0)
    Outcome packSuccess = invoke(console, "pack", source.toString(), archive.toString(), "-tes3");
    assertEquals(0, packSuccess.status(), packSuccess.error());
    assertEquals(1, console.registrationCount());
    assertEquals(1, console.closeCount());
    assertFalse(console.hasActiveRegistration());

    // 2. pack failure (target already exists without --replace -> exit 1)
    Outcome packFailure = invoke(console, "pack", source.toString(), archive.toString(), "-tes3");
    assertEquals(1, packFailure.status(), packFailure.error());
    assertEquals(2, console.registrationCount());
    assertEquals(2, console.closeCount());
    assertFalse(console.hasActiveRegistration());

    // 3. pack cancellation (exit 130)
    console.onRegister(() -> assertTrue(console.triggerCtrlC()));
    Outcome packCancelled =
        invoke(
            console,
            "pack",
            source.toString(),
            temporary.resolve("lifecycle-cancelled.bsa").toString(),
            "-tes3");
    assertEquals(130, packCancelled.status(), packCancelled.error());
    assertEquals(3, console.registrationCount());
    assertEquals(3, console.closeCount());
    assertFalse(console.hasActiveRegistration());
    console.onRegister(null);

    // 4. unpack success (exit 0)
    Outcome unpackSuccess = invoke(console, "unpack", archive.toString(), unpackDir.toString());
    assertEquals(0, unpackSuccess.status(), unpackSuccess.error());
    assertEquals(4, console.registrationCount());
    assertEquals(4, console.closeCount());
    assertFalse(console.hasActiveRegistration());

    // 5. unpack failure (missing archive into existing directory -> exit 1)
    Outcome unpackFailure =
        invoke(
            console,
            "unpack",
            temporary.resolve("missing-lifecycle.bsa").toString(),
            unpackDir.toString());
    assertEquals(1, unpackFailure.status(), unpackFailure.error());
    assertEquals(5, console.registrationCount());
    assertEquals(5, console.closeCount());
    assertFalse(console.hasActiveRegistration());

    // 6. unpack cancellation (exit 130)
    Path unpackCancelDir = Files.createDirectory(temporary.resolve("lifecycle-unpack-cancel"));
    console.onRegister(() -> assertTrue(console.triggerCtrlC()));
    Outcome unpackCancelled =
        invoke(console, "unpack", archive.toString(), unpackCancelDir.toString());
    assertEquals(130, unpackCancelled.status(), unpackCancelled.error());
    assertEquals(6, console.registrationCount());
    assertEquals(6, console.closeCount());
    assertFalse(console.hasActiveRegistration());
  }

  /**
   * Unavailable console Ctrl+C capability fails before invoking jbsa or touching targets, exits 1,
   * and emits Error: [capability] operation=&lt;op&gt; console.ctrl-c=unavailable to stderr (safe
   * default) and stdout (bsarch-1.0/v1) for both pack and unpack.
   */
  @Test
  void consoleCapabilityUnavailableFailsBeforeMutationAcrossOperationsAndProfiles()
      throws Exception {
    Path missingSource = temporary.resolve("never-opened-source");
    Path existingPackTarget = temporary.resolve("untouched-target.bsa");
    byte[] originalTargetBytes = "sentinel-archive-bytes".getBytes(StandardCharsets.UTF_8);
    Files.write(existingPackTarget, originalTargetBytes);

    // Safe default pack (even with --replace and a missing source, capability fails first).
    TestConsole safePackConsole = TestConsole.attached().cancellationUnavailable(true);
    Outcome safePack =
        invoke(
            safePackConsole,
            "pack",
            missingSource.toString(),
            existingPackTarget.toString(),
            "-tes3",
            "--replace");
    assertEquals(1, safePack.status());
    assertEquals("", safePack.output());
    assertEquals(
        "Error: [capability] operation=pack console.ctrl-c=unavailable", safePack.error().trim());
    assertArrayEquals(originalTargetBytes, Files.readAllBytes(existingPackTarget));
    assertEquals(0, safePackConsole.registrationCount());
    assertEquals(0, safePackConsole.closeCount());
    assertEquals(0, safePackConsole.nanoTimeCount());

    // bsarch-1.0/v1 pack (fails before jbsa or GetACP; routes capability error to stdout).
    TestConsole profilePackConsole = TestConsole.attached().cancellationUnavailable(true);
    Outcome profilePack =
        invoke(
            profilePackConsole,
            "--compatibility-profile=bsarch-1.0/v1",
            "pack",
            missingSource.toString(),
            existingPackTarget.toString(),
            "-tes3");
    assertEquals(1, profilePack.status());
    assertEquals(
        "Error: [capability] operation=pack console.ctrl-c=unavailable",
        profilePack.output().trim());
    assertEquals("", profilePack.error());
    assertArrayEquals(originalTargetBytes, Files.readAllBytes(existingPackTarget));
    assertEquals(0, profilePackConsole.registrationCount());
    assertEquals(0, profilePackConsole.closeCount());
    assertEquals(0, profilePackConsole.nanoTimeCount());

    // Existing unpack destination with a sentinel file that must remain untouched.
    Path unpackDest = Files.createDirectory(temporary.resolve("capability-unpack-dest"));
    Path sentinelFile = unpackDest.resolve("sentinel.txt");
    byte[] sentinelBytes = "do-not-modify".getBytes(StandardCharsets.UTF_8);
    Files.write(sentinelFile, sentinelBytes);
    Path missingArchive = temporary.resolve("never-opened-archive.bsa");

    // Safe default unpack.
    TestConsole safeUnpackConsole = TestConsole.attached().cancellationUnavailable(true);
    Outcome safeUnpack =
        invoke(
            safeUnpackConsole,
            "unpack",
            missingArchive.toString(),
            unpackDest.toString(),
            "--replace");
    assertEquals(1, safeUnpack.status());
    assertEquals("", safeUnpack.output());
    assertEquals(
        "Error: [capability] operation=unpack console.ctrl-c=unavailable",
        safeUnpack.error().trim());
    assertEquals(List.of(sentinelFile), directoryEntries(unpackDest));
    assertArrayEquals(sentinelBytes, Files.readAllBytes(sentinelFile));
    assertEquals(0, safeUnpackConsole.registrationCount());
    assertEquals(0, safeUnpackConsole.closeCount());
    assertEquals(0, safeUnpackConsole.nanoTimeCount());

    // bsarch-1.0/v1 unpack (fails before jbsa or GetACP; routes capability error to stdout).
    TestConsole profileUnpackConsole = TestConsole.attached().cancellationUnavailable(true);
    Outcome profileUnpack =
        invoke(
            profileUnpackConsole,
            "--compatibility-profile=bsarch-1.0/v1",
            "unpack",
            missingArchive.toString(),
            unpackDest.toString());
    assertEquals(1, profileUnpack.status());
    assertEquals(
        "Error: [capability] operation=unpack console.ctrl-c=unavailable",
        profileUnpack.output().trim());
    assertEquals("", profileUnpack.error());
    assertEquals(List.of(sentinelFile), directoryEntries(unpackDest));
    assertArrayEquals(sentinelBytes, Files.readAllBytes(sentinelFile));
    assertEquals(0, profileUnpackConsole.registrationCount());
    assertEquals(0, profileUnpackConsole.closeCount());
    assertEquals(0, profileUnpackConsole.nanoTimeCount());
  }

  /**
   * Provokes a real Secondary Failure through CliApplication.run and BethesdaArchives.standard() by
   * failing the progress observer clock during CLEANUP after a PREFLIGHT target-exists failure,
   * verifying role=primary before role=secondary, exit 1, and no leaked exception messages
   * (JBSA-CLI-011).
   */
  @Test
  void realSecondaryFailureFromCleanupObserverRendersPrimaryThenSecondaryAndExitsOne()
      throws Exception {
    Path source = createMultiFileSource("secondary-src", 2);
    Path existingTarget = temporary.resolve("secondary-existing.bsa");
    byte[] existingBytes = "original-existing-archive".getBytes(StandardCharsets.UTF_8);
    Files.write(existingTarget, existingBytes);

    // 1. Real Secondary Failure on pack.
    ByteArrayOutputStream packStdout = new ByteArrayOutputStream();
    ByteArrayOutputStream packStderr = new ByteArrayOutputStream();
    AtomicBoolean packThrew = new AtomicBoolean();
    TestConsole packConsole = TestConsole.attached();
    packConsole.onNanoTime(
        () -> {
          packConsole.advanceMillis(100);
          if (!packThrew.get()
              && packStderr.toString(StandardCharsets.UTF_8).contains("phase=CLEANUP")) {
            packThrew.set(true);
            throw new IllegalStateException("simulated-pack-cleanup-observer-boom");
          }
        });
    Outcome packOutcome =
        invokeWithBuffers(
            packConsole,
            packStdout,
            packStderr,
            "pack",
            source.toString(),
            existingTarget.toString(),
            "-tes3");
    assertTrue(packThrew.get(), "Expected observer clock failure during pack CLEANUP");
    assertEquals(1, packOutcome.status());
    assertEquals("", packOutcome.output());
    assertArrayEquals(existingBytes, Files.readAllBytes(existingTarget));
    assertEquals(1, packConsole.registrationCount());
    assertEquals(1, packConsole.closeCount());
    assertFalse(packConsole.hasActiveRegistration());
    assertPrimaryFollowedBySecondaryFailure(
        packOutcome.error(),
        "Error: [policy] role=primary phase=PREFLIGHT",
        "extraction.target-exists",
        "Error: [observer] role=secondary phase=CLEANUP",
        "operation.observer-failed",
        "simulated-pack-cleanup-observer-boom");

    // 2. Real Secondary Failure on unpack.
    Path archive = packTes3Archive("secondary-unpack.bsa", source);
    Path unpackDest = Files.createDirectory(temporary.resolve("secondary-unpack-dest"));
    Path existingExtracted =
        Files.createDirectory(unpackDest.resolve("meshes")).resolve("item1.nif");
    byte[] existingExtractedBytes = "preexisting-loose-file".getBytes(StandardCharsets.UTF_8);
    Files.write(existingExtracted, existingExtractedBytes);

    ByteArrayOutputStream unpackStdout = new ByteArrayOutputStream();
    ByteArrayOutputStream unpackStderr = new ByteArrayOutputStream();
    AtomicBoolean unpackThrew = new AtomicBoolean();
    TestConsole unpackConsole = TestConsole.attached();
    unpackConsole.onNanoTime(
        () -> {
          unpackConsole.advanceMillis(100);
          if (!unpackThrew.get()
              && unpackStderr.toString(StandardCharsets.UTF_8).contains("phase=CLEANUP")) {
            unpackThrew.set(true);
            throw new IllegalStateException("simulated-unpack-cleanup-observer-boom");
          }
        });
    Outcome unpackOutcome =
        invokeWithBuffers(
            unpackConsole,
            unpackStdout,
            unpackStderr,
            "unpack",
            archive.toString(),
            unpackDest.toString());
    assertTrue(unpackThrew.get(), "Expected observer clock failure during unpack CLEANUP");
    assertEquals(1, unpackOutcome.status());
    assertEquals("", unpackOutcome.output());
    assertArrayEquals(existingExtractedBytes, Files.readAllBytes(existingExtracted));
    assertEquals(1, unpackConsole.registrationCount());
    assertEquals(1, unpackConsole.closeCount());
    assertFalse(unpackConsole.hasActiveRegistration());
    assertPrimaryFollowedBySecondaryFailure(
        unpackOutcome.error(),
        "Error: [policy] role=primary phase=PREFLIGHT",
        "extraction.target-exists",
        "Error: [observer] role=secondary phase=CLEANUP",
        "operation.observer-failed",
        "simulated-unpack-cleanup-observer-boom");
  }

  // The compatibility profile reads the Windows active ANSI code page (GetACP).
  @Test
  @EnabledOnOs(OS.WINDOWS)
  void profileRealSecondaryFailureRoutesPrimaryAndSecondaryToStdoutOnWindows() throws Exception {
    Path emptySource = Files.createDirectory(temporary.resolve("profile-secondary-empty"));
    Path target = temporary.resolve("profile-secondary.bsa");

    ByteArrayOutputStream stdout = new ByteArrayOutputStream();
    ByteArrayOutputStream stderr = new ByteArrayOutputStream();
    AtomicBoolean threw = new AtomicBoolean();
    TestConsole console = TestConsole.attached();
    console.onNanoTime(
        () -> {
          console.advanceMillis(100);
          if (!threw.get() && stderr.toString(StandardCharsets.UTF_8).contains("phase=CLEANUP")) {
            threw.set(true);
            throw new IllegalStateException("simulated-profile-cleanup-boom");
          }
        });
    Outcome outcome =
        invokeWithBuffers(
            console,
            stdout,
            stderr,
            "--compatibility-profile=bsarch-1.0/v1",
            "pack",
            emptySource.toString(),
            target.toString(),
            "-tes3");
    assertTrue(threw.get());
    assertEquals(1, outcome.status());
    assertTrue(outcome.error().contains("Progress: operation=PACK"), outcome.error());
    assertFalse(outcome.error().contains("Error:"), outcome.error());
    assertTrue(Files.notExists(target));
    assertPrimaryFollowedBySecondaryFailure(
        outcome.output(),
        "Error: [policy] role=primary phase=PREFLIGHT",
        "tes3.empty-entry-set",
        "Error: [observer] role=secondary phase=CLEANUP",
        "operation.observer-failed",
        "simulated-profile-cleanup-boom");
  }

  private static void assertPrimaryFollowedBySecondaryFailure(
      String diagnostics,
      String primaryPrefix,
      String primaryDiagnosticId,
      String secondaryPrefix,
      String secondaryDiagnosticId,
      String forbiddenCauseMessage) {
    List<String> errorLines =
        diagnostics.lines().filter(line -> line.startsWith("Error: ")).toList();
    int primaryIndex = -1;
    int secondaryIndex = -1;
    int primaryDiagIndex = -1;
    int secondaryDiagIndex = -1;
    for (int i = 0; i < errorLines.size(); i++) {
      String line = errorLines.get(i);
      if (primaryIndex < 0
          && line.startsWith(primaryPrefix)
          && line.contains("diagnostic=Optional[" + primaryDiagnosticId + "]")) {
        primaryIndex = i;
      } else if (secondaryIndex < 0
          && line.startsWith(secondaryPrefix)
          && line.contains("diagnostic=Optional[" + secondaryDiagnosticId + "]")) {
        secondaryIndex = i;
      } else if (primaryDiagIndex < 0 && line.startsWith("Error: [" + primaryDiagnosticId + "]")) {
        primaryDiagIndex = i;
      } else if (secondaryDiagIndex < 0
          && line.startsWith("Error: [" + secondaryDiagnosticId + "]")) {
        secondaryDiagIndex = i;
      }
    }
    assertTrue(primaryIndex >= 0, "Missing primary failure record:\n" + diagnostics);
    assertTrue(secondaryIndex > primaryIndex, "Secondary must follow primary:\n" + diagnostics);
    assertTrue(
        primaryDiagIndex > secondaryIndex,
        "Diagnostics must follow failure records:\n" + diagnostics);
    assertTrue(
        secondaryDiagIndex > secondaryIndex,
        "Observer diagnostic must follow failure records:\n" + diagnostics);
    assertFalse(diagnostics.contains(forbiddenCauseMessage), diagnostics);
    assertFalse(diagnostics.contains("IllegalStateException"), diagnostics);
  }

  /**
   * Direct CliApplication.renderFailure renders Primary Failure, multiple Secondary Failures,
   * retained Conformance Diagnostics, and exact ArtifactState.RESIDUAL_STAGING paths in Logical
   * Plan Order onto both safe-default stderr and bsarch-1.0/v1 stdout streams without leaking
   * exception messages or prose explanations (JBSA-CLI-011).
   */
  @Test
  void renderFailureEmitsPrimaryMultipleSecondariesDiagnosticsAndResidualArtifactsInLogicalOrder() {
    Path archivePath = temporary.resolve("out").resolve("mod.bsa");
    Path restoredPath = temporary.resolve("out").resolve("mod.bsa");
    Path residualPart1 = temporary.resolve("out").resolve(".jbsa-stage-1").resolve("mod.bsa.tmp");
    Path residualPart2 = temporary.resolve("out").resolve(".jbsa-stage-1").resolve("mod2.bsa.tmp");

    DiagnosticLocation publishLocation =
        new DiagnosticLocation(
            Optional.of(archivePath),
            OptionalLong.of(1),
            Optional.of("meshes/hero.nif"),
            Optional.of("publish"),
            Optional.of(new DiagnosticLocation.ByteSpan(64, 128)),
            Optional.of(residualPart1));
    DiagnosticLocation rollbackLocation =
        new DiagnosticLocation(
            Optional.of(archivePath),
            OptionalLong.of(0),
            Optional.empty(),
            Optional.empty(),
            Optional.empty(),
            Optional.of(restoredPath));

    Failure primary =
        new Failure(
            FailureKind.DESTINATION,
            OperationPhase.PUBLISHING,
            OptionalLong.of(1),
            Optional.of("destination.publish-failed"),
            Optional.of(publishLocation),
            Optional.of(new IllegalStateException("secret-primary-exception-message")));
    Failure secondaryFirst =
        new Failure(
            FailureKind.DESTINATION,
            OperationPhase.CLEANUP,
            OptionalLong.of(0),
            Optional.of("cleanup.rollback-failed"),
            Optional.of(rollbackLocation),
            Optional.of(new IOException("secret-secondary-one-message")));
    Failure secondarySecond =
        new Failure(
            FailureKind.OBSERVER,
            OperationPhase.CLEANUP,
            OptionalLong.empty(),
            Optional.of("operation.observer-failed"),
            Optional.of(DiagnosticLocation.operation()),
            Optional.of(new RuntimeException("secret-secondary-two-message")));

    TreeMap<String, String> warningValues = new TreeMap<>();
    warningValues.put("codec", "lz4");
    warningValues.put("entry", "meshes/hero.nif");
    Diagnostic warning =
        new Diagnostic(
            "archive.noncanonical-header",
            DiagnosticSeverity.WARNING,
            Operation.PACK,
            OperationPhase.PREFLIGHT,
            publishLocation,
            warningValues,
            Optional.of("non-conformance-warning-explanation"));

    TreeMap<String, String> errorValues = new TreeMap<>();
    errorValues.put("stage", "atomic-rename");
    Diagnostic error =
        new Diagnostic(
            "destination.publish-failed",
            DiagnosticSeverity.ERROR,
            Operation.PACK,
            OperationPhase.PUBLISHING,
            publishLocation,
            errorValues,
            Optional.of("non-conformance-error-explanation"));

    List<Artifact> artifacts =
        List.of(
            new Artifact(restoredPath, 0, ArtifactState.RESTORED),
            new Artifact(residualPart1, 1, ArtifactState.RESIDUAL_STAGING),
            new Artifact(residualPart2, 2, ArtifactState.RESIDUAL_STAGING));

    ArchiveException failure =
        new ArchiveException(
            "secret-top-level-message",
            primary,
            List.of(warning, error),
            artifacts,
            Optional.empty(),
            List.of(secondaryFirst, secondarySecond));

    List<String> expectedLines =
        List.of(
            "Error: [destination] role=primary phase=PUBLISHING ordinal=OptionalLong[1]"
                + " diagnostic=Optional[destination.publish-failed] location=Optional["
                + publishLocation
                + "]",
            "Error: [destination] role=secondary phase=CLEANUP ordinal=OptionalLong[0]"
                + " diagnostic=Optional[cleanup.rollback-failed] location=Optional["
                + rollbackLocation
                + "]",
            "Error: [observer] role=secondary phase=CLEANUP ordinal=OptionalLong.empty"
                + " diagnostic=Optional[operation.observer-failed] location=Optional["
                + DiagnosticLocation.operation()
                + "]",
            "Warning: [archive.noncanonical-header] operation=PACK phase=PREFLIGHT location="
                + publishLocation
                + " values={codec=lz4, entry=meshes/hero.nif}",
            "Error: [destination.publish-failed] operation=PACK phase=PUBLISHING location="
                + publishLocation
                + " values={stage=atomic-rename}",
            "Artifact: ordinal=0 state=RESTORED path=" + restoredPath,
            "Artifact: ordinal=1 state=RESIDUAL_STAGING path=" + residualPart1,
            "Artifact: ordinal=2 state=RESIDUAL_STAGING path=" + residualPart2);

    // Safe default diagnostics stream (stderr).
    ByteArrayOutputStream safeStderr = new ByteArrayOutputStream();
    try (PrintStream err = new PrintStream(safeStderr, true, StandardCharsets.UTF_8)) {
      CliApplication.renderFailure(failure, err);
    }
    String safeRendered = safeStderr.toString(StandardCharsets.UTF_8);
    assertEquals(expectedLines, safeRendered.lines().toList(), safeRendered);
    assertNoLeakedProseOrMessages(safeRendered);

    // Compatibility profile bsarch-1.0/v1 diagnostics stream (stdout).
    ByteArrayOutputStream profileStdout = new ByteArrayOutputStream();
    try (PrintStream out = new PrintStream(profileStdout, true, StandardCharsets.UTF_8)) {
      CliApplication.renderFailure(failure, out);
    }
    String profileRendered = profileStdout.toString(StandardCharsets.UTF_8);
    assertEquals(expectedLines, profileRendered.lines().toList(), profileRendered);
    assertNoLeakedProseOrMessages(profileRendered);

    // ArchiveCancelledException with a cleanup Secondary Failure and RESIDUAL_STAGING artifact.
    Failure cancelledPrimary =
        new Failure(
            FailureKind.CANCELLED,
            OperationPhase.PROCESSING,
            OptionalLong.of(0),
            Optional.of("operation.cancelled"),
            Optional.of(DiagnosticLocation.operation()),
            Optional.empty());
    ArchiveCancelledException cancelled =
        new ArchiveCancelledException(
            "secret-cancelled-message",
            cancelledPrimary,
            List.of(),
            List.of(new Artifact(residualPart1, 0, ArtifactState.RESIDUAL_STAGING)),
            Optional.empty(),
            List.of(secondaryFirst));

    ByteArrayOutputStream cancelledBuf = new ByteArrayOutputStream();
    try (PrintStream stream = new PrintStream(cancelledBuf, true, StandardCharsets.UTF_8)) {
      CliApplication.renderFailure(cancelled, stream);
    }
    String cancelledRendered = cancelledBuf.toString(StandardCharsets.UTF_8);
    assertEquals(
        List.of(
            "Error: [cancelled] role=primary phase=PROCESSING ordinal=OptionalLong[0]"
                + " diagnostic=Optional[operation.cancelled] location=Optional["
                + DiagnosticLocation.operation()
                + "]",
            "Error: [destination] role=secondary phase=CLEANUP ordinal=OptionalLong[0]"
                + " diagnostic=Optional[cleanup.rollback-failed] location=Optional["
                + rollbackLocation
                + "]",
            "Artifact: ordinal=0 state=RESIDUAL_STAGING path=" + residualPart1),
        cancelledRendered.lines().toList(),
        cancelledRendered);
    assertFalse(cancelledRendered.contains("secret-cancelled-message"), cancelledRendered);
  }

  private static void assertNoLeakedProseOrMessages(String rendered) {
    assertFalse(rendered.contains("secret-top-level-message"), rendered);
    assertFalse(rendered.contains("secret-primary-exception-message"), rendered);
    assertFalse(rendered.contains("secret-secondary-one-message"), rendered);
    assertFalse(rendered.contains("secret-secondary-two-message"), rendered);
    assertFalse(rendered.contains("non-conformance-warning-explanation"), rendered);
    assertFalse(rendered.contains("non-conformance-error-explanation"), rendered);
    assertFalse(rendered.contains("IllegalStateException"), rendered);
    assertFalse(rendered.contains("RuntimeException"), rendered);
    assertFalse(rendered.contains("IOException"), rendered);
  }
}

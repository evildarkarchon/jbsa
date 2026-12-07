package io.github.evildarkarchon.jbsa.cli;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertInstanceOf;
import static org.junit.jupiter.api.Assertions.assertTrue;

import io.github.evildarkarchon.jbsa.ArchiveException;
import io.github.evildarkarchon.jbsa.Artifact;
import io.github.evildarkarchon.jbsa.ArtifactState;
import io.github.evildarkarchon.jbsa.CompatibilityProfile;
import io.github.evildarkarchon.jbsa.Diagnostic;
import io.github.evildarkarchon.jbsa.DiagnosticLocation;
import io.github.evildarkarchon.jbsa.DiagnosticSeverity;
import io.github.evildarkarchon.jbsa.Failure;
import io.github.evildarkarchon.jbsa.FailureKind;
import io.github.evildarkarchon.jbsa.Operation;
import io.github.evildarkarchon.jbsa.OperationPhase;
import java.io.ByteArrayOutputStream;
import java.io.PrintStream;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.Optional;
import java.util.OptionalLong;
import java.util.TreeMap;
import java.util.concurrent.atomic.AtomicBoolean;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.condition.EnabledOnOs;
import org.junit.jupiter.api.condition.OS;
import org.junit.jupiter.api.io.TempDir;

/** Targeted in-process tests for Invocation.Result and CliApplication. */
final class CliApplicationTest {
  @TempDir Path temporary;

  private record Outcome(int status, String output, String error) {}

  private static Outcome invoke(Console console, String... arguments) {
    ByteArrayOutputStream stdout = new ByteArrayOutputStream();
    ByteArrayOutputStream stderr = new ByteArrayOutputStream();
    int status;
    try (PrintStream out = new PrintStream(stdout, true, StandardCharsets.UTF_8);
        PrintStream err = new PrintStream(stderr, true, StandardCharsets.UTF_8)) {
      status = CliApplication.run(arguments, out, err, console);
    }
    return new Outcome(
        status, stdout.toString(StandardCharsets.UTF_8), stderr.toString(StandardCharsets.UTF_8));
  }

  /**
   * Invalid invocations return a sealed result that carries the recognized compatibility profile
   * only when bsarch-1.0/v1 was parsed at position zero.
   */
  @Test
  void invocationParseCarriesRecognizedProfileOnInvalidSyntax() {
    Invocation.Result safeInvalid = Invocation.parse(new String[] {"pack", "source"});
    Invocation.Result.Invalid safe = assertInstanceOf(Invocation.Result.Invalid.class, safeInvalid);
    assertEquals(Optional.empty(), safe.profile());
    assertFalse(safe.reason().isEmpty());

    Invocation.Result unknownProfile =
        Invocation.parse(new String[] {"--compatibility-profile=unknown/v1", "archive.bsa"});
    Invocation.Result.Invalid unknown =
        assertInstanceOf(Invocation.Result.Invalid.class, unknownProfile);
    assertEquals(Optional.empty(), unknown.profile());

    Invocation.Result profiledInvalid =
        Invocation.parse(new String[] {"--compatibility-profile=bsarch-1.0/v1", "pack", "source"});
    Invocation.Result.Invalid profiled =
        assertInstanceOf(Invocation.Result.Invalid.class, profiledInvalid);
    assertEquals(Optional.of(CompatibilityProfile.BSARCH_1_0_V1), profiled.profile());
    assertFalse(profiled.reason().isEmpty());

    Invocation.Result profiledOnly =
        Invocation.parse(new String[] {"--compatibility-profile=bsarch-1.0/v1"});
    Invocation.Result.Invalid onlyProfile =
        assertInstanceOf(Invocation.Result.Invalid.class, profiledOnly);
    assertEquals(Optional.of(CompatibilityProfile.BSARCH_1_0_V1), onlyProfile.profile());

    Invocation.Result parsed = Invocation.parse(new String[] {"--version"});
    Invocation.Result.Parsed ok = assertInstanceOf(Invocation.Result.Parsed.class, parsed);
    assertEquals("version", ok.invocation().operation());
  }

  /** Classpath --version falls back to "development" when no named module descriptor is present. */
  @Test
  void versionFallsBackToDevelopmentOnClassPath() {
    assertFalse(Main.class.getModule().isNamed());
    Outcome outcome = invoke(TestConsole.detached(), "--version");
    assertEquals(0, outcome.status());
    assertTrue(
        outcome.output().startsWith("JBSA development"),
        () -> "Expected development fallback, got: " + outcome.output());
    assertTrue(
        outcome
            .output()
            .contains(
                "bsarch-1.0/v1 SHA-256 " + CompatibilityProfile.BSARCH_1_0_V1.contentDigest()),
        outcome.output());
    assertEquals("", outcome.error());
  }

  /**
   * Single-place profile routing sends both invalid invocations and runtime diagnostics to stderr
   * by default and to stdout whenever bsarch-1.0/v1 was parsed at position zero.
   */
  @Test
  void singlePlaceProfileRoutingAppliesToInvalidInvocationsAndRuntimeFailures() {
    Outcome safeInvalid = invoke(TestConsole.detached(), "pack", "source");
    assertEquals(2, safeInvalid.status());
    assertEquals("", safeInvalid.output());
    assertTrue(safeInvalid.error().startsWith("Error: [invocation] "), safeInvalid.error());

    Outcome unknownProfile =
        invoke(TestConsole.detached(), "--compatibility-profile=unknown/v1", "missing.bsa");
    assertEquals(2, unknownProfile.status());
    assertEquals("", unknownProfile.output());
    assertTrue(unknownProfile.error().startsWith("Error: [invocation] "), unknownProfile.error());

    Outcome profiledInvalid =
        invoke(TestConsole.detached(), "--compatibility-profile=bsarch-1.0/v1", "pack", "source");
    assertEquals(2, profiledInvalid.status());
    assertTrue(
        profiledInvalid.output().startsWith("Error: [invocation] "), profiledInvalid.output());
    assertEquals("", profiledInvalid.error());

    Path missing = temporary.resolve("missing.bsa");
    Outcome safeMissing = invoke(TestConsole.detached(), missing.toString());
    assertEquals(1, safeMissing.status());
    assertEquals("", safeMissing.output());
    assertTrue(safeMissing.error().startsWith("Error: [source]"), safeMissing.error());

    Outcome profiledMissing =
        invoke(TestConsole.detached(), "--compatibility-profile=bsarch-1.0/v1", missing.toString());
    assertEquals(1, profiledMissing.status());
    assertTrue(profiledMissing.output().startsWith("Error: [source]"), profiledMissing.output());
    assertEquals("", profiledMissing.error());
  }

  /**
   * Cancellation registration stays active while mutating output records are written and closes
   * cleanly before CliApplication.run returns; unavailable cancellation fails before mutation.
   */
  @Test
  void cancellationScopeSpansMutationAndRecordOutputAndFailsClosedWhenUnavailable()
      throws Exception {
    Path source = Files.createDirectory(temporary.resolve("src"));
    Path meshes = Files.createDirectory(source.resolve("meshes"));
    Files.writeString(meshes.resolve("a.nif"), "hello");
    Path archive = temporary.resolve("scoped.bsa");

    TestConsole console = TestConsole.detached();
    AtomicBoolean activeDuringRecordOutput = new AtomicBoolean();
    ByteArrayOutputStream rawOut = new ByteArrayOutputStream();
    ByteArrayOutputStream rawErr = new ByteArrayOutputStream();
    PrintStream observingOut =
        new PrintStream(rawOut, true, StandardCharsets.UTF_8) {
          @Override
          public void println(String line) {
            if (line != null && line.startsWith("Archive part: ")) {
              activeDuringRecordOutput.set(console.hasActiveRegistration());
            }
            super.println(line);
          }
        };
    int status;
    try (observingOut;
        PrintStream err = new PrintStream(rawErr, true, StandardCharsets.UTF_8)) {
      status =
          CliApplication.run(
              new String[] {"pack", source.toString(), archive.toString(), "-tes3"},
              observingOut,
              err,
              console);
    }
    assertEquals(0, status, rawErr.toString(StandardCharsets.UTF_8));
    assertTrue(activeDuringRecordOutput.get());
    assertEquals(1, console.registrationCount());
    assertEquals(1, console.closeCount());
    assertFalse(console.hasActiveRegistration());

    Path blocked = temporary.resolve("blocked.bsa");
    TestConsole unavailable = TestConsole.detached().cancellationUnavailable(true);
    Outcome failed = invoke(unavailable, "pack", source.toString(), blocked.toString(), "-tes3");
    assertEquals(1, failed.status());
    assertEquals("", failed.output());
    assertEquals(
        "Error: [capability] operation=pack console.ctrl-c=unavailable", failed.error().trim());
    assertTrue(Files.notExists(blocked));
    assertEquals(0, unavailable.registrationCount());
  }

  /**
   * renderFailure emits Primary Failure, Secondary Failures, retained Diagnostics, and affected
   * Artifact States including exact RESIDUAL_STAGING paths in order.
   */
  @Test
  void renderFailureEmitsPrimarySecondaryDiagnosticsAndResidualArtifacts() {
    Path residual = temporary.resolve("staging").resolve("archive.bsa.tmp-1");
    Failure primary =
        new Failure(
            FailureKind.DESTINATION,
            OperationPhase.PUBLISHING,
            OptionalLong.of(0),
            Optional.of("destination.publish-failed"),
            Optional.of(DiagnosticLocation.operation()),
            Optional.empty());
    Failure secondary =
        new Failure(
            FailureKind.DESTINATION,
            OperationPhase.CLEANUP,
            OptionalLong.empty(),
            Optional.of("cleanup.residual-staging"),
            Optional.of(DiagnosticLocation.operation()),
            Optional.empty());
    TreeMap<String, String> values = new TreeMap<>();
    values.put("stage", "rename");
    Diagnostic diagnostic =
        new Diagnostic(
            "destination.publish-failed",
            DiagnosticSeverity.ERROR,
            Operation.PACK,
            OperationPhase.PUBLISHING,
            DiagnosticLocation.operation(),
            values,
            Optional.empty());
    Artifact artifact = new Artifact(residual, 0, ArtifactState.RESIDUAL_STAGING);
    ArchiveException failure =
        new ArchiveException(
            "ignored exception message",
            primary,
            List.of(diagnostic),
            List.of(artifact),
            Optional.empty(),
            List.of(secondary));

    ByteArrayOutputStream buffer = new ByteArrayOutputStream();
    try (PrintStream stream = new PrintStream(buffer, true, StandardCharsets.UTF_8)) {
      CliApplication.renderFailure(failure, stream);
    }
    String rendered = buffer.toString(StandardCharsets.UTF_8);
    List<String> lines = rendered.lines().toList();
    assertEquals(4, lines.size(), rendered);
    assertTrue(
        lines.get(0).startsWith("Error: [destination] role=primary phase=PUBLISHING"),
        lines.get(0));
    assertTrue(
        lines.get(1).startsWith("Error: [destination] role=secondary phase=CLEANUP"), lines.get(1));
    assertTrue(
        lines.get(2).startsWith("Error: [destination.publish-failed] operation=PACK"),
        lines.get(2));
    assertEquals("Artifact: ordinal=0 state=RESIDUAL_STAGING path=" + residual, lines.get(3));
    assertFalse(rendered.contains("ignored exception message"));
  }

  /**
   * In-process CliApplication execution runs directly against BethesdaArchives.standard() with
   * native access granted to the test JVM, supporting SSE LZ4 frame pack, inspect, and unpack.
   */
  @Test
  void inProcessExecutionSupportsLz4AndNativeAccess() throws Exception {
    assertTrue(Main.class.getModule().isNativeAccessEnabled());
    Path source = Files.createDirectory(temporary.resolve("sse-src"));
    Path meshes = Files.createDirectory(source.resolve("meshes"));
    String payload = "skyrim-special-edition-lz4-frame-".repeat(64);
    Files.writeString(meshes.resolve("mesh.nif"), payload);
    Path archive = temporary.resolve("sse.bsa");
    Path extracted = Files.createDirectory(temporary.resolve("sse-out"));

    Outcome packed =
        invoke(
            TestConsole.detached(),
            "pack",
            source.toString(),
            archive.toString(),
            "-sse",
            "-z:lz4f");
    assertEquals(0, packed.status(), packed.error());
    assertTrue(packed.output().contains("Selector: -sse"), packed.output());
    assertTrue(Files.isRegularFile(archive));

    Outcome inspected = invoke(TestConsole.detached(), archive.toString(), "-list");
    assertEquals(0, inspected.status(), inspected.error());
    assertTrue(inspected.output().contains("Family: SSE_BSA"), inspected.output());
    assertTrue(inspected.output().contains("Codec: LZ4_FRAME"), inspected.output());

    Outcome unpacked =
        invoke(TestConsole.detached(), "unpack", archive.toString(), extracted.toString());
    assertEquals(0, unpacked.status(), unpacked.error());
    assertEquals(payload, Files.readString(extracted.resolve("meshes").resolve("mesh.nif")));
  }

  // The compatibility profile reads the Windows active ANSI code page (GetACP).
  @Test
  @EnabledOnOs(OS.WINDOWS)
  void inProcessCompatibilityProfilePackUsesWindowsNativeAccess() throws Exception {
    Path source = Files.createDirectory(temporary.resolve("profile-src"));
    Path meshes = Files.createDirectory(source.resolve("meshes"));
    Files.writeString(meshes.resolve("a.nif"), "profile-payload");
    Path archive = temporary.resolve("profile.bsa");

    Outcome packed =
        invoke(
            TestConsole.detached(),
            "--compatibility-profile=bsarch-1.0/v1",
            "pack",
            source.toString(),
            archive.toString(),
            "-tes3");
    assertEquals(0, packed.status(), packed.output() + packed.error());
    assertEquals("", packed.error());
    assertTrue(Files.isRegularFile(archive));
  }
}

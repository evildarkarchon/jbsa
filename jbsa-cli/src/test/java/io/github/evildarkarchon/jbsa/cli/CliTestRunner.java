package io.github.evildarkarchon.jbsa.cli;

import io.github.evildarkarchon.jbsa.ArchiveException;
import io.github.evildarkarchon.jbsa.CompatibilityProfile;
import java.io.ByteArrayOutputStream;
import java.io.PrintStream;
import java.nio.charset.StandardCharsets;
import java.util.Optional;

/** Shared in-process UTF-8 test runner for {@link CliApplication} entry points. */
final class CliTestRunner {
  private CliTestRunner() {}

  /** Captured exit status and UTF-8 standard output and standard error streams. */
  record Result(int status, String output, String error) {}

  /** Runs {@link CliApplication#run} with a detached test console and captures UTF-8 stdio. */
  static Result run(String... arguments) {
    return run(TestConsole.detached(), arguments);
  }

  /** Runs {@link CliApplication#run} with the supplied console and captures UTF-8 stdio. */
  static Result run(Console console, String... arguments) {
    return runWithBuffers(
        console, new ByteArrayOutputStream(), new ByteArrayOutputStream(), arguments);
  }

  /**
   * Runs {@link CliApplication#run} against caller-supplied UTF-8 buffers so console hooks can
   * observe streamed output during execution.
   */
  static Result runWithBuffers(
      Console console,
      ByteArrayOutputStream stdout,
      ByteArrayOutputStream stderr,
      String... arguments) {
    int status;
    try (PrintStream out = new PrintStream(stdout, true, StandardCharsets.UTF_8);
        PrintStream err = new PrintStream(stderr, true, StandardCharsets.UTF_8)) {
      status = CliApplication.run(arguments, out, err, console);
    }
    return new Result(
        status, stdout.toString(StandardCharsets.UTF_8), stderr.toString(StandardCharsets.UTF_8));
  }

  /**
   * Runs {@link CliApplication#renderFailure} against fresh UTF-8 stdout and stderr streams so
   * callers can verify both stream routing and rendered records.
   */
  static Result renderFailure(ArchiveException failure, Optional<CompatibilityProfile> profile) {
    ByteArrayOutputStream stdout = new ByteArrayOutputStream();
    ByteArrayOutputStream stderr = new ByteArrayOutputStream();
    try (PrintStream out = new PrintStream(stdout, true, StandardCharsets.UTF_8);
        PrintStream err = new PrintStream(stderr, true, StandardCharsets.UTF_8)) {
      CliApplication.renderFailure(failure, profile, out, err);
    }
    return new Result(
        0, stdout.toString(StandardCharsets.UTF_8), stderr.toString(StandardCharsets.UTF_8));
  }
}

package io.github.evildarkarchon.jbsa.cli;

import java.io.PrintStream;
import java.nio.charset.StandardCharsets;

/** Launches the thin JBSA command-line consumer. */
public final class Main {
  private Main() {}

  /**
   * Starts the CLI and exits with its process-level outcome.
   *
   * @param arguments command-line arguments with path spelling retained
   */
  static void main(String[] arguments) {
    PrintStream output = new PrintStream(System.out, true, StandardCharsets.UTF_8);
    PrintStream error = new PrintStream(System.err, true, StandardCharsets.UTF_8);
    int status = CliApplication.run(arguments, output, error, WindowsConsole.system());
    System.exit(status);
  }
}

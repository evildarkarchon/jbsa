package io.github.evildarkarchon.jbsa.internal.io;

import static org.junit.jupiter.api.Assertions.*;

import io.github.evildarkarchon.jbsa.*;
import java.nio.file.Path;
import java.util.List;
import java.util.OptionalLong;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

/**
 * Both stop signals pass every catch site unchanged (ADR-0006). No I/O or extraction path that
 * structures its own failures may turn a stop into a Failure Kind: the session's stop reaches the
 * operation template, and a worker's stop reaches its runner.
 */
class StopSignalTest {
  /**
   * A parallel extraction worker stopped inside its copy loop, behind an earlier failure, hands its
   * stop to the runner. It is never admitted as a DESTINATION failure of its own entry.
   */
  @Test
  void workerStopInTheExtractionCopyLoopIsNotADestinationFailure(@TempDir Path directory)
      throws Exception {
    var copying = new CountDownLatch(1);
    var limits = ResourceLimits.standard();
    var operation =
        new OperationSession(
            Operation.EXTRACT, limits, DiagnosticPolicy.standard(), OperationControl.standard());
    Path root = directory.resolve("out");
    var failing =
        new PublicationTransaction.Entry(
            "first.bin",
            output -> {
              try {
                assertTrue(copying.await(30, TimeUnit.SECONDS));
              } catch (InterruptedException interrupted) {
                throw new AssertionError(interrupted);
              }
              throw IoContext.source(directory.resolve("input.bsa"), Operation.EXTRACT)
                  .at(OperationPhase.PROCESSING, OptionalLong.of(0))
                  .failure(FailureKind.FORMAT, "fixture.corrupt-payload", null);
            },
            1,
            0);
    var stopped =
        new PublicationTransaction.Entry(
            "second.bin",
            output -> {
              copying.countDown();
              // The copy loop's own checkpoint: it stops once the earlier entry has failed.
              long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(30);
              while (System.nanoTime() < deadline) {
                output.checkpointWork();
                Thread.onSpinWait();
              }
              throw new AssertionError("The worker was never stopped");
            },
            1,
            1);
    var plan =
        new PublicationTransaction.Plan.Extraction(
            root,
            List.of(failing, stopped),
            TargetPolicy.FAIL,
            new WorkerSelection.UpTo(2),
            ordinal -> {},
            PublicationTransaction.SourceClose.NONE);

    var failure =
        assertThrows(
            ArchiveException.class,
            () ->
                Publications.run(
                    operation, plan, limits, new PublicationTransaction.FileActions()));

    assertEquals(FailureKind.FORMAT, failure.kind());
    assertEquals(OptionalLong.of(0), failure.primaryFailure().ordinal());
    assertTrue(
        failure.secondaryFailures().stream()
            .noneMatch(
                secondary ->
                    secondary.ordinal().equals(OptionalLong.of(1))
                        && secondary.phase() == OperationPhase.PROCESSING),
        () -> failure.secondaryFailures().toString());
  }
}

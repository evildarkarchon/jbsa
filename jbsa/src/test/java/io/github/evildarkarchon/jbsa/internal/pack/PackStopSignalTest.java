package io.github.evildarkarchon.jbsa.internal.pack;

import static org.junit.jupiter.api.Assertions.*;

import io.github.evildarkarchon.jbsa.*;
import io.github.evildarkarchon.jbsa.internal.io.IoContext;
import io.github.evildarkarchon.jbsa.internal.io.OperationSession;
import io.github.evildarkarchon.jbsa.internal.io.ResourceBudget;
import java.io.ByteArrayInputStream;
import java.io.IOException;
import java.nio.channels.Channels;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.Optional;
import java.util.OptionalLong;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

/**
 * Verifies pack-side stop-signal propagation (ADR-0006): {@code OperationStopped} through {@link
 * PackSources#consume} and {@link SourceFile#consume} reaches the operation template unchanged, and
 * {@code WorkerStopped} raised during parallel pack source consumption passes unchanged to {@code
 * OrderedWorkerRunner} without becoming a {@link FailureKind#SOURCE} failure.
 */
final class PackStopSignalTest {
  private static final ArchiveEncoding GENERAL =
      new ArchiveEncoding(
          Optional.of(new WireVersion(1)), Optional.of(Ba2Subtype.GNRL), OptionalLong.empty());

  /**
   * The session's stop, raised by a reader's checkpoint inside {@link PackSources#consume} for a
   * generated and a loose source, reaches the template unchanged: the outcome keeps only the
   * failure the session stopped for.
   */
  @Test
  void sessionStopThroughPackSourceConsumptionReachesTheTemplate(@TempDir Path directory)
      throws Exception {
    Path loose = directory.resolve("loose.bin");
    Files.write(loose, new byte[] {1, 2, 3});
    for (int selected = 0; selected < 2; selected++) {
      int index = selected;
      assertStopReachesTemplate(
          directory,
          (session, entries) ->
              PackSources.consume(
                  entries.get(index),
                  channel -> session.checkpoint(OperationPhase.PROCESSING, OptionalLong.of(index)),
                  entries.get(index).processing(index)),
          List.of(
              new PackSource.GeneratedEntry(
                  "Data/generated.bin",
                  3,
                  () -> Channels.newChannel(new ByteArrayInputStream(new byte[] {1, 2, 3}))),
              new PackSource.NamedFile("Data/loose.bin", loose)));
    }
  }

  /** The same stop raised while {@link SourceFile#consume} borrows its input passes unchanged. */
  @Test
  void sessionStopThroughSourceFileConsumptionReachesTheTemplate(@TempDir Path directory)
      throws Exception {
    Path loose = directory.resolve("loose.bin");
    Files.write(loose, new byte[] {1, 2, 3});
    SourceFile source = SourceFile.plan(loose);
    IoContext processing =
        IoContext.source(loose.toAbsolutePath().normalize(), Operation.PACK)
            .at(OperationPhase.PROCESSING, OptionalLong.of(0));
    assertStopReachesTemplate(
        directory,
        (session, entries) ->
            source.consume(
                input -> {
                  session.checkpoint(OperationPhase.PROCESSING, OptionalLong.of(0));
                  return null;
                },
                processing),
        List.of(new PackSource.NamedFile("Data/loose.bin", loose)));
  }

  /**
   * A parallel pack worker stopped by {@code OrderedWorkerRunner} while consuming either a
   * generated source or a loose {@link SourceFile} hands its stop back to the runner unchanged: it
   * is never structured into a {@link FailureKind#SOURCE} failure on the stopped entry's ordinal.
   */
  @Test
  void workerStopDuringParallelPackSourceConsumptionIsNotASourceFailure(@TempDir Path directory)
      throws Exception {
    Path loose = directory.resolve("loose.bin");
    Files.write(loose, new byte[] {1, 2, 3});
    List<PackSource> candidates =
        List.of(
            new PackSource.GeneratedEntry(
                "Data/stopped-generated.bin",
                3,
                () -> Channels.newChannel(new ByteArrayInputStream(new byte[] {1, 2, 3}))),
            new PackSource.NamedFile("Data/stopped-loose.bin", loose));
    for (PackSource stoppedSource : candidates) {
      var consuming = new CountDownLatch(1);
      var limits = ResourceLimits.standard();
      var session = new OperationSession(Operation.PACK, limits, OperationControl.standard());
      Path destination = directory.resolve("out.ba2");
      IoContext context = IoContext.destination(destination, Operation.PACK);
      var failingSource =
          new PackSource.GeneratedEntry(
              "Data/first.bin",
              3,
              () -> Channels.newChannel(new ByteArrayInputStream(new byte[] {4, 5, 6})));

      var outcome =
          assertThrows(
              ArchiveException.class,
              () ->
                  session.run(
                      context,
                      resources -> {
                        session.begin();
                        ResourceBudget budget = ResourceBudget.forMutation(limits, context);
                        resources.register(budget::close, context);
                        List<PackSources.Entry> entries =
                            PackSources.plan(
                                PackRequest.standard(
                                    destination,
                                    ArchiveFamily.FO4_GENERAL_BA2,
                                    GENERAL,
                                    List.of(failingSource, stoppedSource),
                                    Optional.empty()),
                                session,
                                budget,
                                StandardCharsets.US_ASCII);
                        var stage =
                            new TransformStage(
                                session,
                                entries,
                                new WorkerSelection.UpTo(2),
                                budget,
                                context,
                                0,
                                ordinal ->
                                    ordinal == 0
                                        ? new TransformStage.Encoding(
                                            16,
                                            0,
                                            0,
                                            false,
                                            (raw, size, encoded, checkpoint, lease, processing) -> {
                                              try {
                                                assertTrue(consuming.await(30, TimeUnit.SECONDS));
                                              } catch (InterruptedException interrupted) {
                                                throw new AssertionError(interrupted);
                                              }
                                              throw processing.failure(
                                                  FailureKind.FORMAT,
                                                  "fixture.first-entry-failed",
                                                  null);
                                            })
                                        : new TransformStage.Encoding(
                                            16,
                                            0,
                                            0,
                                            false,
                                            (raw, size, encoded, checkpoint, lease, processing) -> {
                                              consuming.countDown();
                                              long deadline =
                                                  System.nanoTime() + TimeUnit.SECONDS.toNanos(30);
                                              while (System.nanoTime() < deadline) {
                                                checkpoint.check();
                                                Thread.onSpinWait();
                                              }
                                              throw new AssertionError(
                                                  "The worker was never stopped");
                                            }));
                        assertTrue(stage.parallel());
                        Throwable pending = null;
                        try {
                          stage.next();
                          throw new AssertionError("First entry should have failed");
                        } catch (Throwable failure) {
                          pending = failure;
                        } finally {
                          stage.finish(pending);
                        }
                        throw new AssertionError("Unreachable");
                      }));

      assertEquals(FailureKind.FORMAT, outcome.kind());
      assertEquals(
          Optional.of("fixture.first-entry-failed"),
          outcome.primaryFailure().diagnosticIdentifier());
      assertEquals(OptionalLong.of(0), outcome.primaryFailure().ordinal());
      assertTrue(
          outcome.secondaryFailures().isEmpty(), () -> outcome.secondaryFailures().toString());
    }
  }

  /** One way of consuming a planned pack source inside a running pack body. */
  @FunctionalInterface
  private interface Consumption {
    /** Consumes a source whose reader observes the session's checkpoint. */
    void consume(OperationSession session, List<PackSources.Entry> entries) throws IOException;
  }

  /**
   * Plans the sources in a pack body, makes the session fail, then lets the consumption's stop
   * propagate to the template, and checks the outcome holds only that failure.
   */
  private static void assertStopReachesTemplate(
      Path directory, Consumption consumption, List<PackSource> sources) throws Exception {
    var limits = ResourceLimits.standard();
    var session = new OperationSession(Operation.PACK, limits, OperationControl.standard());
    IoContext context = IoContext.destination(directory.resolve("out.ba2"), Operation.PACK);
    ArchiveException reason = context.failure(FailureKind.POLICY, "fixture.stopped-for", null);
    var outcome =
        assertThrows(
            ArchiveException.class,
            () ->
                session.run(
                    context,
                    resources -> {
                      session.begin();
                      ResourceBudget budget = ResourceBudget.forMutation(limits, context);
                      resources.register(budget::close, context);
                      List<PackSources.Entry> entries =
                          PackSources.plan(
                              PackRequest.standard(
                                  directory.resolve("out.ba2"),
                                  ArchiveFamily.FO4_GENERAL_BA2,
                                  GENERAL,
                                  sources,
                                  Optional.empty()),
                              session,
                              budget,
                              StandardCharsets.US_ASCII);
                      session.accept(reason);
                      consumption.consume(session, entries);
                      throw new AssertionError("The consumption did not stop");
                    }));
    assertEquals(reason.primaryFailure(), outcome.primaryFailure());
    assertEquals(List.of(), outcome.secondaryFailures());
  }
}

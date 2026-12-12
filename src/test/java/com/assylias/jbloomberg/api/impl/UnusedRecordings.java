package com.assylias.jbloomberg.api.impl;

import org.junit.platform.launcher.TestExecutionListener;
import org.junit.platform.launcher.TestPlan;

import java.io.IOException;
import java.io.UncheckedIOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.stream.Stream;

/**
 * Writes, at the end of a run, the committed recordings no test looked up, one path per line relative to
 * {@link Recordings#RECORDED_SOURCE}, into {@value #REPORT}. A recording nothing looks up is one a re-recording left
 * behind or one no test needs any more; the build fails on a run of the whole suite that leaves one.
 * <p>
 * Registered with the JUnit platform as a service, so it sees every run in a checkout; outside a checkout there are
 * no committed recordings and it writes nothing.
 */
public final class UnusedRecordings implements TestExecutionListener {

    static final String REPORT = "build/recordings-unused.txt";

    @Override
    public void testPlanExecutionFinished(TestPlan testPlan) {
        Path root = Recordings.RECORDED_SOURCE;
        if (!Files.isDirectory(root)) return;
        List<String> unused;
        try (Stream<Path> files = Files.walk(root)) {
            unused = files.filter(Files::isRegularFile)
                    .filter(file -> !Recordings.FOUND.contains(file.toUri()))
                    .map(file -> String.join("/", root.relativize(file).toString().split("[/\\\\]")))
                    .sorted()
                    .toList();
            Path report = Path.of(REPORT);
            Files.createDirectories(report.toAbsolutePath().getParent());
            Files.write(report, unused, StandardCharsets.UTF_8);
        } catch (IOException e) {
            throw new UncheckedIOException("Cannot list the committed recordings no test looked up", e);
        }
    }
}

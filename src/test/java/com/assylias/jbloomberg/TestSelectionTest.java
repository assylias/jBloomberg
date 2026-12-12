package com.assylias.jbloomberg;

import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.Set;
import java.util.TreeSet;
import java.util.stream.Stream;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * Which tests the build selects. The build script of this project is run on a project of its own that holds one test
 * per tag, each leaving a file behind when it runs, so that what is asserted is what ran and not what the script
 * says.
 */
public class TestSelectionTest {

    private static final String PLAIN = "plain";
    private static final String TERMINAL = "requires-bloomberg";
    private static final String MANUAL = "manual";

    @TempDir
    Path project;

    @TempDir
    Path marks;

    @BeforeEach
    void setUp() throws IOException {
        Path root = Path.of("").toAbsolutePath();
        Files.copy(root.resolve("build.gradle.kts"), project.resolve("build.gradle.kts"));
        Files.copy(root.resolve("gradle.properties"), project.resolve("gradle.properties"));
        Files.createDirectories(project.resolve("gradle"));
        Files.copy(root.resolve("gradle/publishing.gradle.kts"), project.resolve("gradle/publishing.gradle.kts"));
        copyTree(root.resolve("lib/m2"), project.resolve("lib/m2"));
        Files.writeString(project.resolve("settings.gradle.kts"), """
                rootProject.name = "selection"
                buildCache {
                    local { directory = file("%s") }
                }
                """.formatted(project.resolve("cache").toString().replace(java.io.File.separatorChar, '/')));
        Path sources = Files.createDirectories(project.resolve("src/test/java/selection"));
        String folder = marks.toString().replace(java.io.File.separatorChar, '/');
        for (String[] kind : new String[][]{{"Plain", null}, {"Terminal", TERMINAL}, {"Manual", MANUAL}}) {
            String tag = kind[1] == null ? PLAIN : kind[1];
            String annotation = kind[1] == null ? "" : "@org.junit.jupiter.api.Tag(\"" + tag + "\")";
            Files.writeString(sources.resolve(kind[0] + "Test.java"), """
                    package selection;
                    public class %sTest {
                        %s
                        @org.junit.jupiter.api.Test
                        public void runs() throws Exception {
                            java.nio.file.Files.writeString(java.nio.file.Path.of("%s/%s"), "x");
                        }
                    }
                    """.formatted(kind[0], annotation, folder, tag));
        }
    }

    @Test
    public void aRunThatNamesNoGroupsRunsNeitherTheTerminalTestsNorTheManualOnes() throws IOException {
        run("test");
        assertEquals(Set.of(PLAIN), ran());
    }

    @Test
    public void excludingAnotherGroupKeepsTheTerminalTestsAndTheManualOnesOut() throws IOException {
        run("test", "-PexcludedGroups=windows");
        assertEquals(Set.of(PLAIN), ran());
    }

    @Test
    public void aRepeatedRunOfAGroupRunsAgainInsteadOfBeingUpToDate() throws IOException {
        run("test", "-Pgroups=" + MANUAL);
        assertEquals(Set.of(MANUAL), ran());
        clearMarks();

        String second = run("test", "-Pgroups=" + MANUAL);

        assertEquals("> Task :test", outcomeOfTest(second));
        assertEquals(Set.of(MANUAL), ran());
    }

    @Test
    public void aRepeatedRecordingRunRunsAgainInsteadOfBeingUpToDate() throws IOException {
        run("test", "-Pgroups=" + TERMINAL, "-Precord=all");
        assertEquals(Set.of(TERMINAL), ran());
        clearMarks();

        String second = run("test", "-Pgroups=" + TERMINAL, "-Precord=all");

        assertEquals("> Task :test", outcomeOfTest(second));
        assertEquals(Set.of(TERMINAL), ran());
    }

    @Test
    public void aRepeatedRunOfTheDefaultSuiteIsStillServedFromWhatIsAlreadyKnown() throws IOException {
        run("test");
        assertEquals(Set.of(PLAIN), ran());
        clearMarks();

        String second = run("test");

        assertTrue(outcomeOfTest(second).endsWith("UP-TO-DATE") || outcomeOfTest(second).endsWith("FROM-CACHE"), second);
        assertEquals(Set.of(), ran());
    }

    private String run(String... arguments) throws IOException {
        boolean windows = System.getProperty("os.name").startsWith("Windows");
        List<String> command = new ArrayList<>();
        command.add(Path.of("").toAbsolutePath().resolve(windows ? "gradlew.bat" : "gradlew").toString());
        command.addAll(List.of("-Dorg.gradle.daemon.idletimeout=20000", "--console=plain", "-p", project.toString(), "-x", "jacocoTestReport"));
        command.addAll(List.of(arguments));
        ProcessBuilder builder = new ProcessBuilder(command).redirectErrorStream(true);
        builder.environment().put("JAVA_HOME", System.getProperty("java.home"));
        Process process = builder.start();
        String output = new String(process.getInputStream().readAllBytes(), StandardCharsets.UTF_8);
        try {
            assertEquals(0, process.waitFor(), output);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            throw new IOException(e);
        }
        return output;
    }

    private static String outcomeOfTest(String output) {
        return output.lines().filter(line -> line.equals("> Task :test") || line.startsWith("> Task :test "))
                .findFirst().orElseThrow().trim();
    }

    private Set<String> ran() throws IOException {
        try (Stream<Path> files = Files.list(marks)) {
            return new TreeSet<>(files.map(file -> file.getFileName().toString()).toList());
        }
    }

    private void clearMarks() throws IOException {
        try (Stream<Path> files = Files.list(marks)) {
            for (Path file : files.toList()) Files.delete(file);
        }
    }

    private static void copyTree(Path from, Path to) throws IOException {
        try (Stream<Path> files = Files.walk(from)) {
            for (Path file : files.toList()) {
                Path target = to.resolve(from.relativize(file).toString());
                if (Files.isDirectory(file)) Files.createDirectories(target);
                else Files.copy(file, target);
            }
        }
    }
}

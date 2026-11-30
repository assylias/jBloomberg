package com.assylias.jbloomberg.api.impl;

import com.assylias.jbloomberg.api.Connection;
import com.assylias.jbloomberg.api.ConnectionException;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;

import java.io.ByteArrayInputStream;
import java.io.File;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.nio.file.Path;
import java.time.Duration;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;
import java.util.function.Function;
import java.util.function.Predicate;

import static java.nio.charset.StandardCharsets.UTF_8;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertInstanceOf;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * Starting bbcomm, with every dependency on the machine faked: the environment, the file system, the list of running
 * processes, the process started and whether anything accepts connections on the terminal's port. bbcomm is ready
 * when it accepts connections there, whatever it prints and whoever started it.
 */
@Tag("unit")
@Timeout(value = 30, unit = TimeUnit.SECONDS)
public class BbcommTest {

    private static final Connection.Host TERMINAL = new Connection.Host("localhost", 8194);
    private static String noEnv(String unusedName) {
        return null;
    }

    private static boolean nothingExists(Path unusedPath) {
        return false;
    }

    private static boolean everythingExists(Path unusedPath) {
        return true;
    }

    private static boolean notRunning(String unusedProcess) {
        return false;
    }

    private static boolean running(String unusedProcess) {
        return true;
    }

    private static final Bbcomm.Probe NEVER_LISTENING = host -> false;
    private static final Bbcomm.Starter NEVER_STARTED = (folder, executable) -> {
        throw new AssertionError("bbcomm should not have been started");
    };

    private static long in(Duration duration) {
        return System.nanoTime() + duration.toNanos();
    }

    /**
     * A process that has printed its output and keeps running, or has exited with a code.
     */
    private static final class FakeProcess extends Process {
        private final InputStream output;
        private final AtomicReference<Integer> exitCode = new AtomicReference<>();

        FakeProcess(String output) {
            this.output = new ByteArrayInputStream(output.getBytes(UTF_8));
        }

        FakeProcess exited(int code) {
            exitCode.set(code);
            return this;
        }

        @Override public InputStream getInputStream() {
            return output;
        }

        @Override public OutputStream getOutputStream() {
            return OutputStream.nullOutputStream();
        }

        @Override public InputStream getErrorStream() {
            return InputStream.nullInputStream();
        }

        @Override public int waitFor() {
            throw new UnsupportedOperationException();
        }

        @Override public int exitValue() {
            Integer code = exitCode.get();
            if (code == null) throw new IllegalThreadStateException("running");
            return code;
        }

        @Override public void destroy() {
            throw new AssertionError("bbcomm must outlive whatever started it");
        }
    }

    /**
     * Starts a process that prints a line and keeps running, and counts the starts.
     */
    private static final class Launches implements Bbcomm.Starter {
        final AtomicInteger count = new AtomicInteger();
        final AtomicReference<File> folder = new AtomicReference<>();
        final AtomicBoolean launched = new AtomicBoolean();

        @Override public Process start(File folder, File executable) {
            count.incrementAndGet();
            this.folder.set(folder);
            launched.set(true);
            return new FakeProcess("bbcomm started\n");
        }
    }

    // ---- already there ----------------------------------------------------------------------------------------------

    @Test
    public void aBbcommThatAcceptsConnectionsIsLeftAlone() {
        Bbcomm bbcomm = new Bbcomm(BbcommTest::noEnv, BbcommTest::nothingExists, BbcommTest::notRunning, NEVER_STARTED, host -> true);

        bbcomm.ensure(TERMINAL, in(Duration.ofSeconds(1)));
    }

    /**
     * A bbcomm that exists is not yet one that accepts connections: one another JVM has just launched, or one this JVM
     * launched a moment ago, is waited for.
     */
    @Test
    public void aRunningBbcommIsWaitedForUntilItAcceptsConnections() {
        long acceptsFrom = System.nanoTime() + TimeUnit.MILLISECONDS.toNanos(500);
        AtomicBoolean accepted = new AtomicBoolean();
        Bbcomm bbcomm = new Bbcomm(BbcommTest::noEnv, BbcommTest::nothingExists, BbcommTest::running, NEVER_STARTED, host -> {
            accepted.set(System.nanoTime() >= acceptsFrom);
            return accepted.get();
        });

        bbcomm.ensure(TERMINAL, in(Duration.ofSeconds(10)));
        assertTrue(accepted.get(), "returned before bbcomm accepted connections");
    }

    @Test
    public void aRunningBbcommThatNeverAcceptsConnectionsFailsAtTheDeadline() {
        Bbcomm bbcomm = new Bbcomm(BbcommTest::noEnv, BbcommTest::nothingExists, BbcommTest::running, NEVER_STARTED, NEVER_LISTENING);

        long start = System.nanoTime();
        ConnectionException e = assertThrows(ConnectionException.class,
                () -> bbcomm.ensure(TERMINAL, in(Duration.ofMillis(800))));
        long millis = TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - start);
        assertTrue(millis >= 700 && millis < 3000, "failed after " + millis + " ms");
        assertTrue(e.getMessage().contains("localhost:8194"), e.getMessage());
    }

    // ---- starting it ------------------------------------------------------------------------------------------------

    @Test
    public void aBbcommStartedHereIsReadyOnceItAcceptsConnections() {
        Launches launches = new Launches();
        Bbcomm bbcomm = new Bbcomm(BbcommTest::noEnv, BbcommTest::everythingExists, BbcommTest::notRunning, launches, host -> launches.launched.get());

        bbcomm.ensure(TERMINAL, in(Duration.ofSeconds(5)));
        assertEquals(1, launches.count.get());
    }

    /**
     * A bbcomm that takes longer than a second to accept connections is still waited for within the deadline.
     */
    @Test
    public void aSlowStartIsWaitedForWithinTheDeadline() {
        AtomicReference<Long> launchedAt = new AtomicReference<>();
        Bbcomm.Starter slow = (folder, executable) -> {
            launchedAt.set(System.nanoTime());
            return new FakeProcess("");
        };
        Bbcomm bbcomm = new Bbcomm(BbcommTest::noEnv, BbcommTest::everythingExists, BbcommTest::notRunning, slow, host -> launchedAt.get() != null
                && System.nanoTime() - launchedAt.get() > TimeUnit.MILLISECONDS.toNanos(1500));

        bbcomm.ensure(TERMINAL, in(Duration.ofSeconds(10)));
    }

    /**
     * What bbcomm prints decides nothing: an error line that contains "started" is not a start.
     */
    @Test
    public void whatBbcommPrintsIsNotTakenForAStart() {
        Bbcomm bbcomm = new Bbcomm(BbcommTest::noEnv, BbcommTest::everythingExists, BbcommTest::notRunning,
                (folder, executable) -> new FakeProcess("bbcomm is not started\n").exited(1), NEVER_LISTENING);

        ConnectionException e = assertThrows(ConnectionException.class,
                () -> bbcomm.ensure(TERMINAL, in(Duration.ofSeconds(5))));
        assertTrue(e.getMessage().contains("exited with code 1"), e.getMessage());
    }

    /**
     * A start is checked again at each call: a bbcomm that has stopped since is started again.
     */
    @Test
    public void aBbcommThatStoppedIsStartedAgain() {
        Launches launches = new Launches();
        Bbcomm bbcomm = new Bbcomm(BbcommTest::noEnv, BbcommTest::everythingExists, BbcommTest::notRunning, launches, host -> launches.launched.get());

        bbcomm.ensure(TERMINAL, in(Duration.ofSeconds(5)));
        launches.launched.set(false);
        bbcomm.ensure(TERMINAL, in(Duration.ofSeconds(5)));
        assertEquals(2, launches.count.get());
    }

    /**
     * Two connections made at once start one bbcomm.
     */
    @Test
    public void twoThreadsStartOneBbcomm() throws Exception {
        AtomicInteger launches = new AtomicInteger();
        AtomicBoolean listening = new AtomicBoolean();
        Bbcomm.Starter slowToListen = (folder, executable) -> {
            launches.incrementAndGet();
            Thread.ofPlatform().daemon().start(() -> {
                sleep(200);
                listening.set(true);
            });
            return new FakeProcess("bbcomm started\n");
        };
        Bbcomm bbcomm = new Bbcomm(BbcommTest::noEnv, BbcommTest::everythingExists, process -> launches.get() > 0 && listening.get(),
                slowToListen, host -> listening.get());
        CountDownLatch go = new CountDownLatch(1);
        List<Throwable> failures = new CopyOnWriteArrayList<>();
        List<Thread> threads = List.of(1, 2).stream().map(i -> Thread.ofPlatform().start(() -> {
            try {
                go.await();
                bbcomm.ensure(TERMINAL, in(Duration.ofSeconds(5)));
            } catch (Throwable t) {
                failures.add(t);
            }
        })).toList();
        go.countDown();
        for (Thread t : threads) t.join();

        assertEquals(List.of(), failures);
        assertEquals(1, launches.get(), "bbcomm was started more than once");
    }

    @Test
    public void anInterruptWhileWaitingIsTheCause() {
        Bbcomm bbcomm = new Bbcomm(BbcommTest::noEnv, BbcommTest::nothingExists, BbcommTest::running, NEVER_STARTED, NEVER_LISTENING);

        Thread.currentThread().interrupt();
        try {
            ConnectionException e = assertThrows(ConnectionException.class,
                    () -> bbcomm.ensure(TERMINAL, in(Duration.ofSeconds(5))));
            assertInstanceOf(InterruptedException.class, e.getCause());
            assertTrue(Thread.currentThread().isInterrupted(), "the interrupt was lost");
        } finally {
            Thread.interrupted();
        }
    }

    @Test
    public void aStartThatThrowsSaysWhy() {
        Bbcomm bbcomm = new Bbcomm(BbcommTest::noEnv, BbcommTest::everythingExists, BbcommTest::notRunning, (folder, executable) -> {
            throw new IOException("access denied");
        }, NEVER_LISTENING);

        ConnectionException e = assertThrows(ConnectionException.class,
                () -> bbcomm.ensure(TERMINAL, in(Duration.ofSeconds(5))));
        assertInstanceOf(IOException.class, e.getCause());
        assertTrue(e.getMessage().contains("access denied"), e.getMessage());
    }

    @Test
    public void noBbcommToStartNamesWhereItWasLookedFor() {
        Bbcomm bbcomm = new Bbcomm(BbcommTest::noEnv, BbcommTest::nothingExists, BbcommTest::notRunning, NEVER_STARTED, NEVER_LISTENING);

        ConnectionException e = assertThrows(ConnectionException.class,
                () -> bbcomm.ensure(TERMINAL, in(Duration.ofSeconds(5))));
        assertTrue(e.getMessage().contains("C:/blp/API") && e.getMessage().contains("C:/blp/DAPI"), e.getMessage());
    }

    /**
     * Nothing reads bbcomm's output once it has started, so it does not write to a pipe that closes when the reader
     * stops or the JVM exits.
     */
    @Test
    public void bbcommsOutputGoesNowhere() {
        ProcessBuilder builder = Bbcomm.builder(new File("C:/blp/DAPI"), new File("C:/blp/DAPI/bbcomm.exe"));

        assertEquals(ProcessBuilder.Redirect.DISCARD, builder.redirectOutput());
        assertEquals(ProcessBuilder.Redirect.DISCARD, builder.redirectError());
        assertEquals(new File("C:/blp/DAPI"), builder.directory());
    }

    // ---- which process is bbcomm ------------------------------------------------------------------------------------

    @Test
    public void bbcommIsFoundByItsFileNameWhateverItsCase() {
        assertTrue(Bbcomm.isBbcomm("C:\\blp\\DAPI\\bbcomm.exe"));
        assertTrue(Bbcomm.isBbcomm("C:\\BLP\\DAPI\\BBCOMM.EXE"));
        assertFalse(Bbcomm.isBbcomm("C:\\tools\\notbbcomm.exe"));
        assertFalse(Bbcomm.isBbcomm("C:\\blp\\bbcomm.exe.bak"));
    }

    // ---- where it is ------------------------------------------------------------------------------------------------

    @Test
    public void location_API() {
        assertEquals(new File("C:/blp/API"), folderUsedWhen(BbcommTest::noEnv, Path.of("C:/blp/API/bbcomm.exe")::equals));
    }

    @Test
    public void location_DAPI() {
        assertEquals(new File("C:/blp/DAPI"), folderUsedWhen(BbcommTest::noEnv, Path.of("C:/blp/DAPI/bbcomm.exe")::equals));
    }

    @Test
    public void location_environmentVariable() {
        Function<String, String> env = Map.of("jbloomberg.bbcomm", "C:/custom")::get;
        assertEquals(new File("C:/custom"), folderUsedWhen(env, Path.of("C:/custom/bbcomm.exe")::equals));
    }

    private static File folderUsedWhen(Function<String, String> env, Predicate<Path> exists) {
        Launches launches = new Launches();
        new Bbcomm(env, exists, BbcommTest::notRunning, launches, host -> launches.launched.get())
                .ensure(TERMINAL, in(Duration.ofSeconds(5)));
        return launches.folder.get();
    }

    private static void sleep(long millis) {
        try {
            Thread.sleep(millis);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
        }
    }
}

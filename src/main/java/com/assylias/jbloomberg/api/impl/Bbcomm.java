package com.assylias.jbloomberg.api.impl;

import com.assylias.jbloomberg.api.Connection;
import com.assylias.jbloomberg.api.ConnectionException;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.io.File;
import java.io.IOException;
import java.net.InetSocketAddress;
import java.net.Socket;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.Locale;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.locks.ReentrantLock;
import java.util.function.Function;
import java.util.function.Predicate;

/**
 * Starts bbcomm, the process a Desktop API session connects through, and waits until it accepts connections.
 * <p>
 * bbcomm is ready when something accepts connections at the terminal's host and port; what it prints and whether its
 * process can be seen decide nothing. When nothing accepts connections and no bbcomm.exe runs, bbcomm.exe is started
 * from the folder named by the {@value #FOLDER_VARIABLE} environment variable if it is set, otherwise from C:/blp/API
 * or C:/blp/DAPI, with its output discarded; it is never stopped, so it outlives the session and the JVM. One start at
 * a time in a JVM. Every dependency on the machine (the environment, the file system, the list of running processes,
 * starting a process, connecting to the port) is injected, so all of this is testable without a terminal.
 */
final class Bbcomm {

    /**
     * Starts a process and returns it; the folder is its working directory.
     */
    public interface Starter {
        Process start(File folder, File executable) throws IOException;
    }

    /**
     * Whether something accepts connections at a host and port.
     */
    public interface Probe {
        boolean accepts(Connection.Host host);
    }

    /**
     * Makes sure bbcomm accepts connections at a host before a deadline, or says why not.
     */
    @FunctionalInterface
    public interface Start {
        /**
         * Waits until bbcomm accepts connections at the host.
         *
         * @param deadline a {@link System#nanoTime()} value
         * @throws ConnectionException if bbcomm does not accept connections at the host by the deadline
         */
        void ensure(Connection.Host host, long deadline);
    }

    private static final Logger logger = LoggerFactory.getLogger(Bbcomm.class);
    private static final String PROCESS = "bbcomm.exe";
    private static final String FOLDER_VARIABLE = "jbloomberg.bbcomm";
    private static final List<String> DEFAULT_FOLDERS = List.of("C:/blp/API", "C:/blp/DAPI");
    private static final long POLL_NANOS = TimeUnit.MILLISECONDS.toNanos(50);
    private static final int PROBE_TIMEOUT_MILLIS = 250;

    /**
     * The instance a real session uses.
     */
    public static final Bbcomm DEFAULT = new Bbcomm(System::getenv, Files::exists, Bbcomm::isProcessRunning,
            Bbcomm::startProcess, Bbcomm::accepts);

    private final Function<String, String> env;
    private final Predicate<Path> exists;
    private final Predicate<String> isRunning;
    private final Starter starter;
    private final Probe probe;
    private final ReentrantLock starting = new ReentrantLock();

    public Bbcomm(Function<String, String> env, Predicate<Path> exists, Predicate<String> isRunning, Starter starter,
                  Probe probe) {
        this.env = env;
        this.exists = exists;
        this.isRunning = isRunning;
        this.starter = starter;
        this.probe = probe;
    }

    /**
     * Returns once bbcomm accepts connections at the host, starting it if no bbcomm.exe runs.
     *
     * @param deadline a {@link System#nanoTime()} value
     * @throws ConnectionException if bbcomm cannot be started, exits, or does not accept connections by the deadline;
     *                             an interrupt is the cause, with the interrupt flag set again
     */
    public void ensure(Connection.Host host, long deadline) {
        try {
            if (!starting.tryLock(remaining(deadline), TimeUnit.NANOSECONDS)) throw notReady(host);
            try {
                awaitReady(host, deadline);
            } finally {
                starting.unlock();
            }
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            throw new ConnectionException("Interrupted while waiting for " + PROCESS + " to accept connections on "
                    + where(host), e);
        }
    }

    private void awaitReady(Connection.Host host, long deadline) throws InterruptedException {
        if (probe.accepts(host)) return;
        Process launched = isRunning.test(PROCESS) ? null : launch();
        while (!probe.accepts(host)) {
            if (launched != null && !launched.isAlive()) {
                throw new ConnectionException(PROCESS + " exited with code " + launched.exitValue()
                        + " before accepting connections on " + where(host), null);
            }
            long left = remaining(deadline);
            if (left == 0) throw notReady(host);
            TimeUnit.NANOSECONDS.sleep(Math.min(POLL_NANOS, left));
        }
        logger.info("{} accepts connections on {}", PROCESS, where(host));
    }

    private Process launch() {
        File folder = folder();
        File executable = new File(folder, PROCESS);
        logger.info("Starting {}", executable.getAbsolutePath());
        try {
            return starter.start(folder, executable);
        } catch (IOException e) {
            throw new ConnectionException("Could not start " + executable.getAbsolutePath() + ": " + e.getMessage(), e);
        }
    }

    private static ConnectionException notReady(Connection.Host host) {
        return new ConnectionException(PROCESS + " did not accept connections on " + where(host)
                + " within the connect timeout", null);
    }

    private static String where(Connection.Host host) {
        return host.host() + ":" + host.port();
    }

    private static long remaining(long deadline) {
        return Math.max(0, deadline - System.nanoTime());
    }

    private File folder() {
        List<String> candidates = candidateFolders();
        for (String candidate : candidates) {
            Path folder = Path.of(candidate);
            if (exists.test(folder.resolve(PROCESS))) return folder.toFile();
        }
        throw new ConnectionException("Could not find " + PROCESS + " to start it in any of " + candidates
                + " (the " + FOLDER_VARIABLE + " environment variable names another folder)", null);
    }

    private List<String> candidateFolders() {
        String configured = env.apply(FOLDER_VARIABLE);
        if (configured != null) {
            logger.info("User specified location of {}: {}", PROCESS, configured);
            return List.of(configured);
        }
        return DEFAULT_FOLDERS;
    }

    private static boolean isProcessRunning(String executable) {
        return ProcessHandle.allProcesses()
                .anyMatch(p -> p.info().command().map(Bbcomm::isBbcomm).orElse(false));
    }

    static boolean isBbcomm(String command) {
        int separator = Math.max(command.lastIndexOf('\\'), command.lastIndexOf('/'));
        return command.substring(separator + 1).toLowerCase(Locale.ROOT).equals(PROCESS);
    }

    private static boolean accepts(Connection.Host host) {
        // A running bbcomm tolerates a connection opened and closed with nothing sent: sessions started after it
        // connect and answer (Desktop API, blpapi 3.26.10.1, November 2026; requires-bloomberg test BbcommProbeTest).
        try (Socket socket = new Socket()) {
            socket.connect(new InetSocketAddress(host.host(), host.port()), PROBE_TIMEOUT_MILLIS);
            return true;
        } catch (IOException e) {
            return false;
        }
    }

    private static Process startProcess(File folder, File executable) throws IOException {
        return builder(folder, executable).start();
    }

    static ProcessBuilder builder(File folder, File executable) {
        ProcessBuilder builder = new ProcessBuilder(executable.getAbsolutePath());
        builder.directory(folder);
        builder.redirectOutput(ProcessBuilder.Redirect.DISCARD);
        builder.redirectError(ProcessBuilder.Redirect.DISCARD);
        return builder;
    }
}

package com.assylias.jbloomberg.api;

import org.jspecify.annotations.Nullable;

import java.nio.file.Path;
import java.time.Duration;
import java.util.EnumMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;
import java.util.OptionalDouble;
import java.util.OptionalInt;
import java.util.function.Consumer;

/**
 * The settings of a Bloomberg session: where to connect, how long to wait, and how to behave when the connection
 * drops. Pass it to {@link Bloomberg#connect(Connection)}.
 * <p>
 * Start from one of three factories:
 * <ul>
 *   <li>{@link #desktop()} for the Bloomberg terminal on this machine (the Desktop API);</li>
 *   <li>{@link #server(String, int)} for a Server API or B-PIPE host. Server API is Bloomberg's API for applications
 *       running on a server; B-PIPE is Bloomberg's market data feed for enterprises;</li>
 *   <li>{@link #zfp(Zfp, Tls)} for a B-PIPE Zero-Footprint connection, which needs no
 *       Bloomberg hardware on site.</li>
 * </ul>
 * A connection is immutable: every method returns a new instance. A method that refuses a value throws when it is
 * called, before any session is started.
 * <p>
 * Bloomberg chooses between the Desktop API and the Server API by what answers at the host, unless {@link #api(Api)}
 * says which. {@code desktop()} and {@code server(..)} only name the host.
 * <p>
 * The terminal on this machine is a connection whose every host is {@code localhost}, or one of this machine's
 * addresses written as such, which has no TLS, and whose {@link #api()} is not {@link Api#SERVER}. Only such a
 * connection starts bbcomm, the terminal's process that a Desktop API session connects to (see
 * {@link #autoStartBbcomm()}). When such a connection fails to start, the error says that the terminal must be running
 * and logged in.
 * <p>
 * The session options of Bloomberg's Java API (blpapi) are settings too, from {@link #keepAlive()} to {@link #api()}.
 * Each one left unset keeps blpapi's default, which its description gives as blpapi 3.26 has it.
 */
public final class Connection {

    /**
     * The {@link #requestTimeout(Duration) request timeout} that sets no limit: a blocking call waits for Bloomberg's
     * next event for as long as it takes.
     * <p>
     * It is the largest {@link Duration}. Any duration equal to it means the same, such as
     * {@code ChronoUnit.FOREVER.getDuration()}.
     */
    public static final Duration NO_TIMEOUT = Duration.ofSeconds(Long.MAX_VALUE, 999_999_999);

    private static final Duration ONE_MILLISECOND = Duration.ofMillis(1);

    /**
     * A host to connect to.
     *
     * @param host the host name or IP address
     * @param port the port, 8194 for a terminal
     */
    public record Host(String host, int port) {

        /**
         * Creates a host, refusing a name or a port no connection can use.
         *
         * @param host the host name or IP address
         * @param port the port, 8194 for a terminal
         * @throws NullPointerException     if the name is null
         * @throws IllegalArgumentException if the name is blank, or the port is outside 1 to 65535
         */
        public Host {
            Objects.requireNonNull(host, "The host name must not be null");
            if (host.isBlank()) throw new IllegalArgumentException("The host name must not be blank: '" + host + "'");
            if (port < 1 || port > 65_535) {
                throw new IllegalArgumentException("The port of " + host + " must be from 1 to 65535 but was " + port);
            }
        }
    }

    /**
     * Client-side TLS credentials, as Bloomberg provides them: a key file, its password and the trust material.
     * <p>
     * The connection keeps the password for every later connect made with it, and never prints it.
     */
    public static final class Tls {

        private final Path clientCredentials;
        private final String clientCredentialsPassword;
        private final Path trustMaterial;

        private Tls(Path clientCredentials, String clientCredentialsPassword, Path trustMaterial) {
            this.clientCredentials = Objects.requireNonNull(clientCredentials, "The client credentials must not be null");
            this.clientCredentialsPassword = Objects.requireNonNull(clientCredentialsPassword,
                    "The client credentials' password must not be null");
            this.trustMaterial = Objects.requireNonNull(trustMaterial, "The trust material must not be null");
        }

        /**
         * Creates TLS credentials from the files Bloomberg provides.
         *
         * @param clientCredentials         the client's key file, as Bloomberg provides it
         * @param clientCredentialsPassword the password of that file
         * @param trustMaterial             the trust material, as Bloomberg provides it
         * @return the credentials, which keep the password unprinted
         */
        public static Tls of(Path clientCredentials, String clientCredentialsPassword, Path trustMaterial) {
            return new Tls(clientCredentials, clientCredentialsPassword, trustMaterial);
        }

        /**
         * Returns the client's key file.
         *
         * @return the path of the key file
         */
        public Path clientCredentials() {
            return clientCredentials;
        }

        /**
         * Returns the password of the client's key file.
         *
         * @return the password, kept as given
         */
        public String clientCredentialsPassword() {
            return clientCredentialsPassword;
        }

        /**
         * Returns the trust material: the certificates that the client uses to trust Bloomberg's host.
         *
         * @return the path of the trust material
         */
        public Path trustMaterial() {
            return trustMaterial;
        }

        @Override
        public boolean equals(@Nullable Object o) {
            return o instanceof Tls other && clientCredentials.equals(other.clientCredentials)
                    && clientCredentialsPassword.equals(other.clientCredentialsPassword)
                    && trustMaterial.equals(other.trustMaterial);
        }

        @Override
        public int hashCode() {
            return Objects.hash(clientCredentials, clientCredentialsPassword, trustMaterial);
        }

        /**
         * Returns the files, with the password masked.
         *
         * @return the description of the credentials
         */
        @Override
        public String toString() {
            return "Tls[clientCredentials=" + clientCredentials + ", password=***, trustMaterial=" + trustMaterial + "]";
        }
    }

    /**
     * The remote ports on which Bloomberg serves Zero-Footprint connections over leased lines (see
     * {@link #zfp(Zfp, Tls)}).
     */
    public enum Zfp {
        /**
         * Remote port 8194: blpapi's {@code ZfpUtil.Remote.REMOTE_8194}.
         */
        PORT_8194,
        /**
         * Remote port 8196: blpapi's {@code ZfpUtil.Remote.REMOTE_8196}.
         */
        PORT_8196
    }

    /**
     * Which of Bloomberg's APIs a session accepts at the host (see {@link #api(Api)}).
     */
    public enum Api {
        /**
         * The Desktop API if the host serves it, the Server API otherwise.
         */
        AUTO,
        /**
         * The Desktop API only: the start fails if the host does not serve it.
         */
        DESKTOP,
        /**
         * The Server API only: the start fails if the host does not serve it.
         */
        SERVER
    }

    /**
     * blpapi's session options a connection may set, named as {@link #toString()} prints them; an unset one is absent
     * from the map.
     */
    private enum Option {
        keepAlive, keepAliveIdleTime, keepAliveResponseTimeout, maxQueuedEvents, maxPendingRequests,
        maxSendCacheSize, startAttempts, schemaCheckTimeout, schemaDownloadTimeout, slowConsumerWarningHigh,
        slowConsumerWarningLow, bandwidthSaving, sessionName, api
    }

    private record Settings(List<Host> hosts, boolean autoRestart, boolean autoStartBbcomm,
                            @Nullable Authorisation sessionIdentity, @Nullable Tls tls, @Nullable Zfp zfp,
                            Duration connectTimeout, Duration requestTimeout, Consumer<SessionChange> stateListener,
                            long backlogLimit, Map<Option, Object> options) {
        Settings {
            hosts = List.copyOf(Objects.requireNonNull(hosts, "The hosts must not be null"));
            if (hosts.isEmpty() && zfp == null) throw new IllegalArgumentException("A connection needs at least one host");
            if (zfp != null && tls == null) {
                throw new IllegalArgumentException("A Zero-Footprint connection needs TLS credentials");
            }
            connectTimeout = timeout(connectTimeout, "connect timeout", false);
            requestTimeout = timeout(requestTimeout, "request timeout", true);
            Objects.requireNonNull(stateListener, "The state listener must not be null");
            if (backlogLimit <= 0) {
                throw new IllegalArgumentException("The backlog limit must be positive but was " + backlogLimit);
            }
            options = Map.copyOf(options);
        }
    }

    private final Settings settings;

    private Connection(Settings settings) {
        this.settings = settings;
    }

    // toMillis is called for the ArithmeticException it throws on a duration too long to count in milliseconds
    @SuppressWarnings("ReturnValueIgnored")
    private static Duration timeout(Duration timeout, String name, boolean unlimited) {
        Objects.requireNonNull(timeout, "The " + name + " must not be null");
        if (unlimited && NO_TIMEOUT.equals(timeout)) return NO_TIMEOUT;
        String noLimit = unlimited ? "; Connection.NO_TIMEOUT sets no limit" : "";
        if (timeout.compareTo(ONE_MILLISECOND) < 0) {
            throw new IllegalArgumentException("The " + name + " must be at least 1 ms but was " + timeout + noLimit);
        }
        try {
            timeout.toMillis();
        } catch (ArithmeticException e) {
            throw new IllegalArgumentException("The " + name + " is too long to count in milliseconds: " + timeout
                    + noLimit, e);
        }
        return timeout;
    }

    /**
     * A duration blpapi takes as an {@code int} of milliseconds, at least {@code least} of them.
     */
    private static Duration millis(Duration d, String name, long least) {
        Objects.requireNonNull(d, "The " + name + " must not be null");
        if (d.compareTo(Duration.ofMillis(least)) < 0 || d.compareTo(Duration.ofMillis(Integer.MAX_VALUE)) > 0) {
            throw new IllegalArgumentException("The " + name + " must be between " + least + " ms and "
                    + Integer.MAX_VALUE + " ms but was " + d);
        }
        return d;
    }

    private static int positive(int count, String name) {
        if (count <= 0) throw new IllegalArgumentException("The " + name + " must be positive but was " + count);
        return count;
    }

    private Connection with(Map<Option, Object> changes) {
        Map<Option, Object> options = new EnumMap<>(Option.class);
        options.putAll(settings.options);
        options.putAll(changes);
        Settings s = settings;
        return new Connection(new Settings(s.hosts, s.autoRestart, s.autoStartBbcomm, s.sessionIdentity, s.tls, s.zfp,
                s.connectTimeout, s.requestTimeout, s.stateListener, s.backlogLimit, options));
    }

    private <T> Optional<T> option(Option option, Class<T> type) {
        return Optional.ofNullable(type.cast(settings.options.get(option)));
    }

    private OptionalInt count(Option option) {
        Integer value = (Integer) settings.options.get(option);
        return value == null ? OptionalInt.empty() : OptionalInt.of(value);
    }

    private OptionalDouble fraction(Option option) {
        Double value = (Double) settings.options.get(option);
        return value == null ? OptionalDouble.empty() : OptionalDouble.of(value);
    }

    /**
     * Returns the settings for the Bloomberg terminal on this machine, at {@code localhost:8194}.
     * <p>
     * The session reconnects on its own, must start within 30 seconds, and waits at most 5 minutes for each event of a
     * response. It does not start bbcomm, and leaves blpapi's
     * session options at their defaults.
     *
     * @return the settings
     */
    public static Connection desktop() {
        return new Connection(new Settings(List.of(new Host("localhost", 8194)), true, false, null, null, null,
                Duration.ofSeconds(30), Duration.ofMinutes(5), s -> {}, defaultBacklogLimit(), Map.of()));
    }

    /**
     * Returns the settings for a Server API or B-PIPE host, the same as {@link #desktop()} otherwise.
     *
     * @param host the host name or IP address
     * @param port the port
     * @return the settings
     * @throws NullPointerException     if the host name is null
     * @throws IllegalArgumentException if the host name is blank, or the port is outside 1 to 65535
     */
    public static Connection server(String host, int port) {
        return desktop().hosts(List.of(new Host(host, port)));
    }

    /**
     * Returns the settings for a B-PIPE Zero-Footprint connection, the same as {@link #desktop()} otherwise.
     * <p>
     * Each connect first fetches the session options from Bloomberg, which Bloomberg describes as costly. The
     * {@link #connectTimeout()} bounds it.
     *
     * @param remote the Bloomberg port to connect to
     * @param tls    the TLS credentials, which a Zero-Footprint connection requires
     * @return the settings
     */
    public static Connection zfp(Zfp remote, Tls tls) {
        Settings s = desktop().settings;
        return new Connection(new Settings(List.of(), s.autoRestart, false, s.sessionIdentity,
                Objects.requireNonNull(tls, "A Zero-Footprint connection needs TLS credentials"),
                Objects.requireNonNull(remote, "The remote port must not be null"),
                s.connectTimeout, s.requestTimeout, s.stateListener, s.backlogLimit, s.options));
    }

    /**
     * Returns the hosts to connect to. The session tries them in order, each in turn, however many there are. A
     * Zero-Footprint connection ignores them.
     * <p>
     * A start that fails names every host, and gives Bloomberg's reason for one of them only.
     *
     * @return the hosts, unmodifiable
     */
    public List<Host> hosts() {
        return settings.hosts;
    }

    /**
     * Tells whether the session reconnects by itself when the connection drops. It is on by default.
     * <p>
     * When it is off, a lost connection ends the session for good and cancels all its subscriptions. When it is on,
     * blpapi restores the connection, the open services and the subscriptions. During the outage, the session's state
     * is {@link SessionState#CONNECTION_DOWN}. Each subscribed security reports {@link Status.Disconnected} until
     * Bloomberg serves its subscription again, shortly after the connection is back.
     * <p>
     * It also applies to the start. When it is on, a host that refuses the connection is retried for several seconds
     * before the start fails: about 8 seconds with blpapi 3.26.10.1, against a port where nothing listens. When it is
     * off, the start fails at once.
     *
     * @return true if the session reconnects by itself
     */
    public boolean autoRestart() {
        return settings.autoRestart;
    }

    /**
     * Tells whether the session starts bbcomm when nothing accepts connections at the first host. bbcomm is the
     * terminal's process that a Desktop API session connects to. It is off by default.
     * <p>
     * It works on Windows only, and only for the terminal on this machine (see the class description). Any other
     * connection ignores it, with a warning in the log.
     * <p>
     * When no {@code bbcomm.exe} runs, the library starts it from the folder named by the {@code jbloomberg.bbcomm}
     * environment variable, or else from {@code C:/blp/API} or {@code C:/blp/DAPI}. The connect then waits, within the
     * {@link #connectTimeout()}, until bbcomm accepts connections. It fails if bbcomm exits, or does not accept them by
     * then. A bbcomm already running is waited for in the same way.
     * <p>
     * The library never stops the bbcomm it started: bbcomm keeps running after the session is closed and after the JVM
     * exits. Sessions of one JVM that connect at the same time start one bbcomm.
     *
     * @return true if the session starts bbcomm when needed
     */
    public boolean autoStartBbcomm() {
        return settings.autoStartBbcomm;
    }

    /**
     * Returns the identity under which the whole session runs, authorised while the session starts.
     * <p>
     * To authorise identities for some requests only, use {@link BloombergSession#authorise(Authorisation)}.
     *
     * @return the identity, or {@code null} for none, as for a Desktop API session
     */
    public @Nullable Authorisation sessionIdentity() {
        return settings.sessionIdentity;
    }

    /**
     * Returns the TLS credentials. B-PIPE hosts that require TLS, and Zero-Footprint connections, need them.
     *
     * @return the credentials, or {@code null} for none
     */
    public @Nullable Tls tls() {
        return settings.tls;
    }

    /**
     * Returns the Zero-Footprint port. When it is set, {@link #hosts()} is ignored and {@link #tls()} is required.
     *
     * @return the port, or {@code null} for a connection that is not Zero-Footprint
     */
    public @Nullable Zfp zfp() {
        return settings.zfp;
    }

    /**
     * Returns how long {@link Bloomberg#connect(Connection)} waits for the session to start before it throws a
     * {@link ConnectionException}. The wait includes authorising the {@link #sessionIdentity()}, if there is one.
     * <p>
     * It counts from the call, and also covers starting bbcomm and fetching the Zero-Footprint options. Bloomberg's
     * own attempts to reach a host run inside it, 5 seconds each by Bloomberg's default. A start that Bloomberg gives
     * up on fails before the timeout; one still trying when the timeout passes is stopped.
     *
     * @return the connect timeout
     */
    public Duration connectTimeout() {
        return settings.connectTimeout;
    }

    /**
     * Returns how long a blocking call waits for Bloomberg's next event before it cancels the request and throws a
     * {@link RequestTimeoutException}.
     * <p>
     * A request sent while the connection is down gets no answer until the connection comes back. So this timeout
     * also bounds how long callers wait during an outage. It bounds the opening of a service too, which the first
     * request to a service waits for.
     * <p>
     * It bounds silence, not a call. An answer that keeps coming, however slowly, has no limit, and the wait starts
     * afresh for each request a call sends. A call whose fields carry several sets of overrides sends one request per
     * set, one after the other (see {@link Field#override(String, String)}). It may therefore wait that many times the
     * timeout without failing.
     *
     * @return the request timeout, or {@link #NO_TIMEOUT}
     */
    public Duration requestTimeout() {
        return settings.requestTimeout;
    }

    /**
     * Returns how many bytes a response may hold unread before its request is cancelled. The reader then fails with a
     * {@link BloombergException} naming this limit.
     * <p>
     * The library takes Bloomberg's answer as it arrives, whether or not it is read, so that a slow or forgotten
     * reader never holds back the rest of the session. Meanwhile, what the reader has not reached yet is held in
     * memory. A warning is logged when it reaches 80 per cent of the limit.
     * <p>
     * The size held is an estimate. Bloomberg gives no size for what it sends before it is decoded, so the library
     * counts each part of a response from its request: the number of values the part can hold, times a size per value
     * measured on a terminal. The values are the securities and fields of a reference data request, one security's
     * dates and fields of a history, or a few thousand ticks or bars. The estimate is meant to be above what the part
     * weighs, by up to about twice. The limit applies to each response on its own: several responses read slowly at
     * once add up.
     *
     * @return the limit, in bytes. The default is the smaller of 1 GB and a quarter of the maximum heap of the JVM
     *         that creates the connection
     */
    public long backlogLimit() {
        return settings.backlogLimit;
    }

    /**
     * Returns the listener told every state change of every session opened from this connection.
     * <p>
     * Each {@link SessionChange} carries the session and the reason Bloomberg gave, if any. The listener is called on
     * a thread of the session's own, one change at a time, in the order the changes happened. It is called a moment
     * after the change, so {@code state()} may already have moved on: the {@link SessionChange} is what counts. The
     * listener may call any method of the session, {@code close()} included. {@code TERMINATED} is the last change: it
     * comes once, after the session's subscriptions have been ended.
     * <p>
     * {@link BloombergSession#close()} waits for the listener to be told {@code TERMINATED}, and so does
     * {@link Bloomberg#connect(Connection)} when the start fails, for one second at most: a listener that has not
     * returned by then is left to finish on its own, and a warning is logged.
     * <p>
     * What the listener throws is logged, and the changes after it are still told. An {@link Error} also goes to the
     * uncaught-exception handler of that thread.
     *
     * @return the listener; by default, one that does nothing
     */
    public Consumer<SessionChange> stateListener() {
        return settings.stateListener;
    }

    /**
     * Tells whether the session checks that a silent connection is still alive.
     * <p>
     * When it is on, after the {@link #keepAliveIdleTime() idle time} without traffic, the session sends the host a
     * keep-alive probe. If nothing comes back within the {@link #keepAliveResponseTimeout() response timeout}, it drops
     * the connection, which {@link #autoRestart()} then restores. Bloomberg notes that some back ends do not answer
     * such probes, and ignore this setting.
     *
     * @return whether keep-alive probes are on, or empty for blpapi's default: on
     */
    public Optional<Boolean> keepAlive() {
        return option(Option.keepAlive, Boolean.class);
    }

    /**
     * Returns how long the connection may receive nothing before the session sends a keep-alive probe. It counts in
     * whole milliseconds.
     *
     * @return the idle time, or empty for blpapi's default: 20 seconds
     */
    public Optional<Duration> keepAliveIdleTime() {
        return option(Option.keepAliveIdleTime, Duration.class);
    }

    /**
     * Returns how long the session waits for traffic of any kind after a keep-alive probe, before it drops the
     * connection as lost. It counts in whole milliseconds.
     *
     * @return the response timeout, or empty for blpapi's default: 5 seconds
     */
    public Optional<Duration> keepAliveResponseTimeout() {
        return option(Option.keepAliveResponseTimeout, Duration.class);
    }

    /**
     * Returns how many events blpapi holds for the session until the library takes them, when the session's event
     * thread falls behind.
     * <p>
     * Past this number, blpapi drops the events that arrive. Each subscription that lost data is told by a
     * {@link SubscriptionEvent.Overflow}.
     *
     * @return the number of events, or empty for blpapi's default: 10,000 events
     */
    public OptionalInt maxQueuedEvents() {
        return count(Option.maxQueuedEvents);
    }

    /**
     * Returns how many requests may wait for their final response at once.
     * <p>
     * blpapi refuses a request sent past this number, and the call that sent it fails with a
     * {@link BloombergException}.
     *
     * @return the number of requests, or empty for blpapi's default: 1,024 requests
     */
    public OptionalInt maxPendingRequests() {
        return count(Option.maxPendingRequests);
    }

    /**
     * Returns the size of blpapi's cache of data waiting to be sent to the host. blpapi documents neither its unit nor
     * what happens when it is full.
     *
     * @return the size, or empty for blpapi's default: 134,217,728 (128 MiB if it counts bytes)
     */
    public OptionalInt maxSendCacheSize() {
        return count(Option.maxSendCacheSize);
    }

    /**
     * Returns how many times blpapi tries to connect to each host while the session starts, before the start fails.
     *
     * @return the number of attempts, or empty for blpapi's default: 3
     */
    public OptionalInt startAttempts() {
        return count(Option.startAttempts);
    }

    /**
     * Returns how long opening a service waits for Bloomberg to say which version of the service's schema it serves.
     * A schema is Bloomberg's description of a service's requests and responses. It counts in whole milliseconds.
     * <p>
     * The {@link #requestTimeout()} bounds the opening of a service as a whole.
     *
     * @return the timeout, or empty for blpapi's default: 60 seconds
     */
    public Optional<Duration> schemaCheckTimeout() {
        return option(Option.schemaCheckTimeout, Duration.class);
    }

    /**
     * Returns how long opening a service waits for the download of the service's schema. It counts in whole
     * milliseconds.
     * <p>
     * The {@link #requestTimeout()} bounds the opening of a service as a whole.
     *
     * @return the timeout, or empty for blpapi's default: 120 seconds
     */
    public Optional<Duration> schemaDownloadTimeout() {
        return option(Option.schemaDownloadTimeout, Duration.class);
    }

    /**
     * Returns the share of {@link #maxQueuedEvents()} at which blpapi warns that the session's event thread is falling
     * behind. The library logs the warning. See {@link #slowConsumerWarning(double, double)}.
     *
     * @return the share, or empty for blpapi's default: 0.75
     */
    public OptionalDouble slowConsumerWarningHigh() {
        return fraction(Option.slowConsumerWarningHigh);
    }

    /**
     * Returns the share of {@link #maxQueuedEvents()} at which blpapi says that the session's event thread has caught
     * up. The library logs it. See {@link #slowConsumerWarning(double, double)}.
     *
     * @return the share, or empty for blpapi's default: 0.5
     */
    public OptionalDouble slowConsumerWarningLow() {
        return fraction(Option.slowConsumerWarningLow);
    }

    /**
     * Tells whether blpapi's bandwidth saving measures are on. blpapi does not say what they are.
     *
     * @return whether they are on, or empty for blpapi's default: on
     */
    public Optional<Boolean> bandwidthSaving() {
        return option(Option.bandwidthSaving, Boolean.class);
    }

    /**
     * Returns the name blpapi gives the session in its own log lines, to tell them from another session's.
     *
     * @return the name, or empty for blpapi's default: none
     */
    public Optional<String> sessionName() {
        return option(Option.sessionName, String.class);
    }

    /**
     * Returns which of Bloomberg's APIs the session accepts at the host.
     *
     * @return the API, or empty for blpapi's default: {@link Api#AUTO}
     */
    public Optional<Api> api() {
        return option(Option.api, Api.class);
    }

    /**
     * Returns these settings with other hosts (see {@link #hosts()}).
     *
     * @param h the hosts, tried in order
     * @return the new settings
     * @throws NullPointerException     if the list or one of its hosts is null
     * @throws IllegalArgumentException if the list is empty and no Zero-Footprint port is set: a Zero-Footprint
     *                                  connection ignores its hosts, so it accepts an empty list
     */
    public Connection hosts(List<Host> h) {
        Settings s = settings;
        return new Connection(new Settings(h, s.autoRestart, s.autoStartBbcomm, s.sessionIdentity, s.tls, s.zfp,
                s.connectTimeout, s.requestTimeout, s.stateListener, s.backlogLimit, s.options));
    }

    /**
     * Returns these settings with reconnection turned on or off (see {@link #autoRestart()}).
     *
     * @param b true for the session to reconnect by itself
     * @return the new settings
     */
    public Connection autoRestart(boolean b) {
        Settings s = settings;
        return new Connection(new Settings(s.hosts, b, s.autoStartBbcomm, s.sessionIdentity, s.tls, s.zfp,
                s.connectTimeout, s.requestTimeout, s.stateListener, s.backlogLimit, s.options));
    }

    /**
     * Returns these settings with the start of bbcomm turned on or off (see {@link #autoStartBbcomm()}).
     *
     * @param b true for the session to start bbcomm when needed
     * @return the new settings
     */
    public Connection autoStartBbcomm(boolean b) {
        Settings s = settings;
        return new Connection(new Settings(s.hosts, s.autoRestart, b, s.sessionIdentity, s.tls, s.zfp,
                s.connectTimeout, s.requestTimeout, s.stateListener, s.backlogLimit, s.options));
    }

    /**
     * Returns these settings with an identity for the whole session (see {@link #sessionIdentity()}).
     *
     * @param identity the identity of the whole session, or null for none
     * @return the new settings
     * @throws IllegalArgumentException if it is a user named by id and address alone
     *                                  ({@link Authorisation#serverApi(int, String)}, or a
     *                                  {@link Authorisation.AuthUser#manual(String, String) manual} user without an
     *                                  application), which Bloomberg only authorises per request, through
     *                                  {@link BloombergSession#authorise(Authorisation)}
     */
    public Connection sessionIdentity(@Nullable Authorisation identity) {
        if (identity instanceof Authorisation.ServerApi || (identity instanceof Authorisation.User user
                && user.user() instanceof Authorisation.AuthUser.Manual)) {
            throw new IllegalArgumentException("A user named by id and address alone cannot be the session identity: "
                    + "authorise it with BloombergSession.authorise, or name an application with it");
        }
        Settings s = settings;
        return new Connection(new Settings(s.hosts, s.autoRestart, s.autoStartBbcomm, identity, s.tls, s.zfp,
                s.connectTimeout, s.requestTimeout, s.stateListener, s.backlogLimit, s.options));
    }

    /**
     * Returns these settings with other TLS credentials (see {@link #tls()}).
     *
     * @param t the TLS credentials, or null for none
     * @return the new settings
     * @throws IllegalArgumentException if {@code t} is null on a Zero-Footprint connection
     */
    public Connection tls(@Nullable Tls t) {
        Settings s = settings;
        return new Connection(new Settings(s.hosts, s.autoRestart, s.autoStartBbcomm, s.sessionIdentity, t, s.zfp,
                s.connectTimeout, s.requestTimeout, s.stateListener, s.backlogLimit, s.options));
    }

    /**
     * Returns these settings with another connect timeout (see {@link #connectTimeout()}).
     *
     * @param d the timeout
     * @return the new settings
     * @throws IllegalArgumentException if {@code d} is under 1 ms, or too long to count in milliseconds
     */
    public Connection connectTimeout(Duration d) {
        Settings s = settings;
        return new Connection(new Settings(s.hosts, s.autoRestart, s.autoStartBbcomm, s.sessionIdentity, s.tls, s.zfp,
                d, s.requestTimeout, s.stateListener, s.backlogLimit, s.options));
    }

    /**
     * Returns these settings with another request timeout (see {@link #requestTimeout()}).
     *
     * @param d the timeout, or {@link #NO_TIMEOUT} to wait for as long as Bloomberg takes
     * @return the new settings
     * @throws IllegalArgumentException if {@code d} is under 1 ms, or too long to count in milliseconds without being
     *                                  {@link #NO_TIMEOUT}
     */
    public Connection requestTimeout(Duration d) {
        Settings s = settings;
        return new Connection(new Settings(s.hosts, s.autoRestart, s.autoStartBbcomm, s.sessionIdentity, s.tls, s.zfp,
                s.connectTimeout, d, s.stateListener, s.backlogLimit, s.options));
    }

    /**
     * Returns these settings with a listener told every state change (see {@link #stateListener()}).
     *
     * @param listener the listener; it replaces the one set before
     * @return the new settings
     */
    public Connection onStateChange(Consumer<SessionChange> listener) {
        Settings s = settings;
        return new Connection(new Settings(s.hosts, s.autoRestart, s.autoStartBbcomm, s.sessionIdentity, s.tls, s.zfp,
                s.connectTimeout, s.requestTimeout, listener, s.backlogLimit, s.options));
    }

    /**
     * Returns these settings with another backlog limit (see {@link #backlogLimit()}).
     *
     * @param bytes the limit, positive
     * @return the new settings
     * @throws IllegalArgumentException if {@code bytes} is not positive
     */
    public Connection backlogLimit(long bytes) {
        Settings s = settings;
        return new Connection(new Settings(s.hosts, s.autoRestart, s.autoStartBbcomm, s.sessionIdentity, s.tls, s.zfp,
                s.connectTimeout, s.requestTimeout, s.stateListener, bytes, s.options));
    }

    /**
     * Returns these settings with keep-alive probes turned on or off (see {@link #keepAlive()}).
     *
     * @param enabled true to send keep-alive probes
     * @return the new settings
     */
    public Connection keepAlive(boolean enabled) {
        return with(Map.of(Option.keepAlive, enabled));
    }

    /**
     * Returns these settings with another time of silence before a keep-alive probe (see
     * {@link #keepAliveIdleTime()}).
     *
     * @param d the idle time
     * @return the new settings
     * @throws IllegalArgumentException if {@code d} is under 250 ms, the least blpapi takes, or over
     *                                  {@link Integer#MAX_VALUE} ms
     */
    public Connection keepAliveIdleTime(Duration d) {
        return with(Map.of(Option.keepAliveIdleTime, millis(d, "keep-alive idle time", 250)));
    }

    /**
     * Returns these settings with another wait for the answer to a keep-alive probe (see
     * {@link #keepAliveResponseTimeout()}).
     *
     * @param d the response timeout
     * @return the new settings
     * @throws IllegalArgumentException if {@code d} is under 1 ms or over {@link Integer#MAX_VALUE} ms
     */
    public Connection keepAliveResponseTimeout(Duration d) {
        return with(Map.of(Option.keepAliveResponseTimeout, millis(d, "keep-alive response timeout", 1)));
    }

    /**
     * Returns these settings with another number of events blpapi holds before it drops what arrives (see
     * {@link #maxQueuedEvents()}).
     *
     * @param events the number of events
     * @return the new settings
     * @throws IllegalArgumentException if {@code events} is not positive
     */
    public Connection maxQueuedEvents(int events) {
        return with(Map.of(Option.maxQueuedEvents, positive(events, "maximum number of queued events")));
    }

    /**
     * Returns these settings with another number of requests that may wait for their response at once (see
     * {@link #maxPendingRequests()}).
     *
     * @param requests the number of requests
     * @return the new settings
     * @throws IllegalArgumentException if {@code requests} is not positive
     */
    public Connection maxPendingRequests(int requests) {
        return with(Map.of(Option.maxPendingRequests, positive(requests, "maximum number of pending requests")));
    }

    /**
     * Returns these settings with another size of blpapi's send cache (see {@link #maxSendCacheSize()}).
     *
     * @param size the size, in blpapi's unit
     * @return the new settings
     * @throws IllegalArgumentException if {@code size} is not positive
     */
    public Connection maxSendCacheSize(int size) {
        return with(Map.of(Option.maxSendCacheSize, positive(size, "maximum send cache size")));
    }

    /**
     * Returns these settings with another number of tries of each host while the session starts (see
     * {@link #startAttempts()}).
     *
     * @param attempts the number of attempts
     * @return the new settings
     * @throws IllegalArgumentException if {@code attempts} is not positive
     */
    public Connection startAttempts(int attempts) {
        return with(Map.of(Option.startAttempts, positive(attempts, "number of start attempts")));
    }

    /**
     * Returns these settings with another wait for the version of a service's schema (see
     * {@link #schemaCheckTimeout()}).
     *
     * @param d the timeout
     * @return the new settings
     * @throws IllegalArgumentException if {@code d} is under 1 ms or over {@link Integer#MAX_VALUE} ms
     */
    public Connection schemaCheckTimeout(Duration d) {
        return with(Map.of(Option.schemaCheckTimeout, millis(d, "schema check timeout", 1)));
    }

    /**
     * Returns these settings with another wait for the download of a service's schema (see
     * {@link #schemaDownloadTimeout()}).
     *
     * @param d the timeout
     * @return the new settings
     * @throws IllegalArgumentException if {@code d} is under 1 ms or over {@link Integer#MAX_VALUE} ms
     */
    public Connection schemaDownloadTimeout(Duration d) {
        return with(Map.of(Option.schemaDownloadTimeout, millis(d, "schema download timeout", 1)));
    }

    /**
     * Returns these settings with other thresholds for blpapi's warnings that the session's event thread is falling
     * behind (see {@link #slowConsumerWarningHigh()} and {@link #slowConsumerWarningLow()}).
     * <p>
     * The thresholds are shares of {@link #maxQueuedEvents()}. blpapi warns when more events than {@code high} times
     * that number wait. It says that the thread has caught up when fewer than {@code low} times that number wait. Both
     * are set together, because blpapi needs the low one under the high one.
     *
     * @param high the share at which blpapi warns: above 0, at most 1
     * @param low  the share at which blpapi says the thread has caught up: at least 0, under {@code high}
     * @return the new settings
     * @throws IllegalArgumentException if either is out of its range or not a number, as blpapi counts them (in
     *                                  {@code float})
     */
    public Connection slowConsumerWarning(double high, double low) {
        float h = (float) high;
        float l = (float) low;
        if (!(h > 0 && h <= 1)) {
            throw new IllegalArgumentException("The slow consumer warning's high water mark must be above 0 and at "
                    + "most 1 but was " + high);
        }
        if (!(l >= 0 && l < 1)) {
            throw new IllegalArgumentException("The slow consumer warning's low water mark must be at least 0 and "
                    + "under 1 but was " + low);
        }
        if (l >= h) {
            throw new IllegalArgumentException("The slow consumer warning's low water mark must be below its high "
                    + "water mark but was " + low + " against " + high);
        }
        return with(Map.of(Option.slowConsumerWarningHigh, high, Option.slowConsumerWarningLow, low));
    }

    /**
     * Returns these settings with blpapi's bandwidth saving measures turned on or off (see
     * {@link #bandwidthSaving()}).
     *
     * @param enabled true to turn them on
     * @return the new settings
     */
    public Connection bandwidthSaving(boolean enabled) {
        return with(Map.of(Option.bandwidthSaving, enabled));
    }

    /**
     * Returns these settings with a name for the session in blpapi's log lines (see {@link #sessionName()}).
     *
     * @param name the name, at most 100 characters
     * @return the new settings
     * @throws IllegalArgumentException if {@code name} has more than 100 characters, which blpapi refuses
     */
    public Connection sessionName(String name) {
        Objects.requireNonNull(name, "The session name must not be null");
        if (name.length() > 100) {
            throw new IllegalArgumentException("The session name must have at most 100 characters but has "
                    + name.length());
        }
        return with(Map.of(Option.sessionName, name));
    }

    /**
     * Returns these settings with the API the session accepts at the host (see {@link #api()}).
     * <p>
     * Unset, a session takes the Desktop API where the host serves it, and the Server API otherwise. With
     * {@link Api#DESKTOP} or {@link Api#SERVER}, a start fails when the host serves the other one.
     *
     * @param api the API to accept
     * @return the new settings
     */
    public Connection api(Api api) {
        return with(Map.of(Option.api, Objects.requireNonNull(api, "The API must not be null")));
    }

    private static long defaultBacklogLimit() {
        return Math.min(1L << 30, Runtime.getRuntime().maxMemory() / 4);
    }

    @Override
    public boolean equals(@Nullable Object o) {
        return o instanceof Connection other && settings.equals(other.settings);
    }

    @Override
    public int hashCode() {
        return settings.hashCode();
    }

    /**
     * Returns where the connection goes and how it waits, then the blpapi session options it sets. The TLS password
     * and the token of a session identity are masked.
     *
     * @return the description of the settings
     */
    @Override
    public String toString() {
        Settings s = settings;
        StringBuilder text = new StringBuilder("Connection[")
                .append(s.zfp != null ? "zfp=" + s.zfp : "hosts=" + s.hosts)
                .append(", autoRestart=").append(s.autoRestart).append(", autoStartBbcomm=").append(s.autoStartBbcomm)
                .append(", sessionIdentity=").append(s.sessionIdentity).append(", tls=").append(s.tls)
                .append(", connectTimeout=").append(s.connectTimeout)
                .append(", requestTimeout=")
                .append(NO_TIMEOUT.equals(s.requestTimeout) ? "NO_TIMEOUT" : s.requestTimeout)
                .append(", backlogLimit=").append(s.backlogLimit);
        for (Option option : Option.values()) {
            Object value = s.options.get(option);
            if (value != null) text.append(", ").append(option).append('=').append(value);
        }
        return text.append(']').toString();
    }
}

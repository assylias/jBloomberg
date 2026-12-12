package com.assylias.jbloomberg.api;

import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;

import java.nio.file.Path;
import java.time.Duration;
import java.time.Instant;
import java.time.LocalDate;
import java.util.List;
import java.util.Map;
import java.util.Set;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotEquals;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * The option types, which in 3.x were mutable builders and are now values.
 * <p>
 * {@code HistoricalRequestBuilderTest} and {@code IntradayBarRequestBuilderTest} tested those builders' setters
 * together with the validation and the wire format; the wire format and the validation moved to
 * {@code RequestsTest}, and what is left here is the part that is genuinely about the options themselves: that they
 * are immutable, that a modifier returns a new value, and that equal options are equal, which is what lets the batch
 * layer group requests by them.
 */
@Tag("unit")
public class OptionsTest {

    private static final LocalDate FROM = LocalDate.of(2021, 1, 1);
    private static final LocalDate TO = LocalDate.of(2021, 12, 31);
    private static final Instant START = Instant.parse("2021-06-15T00:00:00Z");

    // ---- History --------------------------------------------------------------------------------------------------

    @Test
    public void historyDefaults() {
        History options = History.between(FROM, TO);

        assertEquals(FROM, options.from());
        assertEquals(TO, options.to());
        assertEquals(History.Periodicity.DAILY, options.periodicity());
        assertEquals(History.Fill.NIL_VALUE, options.fill());
        assertEquals(History.Days.ACTIVE_DAYS_ONLY, options.days());
        assertEquals(History.PeriodAdjustment.ACTUAL, options.periodAdjustment());
        assertEquals(Adjustment.terminalDefaults(), options.adjustment());
        assertTrue(options.maxPoints().isEmpty(), "no limit");
        assertNull(options.currency());
        assertEquals(Missing.FAIL, options.missing());
    }

    @Test
    public void everyHistoryModifierReturnsANewValue() {
        History options = History.between(FROM, TO);

        assertNotEquals(options, options.monthly());
        assertNotEquals(options, options.semiAnnually());
        assertNotEquals(options, options.periodAdjustment(History.PeriodAdjustment.CALENDAR));
        assertEquals(History.PeriodAdjustment.FISCAL, options.periodAdjustment(History.PeriodAdjustment.FISCAL).periodAdjustment());
        assertNotEquals(options, options.with("calendarCodeOverride", "US"));
        assertNotEquals(options, options.fill(History.Fill.PREVIOUS_VALUE));
        assertNotEquals(options, options.days(History.Days.ALL_CALENDAR_DAYS));
        assertNotEquals(options, options.adjusted());
        assertNotEquals(options, options.adjustment(Adjustment.none()));
        assertNotEquals(options, options.maxPoints(20));
        assertNotEquals(options, options.currency(Ccy.of("USD")));
        assertNotEquals(options, options.override("TIME_ZONE_OVERRIDE", "22"));
        assertNotEquals(options, options.missing(Missing.NAN));
        assertNotEquals(options, options.range(FROM, TO.minusDays(1)));

        assertEquals(History.between(FROM, TO), options, "the original is unchanged");
    }

    @Test
    public void rangeKeepsEveryOtherOption() {
        History options = History.between(FROM, TO).monthly().adjusted().range(FROM.plusYears(1), TO.plusYears(1));
        assertEquals(FROM.plusYears(1), options.from());
        assertEquals(History.Periodicity.MONTHLY, options.periodicity());
        assertTrue(options.adjustment().types().contains(Adjustment.Type.SPLITS));
    }

    @Test
    public void thePeriodicityShorthands() {
        History options = History.between(FROM, TO);
        assertEquals(History.Periodicity.DAILY, options.daily().periodicity());
        assertEquals(History.Periodicity.WEEKLY, options.weekly().periodicity());
        assertEquals(History.Periodicity.MONTHLY, options.monthly().periodicity());
        assertEquals(History.Periodicity.QUARTERLY, options.quarterly().periodicity());
        assertEquals(History.Periodicity.SEMI_ANNUALLY, options.semiAnnually().periodicity());
        assertEquals(History.Periodicity.YEARLY, options.yearly().periodicity());
    }

    @Test
    public void adjustedIsAllThree() {
        assertEquals(Adjustment.all(), History.between(FROM, TO).adjusted().adjustment());
        assertEquals(Adjustment.all(),
                Bars.between(START, START.plus(Duration.ofDays(1)), Duration.ofMinutes(1)).adjusted().adjustment());
    }

    // ---- Adjustment -----------------------------------------------------------------------------------------------

    /**
     * The three ways of asking: the terminal chooses, the request names the adjustments, or none.
     */
    @Test
    public void thePriceAdjustmentIsOneOfThreeThings() {
        assertTrue(Adjustment.terminalDefaults().followsTerminalDefaults());
        assertEquals(Set.of(), Adjustment.terminalDefaults().types());

        assertFalse(Adjustment.none().followsTerminalDefaults());
        assertEquals(Set.of(), Adjustment.none().types());
        assertNotEquals(Adjustment.none(), Adjustment.terminalDefaults());

        assertFalse(Adjustment.all().followsTerminalDefaults());
        assertEquals(Set.of(Adjustment.Type.values()), Adjustment.all().types());

        Adjustment some = Adjustment.only(Adjustment.Type.SPLITS, Adjustment.Type.SPLITS, Adjustment.Type.ABNORMAL_DIVIDENDS);
        assertFalse(some.followsTerminalDefaults());
        assertEquals(Set.of(Adjustment.Type.SPLITS, Adjustment.Type.ABNORMAL_DIVIDENDS), some.types());
        assertThrows(UnsupportedOperationException.class, () -> some.types().add(Adjustment.Type.NORMAL_DIVIDENDS));
        assertThrows(NullPointerException.class, () -> Adjustment.only(Adjustment.Type.SPLITS, (Adjustment.Type) null));
        assertThrows(NullPointerException.class, () -> Adjustment.only(null));
    }

    @Test
    public void adjustmentsAreComparedByValueAndPrintReadably() {
        Adjustment a = Adjustment.only(Adjustment.Type.NORMAL_DIVIDENDS, Adjustment.Type.SPLITS);
        Adjustment b = Adjustment.only(Adjustment.Type.SPLITS, Adjustment.Type.NORMAL_DIVIDENDS);
        assertEquals(a, b);
        assertEquals(a.hashCode(), b.hashCode());
        assertNotEquals(a, Adjustment.only(Adjustment.Type.SPLITS));
        assertEquals(Adjustment.all(), Adjustment.only(Adjustment.Type.ABNORMAL_DIVIDENDS, Adjustment.Type.SPLITS,
                Adjustment.Type.NORMAL_DIVIDENDS));

        assertEquals("Adjustment[terminalDefaults]", Adjustment.terminalDefaults().toString());
        assertEquals("Adjustment[none]", Adjustment.none().toString());
        assertEquals("Adjustment[SPLITS, NORMAL_DIVIDENDS]", a.toString());
    }

    @Test
    public void historyOverridesAccumulate() {
        History options = History.between(FROM, TO).override("A", "1").override("B", "2");
        assertEquals(Map.of("A", "1", "B", "2"), options.overrides());
    }

    @Test
    public void equalOptionsAreEqual() {
        assertEquals(History.between(FROM, TO).monthly().adjusted(), History.between(FROM, TO).monthly().adjusted());
    }

    // ---- Ref ------------------------------------------------------------------------------------------------------

    @Test
    public void refDefaults() {
        Ref options = Ref.defaults();
        assertTrue(options.overrides().isEmpty());
        assertEquals(Missing.FAIL, options.missing());
    }

    @Test
    public void everyRefModifierReturnsANewValue() {
        Ref options = Ref.defaults();
        assertNotEquals(options, options.override("A", "1"));
        assertNotEquals(options, options.missing(Missing.NAN));
        assertEquals(Ref.defaults(), options);
        assertEquals(Map.of("A", "1", "B", "2"), options.override("A", "1").override("B", "2").overrides());
        assertThrows(UnsupportedOperationException.class, () -> options.override("A", "1").overrides().put("B", "2"));
    }

    /**
     * Request overrides follow the rule of a field's: the key is normalised as a field name is, the value is kept as
     * written, and setting a key again, in any spelling, replaces its value where it stands.
     */
    @Test
    public void requestOverrideKeysAreNormalisedLikeFieldNames() {
        Ref ref = Ref.defaults().override("best fperiod_override", "1fy").override("A", "1")
                .override("Best_Fperiod_Override", "2fy");
        assertEquals(List.of("BEST_FPERIOD_OVERRIDE", "A"), List.copyOf(ref.overrides().keySet()));
        assertEquals("2fy", ref.overrides().get("BEST_FPERIOD_OVERRIDE"));

        History history = History.between(FROM, TO).override("eqy fund crncy", "JPY");
        assertEquals(Map.of("EQY_FUND_CRNCY", "JPY"), history.overrides());
        assertThrows(IllegalArgumentException.class, () -> Ref.defaults().override("-", "1"));
        assertThrows(IllegalArgumentException.class, () -> History.between(FROM, TO).override(" ", "1"));
    }

    // ---- Bars -----------------------------------------------------------------------------------------------------

    @Test
    public void barDefaults() {
        Bars bars = Bars.between(START, START.plus(Duration.ofDays(1)), Duration.ofMinutes(1));

        assertEquals(Bars.EventType.TRADE, bars.eventType());
        assertFalse(bars.fillInitialBar());
        assertEquals(Adjustment.terminalDefaults(), bars.adjustment());
        assertEquals(Missing.FAIL, bars.missing());
    }

    @Test
    public void everyBarModifierReturnsANewValue() {
        Bars bars = Bars.between(START, START.plus(Duration.ofDays(1)), Duration.ofMinutes(1));

        assertNotEquals(bars, bars.eventType(Bars.EventType.BID));
        assertNotEquals(bars, bars.adjusted());
        assertNotEquals(bars, bars.adjustment(Adjustment.none()));
        assertNotEquals(bars, bars.with("anElement", true));
        assertNotEquals(bars, bars.fillInitialBar(true));
        assertNotEquals(bars, bars.missing(Missing.NAN));
        assertEquals(Missing.NAN, bars.missing(Missing.NAN).missing());
        assertTrue(bars.fillInitialBar(true).fillInitialBar());
        assertEquals(Bars.between(START, START.plus(Duration.ofDays(1)), Duration.ofMinutes(1)), bars);
    }

    /**
     * Bloomberg's interval is a number of minutes, so anything finer would be silently rounded on the way out.
     */
    @Test
    public void aBarIntervalMustBeAWholeNumberOfMinutes() {
        Instant end = START.plus(Duration.ofDays(1));
        IllegalArgumentException e = assertThrows(IllegalArgumentException.class,
                () -> Bars.between(START, end, Duration.ofSeconds(90)));
        assertTrue(e.getMessage().contains("PT1M30S"), e.getMessage());

        assertEquals(Duration.ofMinutes(1), Bars.between(START, end, Duration.ofMinutes(1)).interval());
        assertEquals(Duration.ofDays(1), Bars.between(START, end, Duration.ofDays(1)).interval());
    }

    // ---- SubscriptionOptions --------------------------------------------------------------------------------------

    /**
     * The default is deliberately the one that loses nothing: conflating by value would drop a second trade at the
     * same price, which is what 3.x did whether the caller wanted it or not.
     */
    @Test
    public void subscriptionDefaultsLoseNothing() {
        SubscriptionOptions options = SubscriptionOptions.defaults();

        assertEquals(Duration.ZERO, options.throttle());
        assertEquals(Conflation.NONE, options.conflation());
        assertEquals(1024, options.bufferSize());
    }

    @Test
    public void everySubscriptionModifierReturnsANewValue() {
        SubscriptionOptions options = SubscriptionOptions.defaults();

        assertNotEquals(options, options.throttle(Duration.ofSeconds(1)));
        assertNotEquals(options, options.conflation(Conflation.LATEST));
        assertNotEquals(options, options.bufferSize(1));
        assertNotEquals(options, options.with("delayed", true));
        assertEquals(SubscriptionOptions.defaults(), options);
    }

    /**
     * A buffer of no message never delivers an update, and Bloomberg's interval counts in milliseconds: a positive
     * throttle under 1 ms would go out as no interval at all.
     */
    @Test
    public void subscriptionOptionsAreCheckedWhenSet() {
        SubscriptionOptions options = SubscriptionOptions.defaults();

        assertThrows(IllegalArgumentException.class, () -> options.bufferSize(0));
        assertThrows(IllegalArgumentException.class, () -> options.bufferSize(-1));
        assertThrows(IllegalArgumentException.class, () -> options.throttle(Duration.ofSeconds(-1)));
        assertThrows(IllegalArgumentException.class, () -> options.throttle(Duration.ofNanos(500_000)));
        assertThrows(IllegalArgumentException.class, () -> options.throttle(Duration.ofSeconds(Long.MAX_VALUE)));
        assertThrows(NullPointerException.class, () -> options.throttle(null));
        assertThrows(NullPointerException.class, () -> options.conflation(null));
        assertEquals(Duration.ZERO, options.throttle(Duration.ofSeconds(1)).throttle(Duration.ZERO).throttle());
    }

    @Test
    public void aThrottleIsZeroOrBetweenOneTenthOfASecondAndOneDay() {
        SubscriptionOptions options = SubscriptionOptions.defaults();

        assertEquals(Duration.ofMillis(100), options.throttle(Duration.ofMillis(100)).throttle());
        assertEquals(Duration.ofDays(1), options.throttle(Duration.ofDays(1)).throttle());
        for (Duration refused : new Duration[]{Duration.ofMillis(1), Duration.ofMillis(50), Duration.ofMillis(99),
                Duration.ofDays(1).plusSeconds(1), Duration.ofHours(25)}) {
            IllegalArgumentException e = assertThrows(IllegalArgumentException.class, () -> options.throttle(refused));
            assertTrue(e.getMessage().contains("0.1 s") && e.getMessage().contains("86,400 s"), e.getMessage());
        }
    }

    /**
     * An option of the caller's own is {@code name} for {@code true} and {@code name=value} for a string or a number;
     * the two options the library writes itself are not the caller's to set.
     */
    @Test
    public void aSubscriptionOptionOfTheCallersOwnIsAFlagOrAValue() {
        SubscriptionOptions options = SubscriptionOptions.defaults();

        assertEquals(Map.of("delayed", true, "a", "b", "n", 5), options.with("delayed", true).with("a", "b").with("n", 5)
                .elements());
        assertEquals(Map.of("a", "c"), options.with("a", "b").with("a", "c").elements(), "set again, it replaces");
        for (Object refused : java.util.Arrays.asList(false, null, List.of("a"), Duration.ZERO, Double.NaN)) {
            assertThrows(IllegalArgumentException.class, () -> options.with("x", refused), String.valueOf(refused));
        }
        for (String name : List.of("useGMT", "usegmt", "interval", "", "a=b", "a&b")) {
            IllegalArgumentException e = assertThrows(IllegalArgumentException.class, () -> options.with(name, true));
            assertTrue(e.getMessage().contains("'" + name + "'"), e.getMessage());
        }
        assertThrows(IllegalArgumentException.class, () -> options.with("a", "b&c"));
    }

    // ---- Connection -----------------------------------------------------------------------------------------------

    @Test
    public void desktopConnectsToTheLocalTerminal() {
        Connection connection = Connection.desktop();

        assertEquals(List.of(new Connection.Host("localhost", 8194)), connection.hosts());
        assertTrue(connection.autoRestart(), "a terminal that logs out and back in keeps its session");
        assertFalse(connection.autoStartBbcomm(), "bbcomm is started only when asked for");
        assertNull(connection.sessionIdentity());
        assertNull(connection.tls());
        assertNull(connection.zfp());
        assertEquals(Duration.ofSeconds(30), connection.connectTimeout());
        assertEquals(Duration.ofMinutes(5), connection.requestTimeout());
    }

    @Test
    public void serverKeepsEveryOtherSetting() {
        Connection connection = Connection.server("bpipe.example.com", 8194);

        assertEquals(List.of(new Connection.Host("bpipe.example.com", 8194)), connection.hosts());
        assertEquals(Connection.desktop().connectTimeout(), connection.connectTimeout());
    }

    @Test
    public void zfpIgnoresHostsAndNeedsTls() {
        Connection.Tls tls = Connection.Tls.of(Path.of("client.pk12"), "secret", Path.of("trust.pk7"));
        Connection connection = Connection.zfp(Connection.Zfp.PORT_8194, tls);

        assertTrue(connection.hosts().isEmpty());
        assertEquals(Connection.Zfp.PORT_8194, connection.zfp());
        assertEquals(tls, connection.tls());
    }

    @Test
    public void everyConnectionModifierReturnsANewValue() {
        Connection connection = Connection.desktop();

        assertNotEquals(connection.hosts(), connection.hosts(List.of(new Connection.Host("a", 1))).hosts());
        assertFalse(connection.autoRestart(false).autoRestart());
        assertTrue(connection.autoStartBbcomm(true).autoStartBbcomm());
        assertEquals(Authorisation.user(), connection.sessionIdentity(Authorisation.user()).sessionIdentity());
        assertEquals(Duration.ofSeconds(5), connection.connectTimeout(Duration.ofSeconds(5)).connectTimeout());
        assertEquals(Duration.ofSeconds(2), connection.requestTimeout(Duration.ofSeconds(2)).requestTimeout());
        assertEquals(Connection.desktop(), connection);
    }

    @Test
    public void theHostsAreCopied() {
        List<Connection.Host> hosts = new java.util.ArrayList<>(List.of(new Connection.Host("a", 1)));
        Connection connection = Connection.desktop().hosts(hosts);
        hosts.add(new Connection.Host("b", 2));

        assertEquals(List.of(new Connection.Host("a", 1)), connection.hosts());
    }

    @Test
    public void aConnectionNeedsHostsUnlessItIsZeroFootprint() {
        assertThrows(NullPointerException.class, () -> Connection.desktop().hosts(null));
        assertThrows(NullPointerException.class, () -> Connection.desktop().hosts(java.util.Arrays.asList(
                new Connection.Host("a", 1), null)));
        assertThrows(IllegalArgumentException.class, () -> Connection.desktop().hosts(List.of()));
        assertThrows(NullPointerException.class, () -> Connection.desktop().onStateChange(null));
    }

    /**
     * A host blpapi could not connect to is refused where it is written, not when the session starts.
     */
    @Test
    public void aHostNeedsANameAndAPortATcpConnectionCanUse() {
        assertThrows(NullPointerException.class, () -> new Connection.Host(null, 8194));
        assertThrows(IllegalArgumentException.class, () -> new Connection.Host("", 8194));
        assertThrows(IllegalArgumentException.class, () -> new Connection.Host(" ", 8194));
        for (int port : List.of(0, -1, 65_536)) {
            IllegalArgumentException e = assertThrows(IllegalArgumentException.class,
                    () -> new Connection.Host("localhost", port), String.valueOf(port));
            assertTrue(e.getMessage().contains(String.valueOf(port)), e.getMessage());
        }
        assertThrows(IllegalArgumentException.class, () -> Connection.server("bpipe", 0));
        assertEquals(65_535, new Connection.Host("localhost", 65_535).port());
    }

    @Test
    public void aTimeoutIsAtLeastOneMillisecond() {
        Connection connection = Connection.desktop();
        for (Duration refused : List.of(Duration.ZERO, Duration.ofSeconds(-1), Duration.ofNanos(500_000))) {
            assertThrows(IllegalArgumentException.class, () -> connection.requestTimeout(refused), refused.toString());
            assertThrows(IllegalArgumentException.class, () -> connection.connectTimeout(refused), refused.toString());
        }
        assertThrows(NullPointerException.class, () -> connection.requestTimeout(null));
        assertEquals(Duration.ofMillis(1), connection.requestTimeout(Duration.ofMillis(1)).requestTimeout());
    }

    /**
     * A timeout counts in milliseconds, so one too long for that is refused when it is set rather than failing each
     * request after it was sent; waiting for ever is said with {@link Connection#NO_TIMEOUT}.
     */
    @Test
    public void noTimeoutIsSaidWithItsOwnConstant() {
        Connection connection = Connection.desktop();
        Duration tooLong = Duration.ofSeconds(Long.MAX_VALUE / 1000 + 1);

        IllegalArgumentException e = assertThrows(IllegalArgumentException.class,
                () -> connection.requestTimeout(tooLong));
        assertTrue(e.getMessage().contains("NO_TIMEOUT"), e.getMessage());
        assertThrows(IllegalArgumentException.class, () -> connection.connectTimeout(tooLong));
        assertThrows(IllegalArgumentException.class, () -> connection.connectTimeout(Connection.NO_TIMEOUT));

        Duration largest = Duration.ofSeconds(Long.MAX_VALUE, 999_999_999);
        assertEquals(Connection.NO_TIMEOUT, largest);
        assertEquals(Connection.NO_TIMEOUT, java.time.temporal.ChronoUnit.FOREVER.getDuration());
        assertEquals(Connection.NO_TIMEOUT, connection.requestTimeout(largest).requestTimeout());
    }

    @Test
    public void aZeroFootprintConnectionNeedsTls() {
        Connection.Tls tls = Connection.Tls.of(Path.of("client.pk12"), "secret", Path.of("trust.pk7"));
        assertThrows(IllegalArgumentException.class, () -> Connection.zfp(Connection.Zfp.PORT_8194, tls).tls(null));
        assertNull(Connection.desktop().sessionIdentity(Authorisation.user()).sessionIdentity(null).sessionIdentity());
    }

    @Test
    public void aConnectionSaysWhereItGoesButNotItsSecrets() {
        Connection.Tls tls = Connection.Tls.of(Path.of("client.pk12"), "secret", Path.of("trust.pk7"));
        String text = Connection.server("bpipe", 8194).tls(tls).toString();

        assertTrue(text.contains("bpipe"), text);
        assertFalse(text.contains("secret"), text);
    }

    @Test
    public void blpapisSessionOptionsAreUnsetUntilSet() {
        Connection connection = Connection.desktop();

        assertTrue(connection.keepAlive().isEmpty());
        assertTrue(connection.keepAliveIdleTime().isEmpty());
        assertTrue(connection.keepAliveResponseTimeout().isEmpty());
        assertTrue(connection.maxQueuedEvents().isEmpty());
        assertTrue(connection.maxPendingRequests().isEmpty());
        assertTrue(connection.maxSendCacheSize().isEmpty());
        assertTrue(connection.startAttempts().isEmpty());
        assertTrue(connection.schemaCheckTimeout().isEmpty());
        assertTrue(connection.schemaDownloadTimeout().isEmpty());
        assertTrue(connection.slowConsumerWarningHigh().isEmpty());
        assertTrue(connection.slowConsumerWarningLow().isEmpty());
        assertTrue(connection.bandwidthSaving().isEmpty());
        assertTrue(connection.sessionName().isEmpty());
        assertTrue(connection.api().isEmpty());
        assertEquals("Connection[hosts=[Host[host=localhost, port=8194]], autoRestart=true, autoStartBbcomm=false, "
                + "sessionIdentity=null, tls=null, connectTimeout=PT30S, requestTimeout=PT5M, backlogLimit="
                + connection.backlogLimit() + "]", connection.toString());
    }

    @Test
    public void blpapisSessionOptionsAreKeptAndPrinted() {
        Connection connection = Connection.desktop()
                .keepAlive(false)
                .keepAliveIdleTime(Duration.ofSeconds(7))
                .keepAliveResponseTimeout(Duration.ofSeconds(2))
                .maxQueuedEvents(500)
                .maxPendingRequests(64)
                .maxSendCacheSize(4096)
                .startAttempts(5)
                .schemaCheckTimeout(Duration.ofSeconds(11))
                .schemaDownloadTimeout(Duration.ofMinutes(4))
                .slowConsumerWarning(0.9, 0.25)
                .bandwidthSaving(false)
                .sessionName("prices")
                .api(Connection.Api.SERVER);

        assertEquals(java.util.Optional.of(false), connection.keepAlive());
        assertEquals(java.util.Optional.of(Duration.ofSeconds(7)), connection.keepAliveIdleTime());
        assertEquals(java.util.Optional.of(Duration.ofSeconds(2)), connection.keepAliveResponseTimeout());
        assertEquals(java.util.OptionalInt.of(500), connection.maxQueuedEvents());
        assertEquals(java.util.OptionalInt.of(64), connection.maxPendingRequests());
        assertEquals(java.util.OptionalInt.of(4096), connection.maxSendCacheSize());
        assertEquals(java.util.OptionalInt.of(5), connection.startAttempts());
        assertEquals(java.util.Optional.of(Duration.ofSeconds(11)), connection.schemaCheckTimeout());
        assertEquals(java.util.Optional.of(Duration.ofMinutes(4)), connection.schemaDownloadTimeout());
        assertEquals(java.util.OptionalDouble.of(0.9), connection.slowConsumerWarningHigh());
        assertEquals(java.util.OptionalDouble.of(0.25), connection.slowConsumerWarningLow());
        assertEquals(java.util.Optional.of(false), connection.bandwidthSaving());
        assertEquals(java.util.Optional.of("prices"), connection.sessionName());
        assertEquals(java.util.Optional.of(Connection.Api.SERVER), connection.api());
        assertEquals(connection, Connection.desktop().api(Connection.Api.SERVER).sessionName("prices")
                .bandwidthSaving(false).slowConsumerWarning(0.9, 0.25).schemaDownloadTimeout(Duration.ofMinutes(4))
                .schemaCheckTimeout(Duration.ofSeconds(11)).startAttempts(5).maxSendCacheSize(4096)
                .maxPendingRequests(64).maxQueuedEvents(500).keepAliveResponseTimeout(Duration.ofSeconds(2))
                .keepAliveIdleTime(Duration.ofSeconds(7)).keepAlive(false));
        assertNotEquals(connection, connection.sessionName("other"));
        assertEquals(connection.maxQueuedEvents(), connection.requestTimeout(Duration.ofSeconds(1)).maxQueuedEvents());
        assertTrue(connection.toString().endsWith(", keepAlive=false, keepAliveIdleTime=PT7S, "
                + "keepAliveResponseTimeout=PT2S, maxQueuedEvents=500, maxPendingRequests=64, maxSendCacheSize=4096, "
                + "startAttempts=5, schemaCheckTimeout=PT11S, schemaDownloadTimeout=PT4M, "
                + "slowConsumerWarningHigh=0.9, slowConsumerWarningLow=0.25, bandwidthSaving=false, sessionName=prices, "
                + "api=SERVER]"),
                connection.toString());
    }

    @Test
    public void aRefusedSessionOptionSaysWhatItTakes() {
        Connection connection = Connection.desktop();

        IllegalArgumentException e = assertThrows(IllegalArgumentException.class,
                () -> connection.keepAliveIdleTime(Duration.ofMillis(100)));
        assertEquals("The keep-alive idle time must be between 250 ms and 2147483647 ms but was PT0.1S",
                e.getMessage());
        e = assertThrows(IllegalArgumentException.class, () -> connection.maxQueuedEvents(0));
        assertEquals("The maximum number of queued events must be positive but was 0", e.getMessage());
        e = assertThrows(IllegalArgumentException.class, () -> connection.slowConsumerWarning(0.5, 0.6));
        assertEquals("The slow consumer warning's low water mark must be below its high water mark but was 0.6 "
                + "against 0.5", e.getMessage());
        e = assertThrows(IllegalArgumentException.class, () -> connection.sessionName("x".repeat(101)));
        assertEquals("The session name must have at most 100 characters but has 101", e.getMessage());
        assertThrows(NullPointerException.class, () -> connection.keepAliveIdleTime(null));
        assertThrows(NullPointerException.class, () -> connection.keepAliveResponseTimeout(null));
        assertThrows(NullPointerException.class, () -> connection.schemaCheckTimeout(null));
        assertThrows(NullPointerException.class, () -> connection.schemaDownloadTimeout(null));
        assertThrows(NullPointerException.class, () -> connection.sessionName(null));
        assertThrows(NullPointerException.class, () -> connection.api(null));
    }

    @Test
    public void aStateListenerIsPartOfTheConnection() {
        java.util.List<SessionChange> seen = new java.util.ArrayList<>();
        Connection connection = Connection.desktop().onStateChange(seen::add);

        try (BloombergSession session = new com.assylias.jbloomberg.api.testing.FakeBloombergSession()) {
            connection.stateListener().accept(new SessionChange(session, SessionState.STARTED, null));
            assertEquals(List.of(new SessionChange(session, SessionState.STARTED, null)), seen);
        }
    }

    // ---- Authorisation --------------------------------------------------------------------------------------------

    @Test
    public void authorisationsAreValues() {
        assertEquals(Authorisation.user(), Authorisation.user(Authorisation.AuthUser.logon()));
        assertEquals(Authorisation.serverApi(1234, "10.0.0.1"), Authorisation.serverApi(1234, "10.0.0.1"));
        assertNotEquals(Authorisation.serverApi(1234, "10.0.0.1"),
                Authorisation.user(Authorisation.AuthUser.manual("1234", "10.0.0.1")));
        assertNotEquals(Authorisation.application("a"), Authorisation.application("b"));
        assertEquals(Authorisation.token("t"), Authorisation.token("t"));
    }

    // ---- Ticks ----------------------------------------------------------------------------------------------------

    @Test
    public void tickDefaults() {
        Instant end = START.plus(Duration.ofHours(1));
        Ticks ticks = Ticks.between(START, end);

        assertEquals(START, ticks.from());
        assertEquals(end, ticks.to());
        assertEquals(List.of(TickType.TRADE), ticks.types());
        assertFalse(ticks.conditionCodes());
        assertFalse(ticks.exchangeCodes());
        assertEquals(Missing.FAIL, ticks.missing());
    }

    @Test
    public void everyTicksModifierReturnsANewValue() {
        Instant end = START.plus(Duration.ofHours(1));
        Ticks ticks = Ticks.between(START, end, TickType.BID, TickType.ASK);

        assertEquals(List.of(TickType.BID, TickType.ASK), ticks.types());
        assertEquals(Ticks.between(START, end, List.of(TickType.BID, TickType.ASK)), ticks);
        assertNotEquals(ticks, ticks.types(TickType.TRADE));
        assertNotEquals(ticks, ticks.conditionCodes(true));
        assertNotEquals(ticks, ticks.exchangeCodes(true));
        assertNotEquals(ticks, ticks.missing(Missing.NAN));
        assertEquals(Missing.NAN, ticks.missing(Missing.NAN).missing());
        assertTrue(ticks.conditionCodes(true).conditionCodes());
        assertTrue(ticks.exchangeCodes(true).exchangeCodes());
        assertFalse(ticks.conditionCodes());
        assertFalse(ticks.exchangeCodes());
    }

    /**
     * {@link TickType#OTHER} stands for the event types of a response the enum does not name, so it cannot be asked
     * for: the types a request sends are the same enum.
     */
    @Test
    public void ticksRefuseTheTypeThatStandsForUnknownEvents() {
        Instant end = START.plus(Duration.ofHours(1));
        assertThrows(IllegalArgumentException.class, () -> Ticks.between(START, end, TickType.OTHER));
        assertThrows(IllegalArgumentException.class, () -> Ticks.between(START, end, List.of(TickType.TRADE, TickType.OTHER)));
        assertThrows(IllegalArgumentException.class, () -> Ticks.between(START, end).types(TickType.BID, TickType.OTHER));
        assertThrows(NullPointerException.class, () -> Ticks.between(START, end).missing(null));
        assertThrows(NullPointerException.class, () -> Bars.between(START, end, Duration.ofMinutes(1)).missing(null));
    }

    @Test
    public void ticksRejectsNullOrInvertedDates() {
        Instant end = START.plus(Duration.ofHours(1));
        assertThrows(NullPointerException.class, () -> Ticks.between(null, end));
        assertThrows(NullPointerException.class, () -> Ticks.between(START, null));
        assertThrows(IllegalArgumentException.class, () -> Ticks.between(end, START));
        assertEquals(List.of(TickType.TRADE), Ticks.between(START, end, List.of()).types());
    }

    // ---- checked when built ---------------------------------------------------------------------------------------

    /**
     * Dates outside the years Bloomberg can be asked for are refused when the options are built, as an
     * {@link IllegalArgumentException} like every other refused option, not when the request is.
     */
    @Test
    public void datesBloombergCannotBeAskedForAreRefusedWhenBuilt() {
        assertThrows(IllegalArgumentException.class, () -> History.between(LocalDate.MIN, TO));
        assertThrows(IllegalArgumentException.class, () -> History.between(FROM, LocalDate.MAX));
        assertThrows(IllegalArgumentException.class, () -> History.between(FROM, TO).range(FROM, LocalDate.of(10000, 1, 1)));
        assertThrows(IllegalArgumentException.class, () -> History.between(TO, FROM));
        assertThrows(IllegalArgumentException.class, () -> Bars.between(Instant.MIN, START, Duration.ofMinutes(1)));
        assertThrows(IllegalArgumentException.class, () -> Ticks.between(START, Instant.MAX));
        assertThrows(IllegalArgumentException.class, () -> Ticks.between(START.plusSeconds(1), START));
    }

    /**
     * No limit is the absence of a limit, not a limit of zero.
     */
    @Test
    public void aLimitOnThePointsIsAtLeastOne() {
        assertThrows(IllegalArgumentException.class, () -> History.between(FROM, TO).maxPoints(0));
        assertThrows(IllegalArgumentException.class, () -> History.between(FROM, TO).maxPoints(-1));
        assertEquals(java.util.OptionalInt.of(1), History.between(FROM, TO).maxPoints(1).maxPoints());
    }

    @Test
    public void nullOptionsAreRefusedWhenBuilt() {
        assertThrows(NullPointerException.class, () -> Ref.defaults().missing(null));
        assertThrows(NullPointerException.class, () -> History.between(FROM, TO).missing(null));
        assertThrows(NullPointerException.class, () -> History.between(FROM, TO).periodicity(null));
        assertThrows(NullPointerException.class, () -> History.between(FROM, TO).override("A", null));
        assertThrows(NullPointerException.class, () -> Ref.defaults().override(null, "1"));
        assertThrows(NullPointerException.class, () -> Bars.between(START, START, Duration.ofMinutes(1)).eventType(null));
        assertThrows(NullPointerException.class, () -> Bars.between(START, START, null));
        assertThrows(NullPointerException.class, () -> Ticks.between(START, START, (List<TickType>) null));
    }

    /**
     * Bloomberg's three period adjustments, of which a boolean could only ask for two.
     */
    @Test
    public void everyPeriodAdjustmentCanBeAskedFor() {
        for (History.PeriodAdjustment a : History.PeriodAdjustment.values()) {
            assertEquals(a, History.between(FROM, TO).periodAdjustment(a).periodAdjustment());
        }
        assertEquals(List.of("ACTUAL", "CALENDAR", "FISCAL"),
                java.util.Arrays.stream(History.PeriodAdjustment.values()).map(Enum::name).toList());
    }

    /**
     * Bloomberg's intraday bar request has no gap filling of its own, so the option that claimed to ask for it is gone.
     */
    @Test
    public void barsHaveNoGapFill() {
        assertThrows(NoSuchMethodException.class, () -> Bars.class.getMethod("gapFill", boolean.class));
    }

    /**
     * An element of the caller's own, beside the typed options; the elements the library writes are refused whatever
     * their case, set or not.
     */
    @Test
    public void anElementOfTheCallersOwnIsCheckedWhenSet() {
        History history = History.between(FROM, TO);
        assertEquals(Map.of("calendarCodeOverride", "US", "list", List.of("a", 1), "seq", Map.of("k", true)),
                history.with("calendarCodeOverride", "US").with("list", List.of("a", 1)).with("seq", Map.of("k", true))
                        .elements());
        for (String written : List.of("securities", "fields", "overrides", "startDate", "endDate", "maxDataPoints",
                "currency", "periodicityAdjustment", "MAXDATAPOINTS")) {
            IllegalArgumentException e = assertThrows(IllegalArgumentException.class, () -> history.with(written, "x"));
            assertTrue(e.getMessage().contains("'" + written + "'"), e.getMessage());
        }
        assertThrows(IllegalArgumentException.class, () -> Ref.defaults().with("overrides", "x"));
        assertThrows(IllegalArgumentException.class,
                () -> Bars.between(START, START, Duration.ofMinutes(1)).with("gapFillInitialBar", true));
        assertThrows(IllegalArgumentException.class, () -> Ticks.between(START, START).with("eventTypes", "TRADE"));
        assertEquals(Map.of("includeTradeId", true), Ticks.between(START, START).with("includeTradeId", true).elements());
        assertEquals(Map.of("returnEids", true), Ref.defaults().with("returnEids", true).elements());

        List<Object> refused = new java.util.ArrayList<>(List.of(new String[] {"a"}, List.of(List.of("a")),
                java.util.Optional.of("a"), java.time.LocalDateTime.of(2026, 1, 2, 3, 4), Duration.ZERO));
        refused.add(java.util.Arrays.asList("a", null));
        refused.add(null);
        for (Object value : refused) {
            assertThrows(IllegalArgumentException.class, () -> history.with("x", value), String.valueOf(value));
        }
    }

    /**
     * A date of the caller's own falls in the years 1 to 9999, as the typed options' dates do, inside a list or a map
     * too.
     */
    @Test
    public void aDateOfTheCallersOwnIsCheckedAsTheTypedDatesAre() {
        History history = History.between(FROM, TO);
        for (Object refused : List.of(LocalDate.of(0, 1, 1), LocalDate.of(10_000, 1, 1), java.time.Instant.MAX,
                java.time.Instant.parse("-0005-06-15T00:00:00Z"),
                java.time.OffsetDateTime.of(-5, 6, 15, 0, 0, 0, 0, java.time.ZoneOffset.UTC),
                List.of(LocalDate.of(-1, 1, 1)), Map.of("k", java.time.Instant.MIN))) {
            IllegalArgumentException e = assertThrows(IllegalArgumentException.class,
                    () -> history.with("startDateTime", refused), String.valueOf(refused));
            assertTrue(e.getMessage().contains("9999"), e.getMessage());
        }
        assertEquals(Map.of("d", LocalDate.of(1, 1, 1)), history.with("d", LocalDate.of(1, 1, 1)).elements());
    }

    @Test
    public void optionsSayWhatTheyHold() {
        assertTrue(History.between(FROM, TO).monthly().toString().contains("MONTHLY"));
        assertTrue(Ref.defaults().override("K", "V").toString().contains("K=V"));
        assertTrue(Ticks.between(START, START).toString().contains("TRADE"));
        assertTrue(Bars.between(START, START, Duration.ofMinutes(5)).toString().contains("PT5M"));
    }

    // ---- exceptions -----------------------------------------------------------------------------------------------

    @Test
    public void everyExceptionSaysWhatFailed() {
        assertEquals("BAD_ARGS - malformed", new RequestException("BAD_ARGS", "malformed").getMessage());
        assertEquals("BAD_ARGS", new RequestException("BAD_ARGS", "malformed").category());
        assertEquals("NO_AUTH - refused", new AuthorisationException("NO_AUTH", "refused").getMessage());
        assertEquals("NO_AUTH", new AuthorisationException("NO_AUTH", "refused").category());

        SecurityError error = new SecurityError("XXX", "BAD_SEC", null, 15, "Unknown");
        BloombergDataException data = new BloombergDataException(List.of(error));
        assertEquals(List.of(error), data.errors());
        assertTrue(data.getMessage().contains("1 error"), data.getMessage());

        MissingValueException missing = new MissingValueException("IBM US Equity", Fields.PX_LAST, error);
        assertEquals("IBM US Equity", missing.security());
        assertEquals(Fields.PX_LAST, missing.field());
        assertSame(error, missing.reason());
        assertEquals(List.of(error), missing.errors(), "a missing value is a data exception with one error");
        assertEquals("No value for PX_LAST on IBM US Equity: " + error, missing.getMessage());
        MissingValueException unexplained = new MissingValueException("IBM US Equity", Fields.PX_LAST, null);
        assertEquals(List.of(new FieldError("IBM US Equity", Fields.PX_LAST, "MISSING_VALUE", null, 0,
                "Bloomberg returned no value for PX_LAST")), unexplained.errors(), "one error, the library's own");
        assertNull(unexplained.reason());
        assertEquals("No value for PX_LAST on IBM US Equity", unexplained.getMessage());
        LocalDate day = LocalDate.of(2026, 8, 24);
        assertEquals(List.of(day), ((FieldError) new MissingValueException("IBM US Equity", Fields.PX_LAST, day, null)
                .errors().get(0)).dates());
        assertThrows(IllegalArgumentException.class, () -> new BloombergDataException(List.of()));
    }

    @Test
    public void everyExceptionIsABloombergException() {
        assertTrue(BloombergException.class.isAssignableFrom(RequestException.class));
        assertTrue(BloombergException.class.isAssignableFrom(RequestTimeoutException.class));
        assertTrue(BloombergException.class.isAssignableFrom(AuthorisationException.class));
        assertTrue(BloombergException.class.isAssignableFrom(ConnectionException.class));
        assertTrue(BloombergException.class.isAssignableFrom(BloombergDataException.class));
        assertTrue(BloombergDataException.class.isAssignableFrom(MissingValueException.class));
    }
}

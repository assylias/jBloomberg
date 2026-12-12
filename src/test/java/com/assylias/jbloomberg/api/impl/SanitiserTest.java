package com.assylias.jbloomberg.api.impl;

import com.bloomberglp.blpapi.CorrelationID;
import com.bloomberglp.blpapi.Datetime;
import com.bloomberglp.blpapi.Element;
import com.bloomberglp.blpapi.Schema;
import com.fasterxml.jackson.databind.node.JsonNodeFactory;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.io.IOException;
import java.net.InetAddress;
import java.net.UnknownHostException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.Locale;
import java.util.Set;
import java.util.function.Function;

import static com.assylias.jbloomberg.api.impl.RecordedElement.array;
import static com.assylias.jbloomberg.api.impl.RecordedElement.character;
import static com.assylias.jbloomberg.api.impl.RecordedElement.float32;
import static com.assylias.jbloomberg.api.impl.RecordedElement.int32;
import static com.assylias.jbloomberg.api.impl.RecordedElement.int64;
import static com.assylias.jbloomberg.api.impl.RecordedElement.nullValue;
import static com.assylias.jbloomberg.api.impl.RecordedElement.string;
import static com.assylias.jbloomberg.api.impl.RecordedElement.time;
import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotEquals;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * {@link Sanitiser} against its contract: a number inside a data container becomes a synthetic value that depends
 * on the value, equal values alike and different values apart across the whole recording, and keeps its datatype;
 * trade ids, Bloomberg's host and service names and this machine's name are replaced; every other read answers as
 * the raw tree does, the same input gives the same output every time, and a recording already sanitised is left as it
 * is, on disk as in memory.
 */
@Tag("unit")
@SuppressWarnings("deprecation")
public class SanitiserTest {

    private static final String KEY_HEX = "3f9a1c0b7e21";
    private static final Set<String> ROW_ARRAYS = Set.of("barTickData", "tickData");
    private static final Datetime STAMP = new Datetime(2017, 1, 3, 13, 5, 7, 250);

    @TempDir
    Path folder;

    // ---- what is replaced -----------------------------------------------------------------------------------------

    @Test
    public void numbersInFieldData_becomeSyntheticValues_andKeepTheirDatatype() {
        Recording sanitised = Sanitiser.sanitise(recording(event("RESPONSE", referenceResponse())));

        Element securities = element(sanitised, 0, 0).getElement("securityData");
        Element ibm = securities.getValueAsElement(0);
        Element fieldData = ibm.getElement("fieldData");
        assertEquals(3.1, fieldData.getElement("PX_LAST").getValueAsFloat64());
        assertEquals(101L, fieldData.getElement("VOLUME").getValueAsInt64());
        assertEquals(Schema.Datatype.INT64, fieldData.getElement("VOLUME").datatype());
        assertEquals(4.1f, fieldData.getElement("PX_RATIO").getValueAsFloat32());
        assertEquals(Schema.Datatype.FLOAT32, fieldData.getElement("PX_RATIO").datatype());
        assertEquals(102, fieldData.getElement("PX_COUNT").getValueAsInt32());
        assertEquals(Schema.Datatype.INT32, fieldData.getElement("PX_COUNT").datatype());
        assertEquals(0.0, fieldData.getElement("PX_ZERO").getValueAsFloat64());
        assertTrue(Double.isNaN(fieldData.getElement("PX_NAN").getValueAsFloat64()));
        assertTrue(fieldData.getElement("PX_NULL").isNull());
        assertEquals(Schema.Datatype.FLOAT64, fieldData.getElement("PX_NULL").datatype());
        Element dividends = fieldData.getElement("DVD_HIST");
        assertEquals(1.1, dividends.getValueAsElement(0).getElement("Dividend Amount").getValueAsFloat64());
        assertEquals(2.1, dividends.getValueAsElement(1).getElement("Dividend Amount").getValueAsFloat64());
        Element eids = fieldData.getElement("EIDS");
        assertEquals(100, eids.getValueAsInt32(0));
        assertEquals(0, eids.getValueAsInt32(1));

        Element msft = securities.getValueAsElement(1).getElement("fieldData");
        assertEquals(5.1, msft.getElement("PX_LAST").getValueAsFloat64());
        assertEquals(103, msft.getElement("PX_COUNT").getValueAsInt32());

        assertEquals(14005, ibm.getElement("eidData").getValueAsInt32(0));
        assertEquals(0, ibm.getElement("sequenceNumber").getValueAsInt32());
    }

    /**
     * A synthetic value depends on the value it replaces, not on where it sits: two securities with different series
     * get different series, the same value gets the same synthetic value in any message of the recording, and a
     * negative value stays negative.
     */
    @Test
    public void syntheticValues_followTheValues_notTheirPosition() {
        Element first = historicalResponse("IBM US Equity", 0, 150.5, 151.0);
        Element second = historicalResponse("MSFT US Equity", 1, 410.25, 150.5);
        Element third = historicalResponse("SIE GY Equity", 2, -2.75);

        Recording sanitised = Sanitiser.sanitise(recording(event("PARTIAL_RESPONSE", first, second, third)));

        Element ibm = element(sanitised, 0, 0).getElement("securityData").getElement("fieldData");
        Element msft = element(sanitised, 0, 1).getElement("securityData").getElement("fieldData");
        Element sie = element(sanitised, 0, 2).getElement("securityData").getElement("fieldData");
        assertEquals(1.1, ibm.getValueAsElement(0).getElement("PX_LAST").getValueAsFloat64());
        assertEquals(2.1, ibm.getValueAsElement(1).getElement("PX_LAST").getValueAsFloat64());
        assertEquals(3.1, msft.getValueAsElement(0).getElement("PX_LAST").getValueAsFloat64());
        assertEquals(1.1, msft.getValueAsElement(1).getElement("PX_LAST").getValueAsFloat64());
        assertEquals(-4.1, sie.getValueAsElement(0).getElement("PX_LAST").getValueAsFloat64());
        assertEquals(100L, ibm.getValueAsElement(0).getElement("VOLUME").getValueAsInt64());
        assertEquals(101L, ibm.getValueAsElement(1).getElement("VOLUME").getValueAsInt64());
        assertEquals(100L, msft.getValueAsElement(0).getElement("VOLUME").getValueAsInt64());
        assertEquals(1, element(sanitised, 0, 1).getElement("securityData").getElement("sequenceNumber")
                .getValueAsInt32());
    }

    /**
     * A synthetic floating-point value has no exact binary form, so a {@code float} read as a {@code double}, or the
     * other way round, shows in replay as it would on Bloomberg's values.
     */
    @Test
    public void syntheticFloatingPointValues_areNotExactBinaryFractions() {
        Recording sanitised = Sanitiser.sanitise(recording(event("RESPONSE", referenceResponse())));

        Element fieldData = element(sanitised, 0, 0).getElement("securityData").getValueAsElement(0)
                .getElement("fieldData");
        float ratio = fieldData.getElement("PX_RATIO").getValueAsFloat32();
        assertNotEquals(Double.parseDouble(Float.toString(ratio)), (double) ratio);
        double last = fieldData.getElement("PX_LAST").getValueAsFloat64();
        assertNotEquals(last, (double) (float) last);
    }

    @Test
    public void barsTicksAndRealTimeMessages_areContainers() {
        Recording sanitised = Sanitiser.sanitise(recording(event("RESPONSE", barResponse()),
                event("RESPONSE", tickResponse()), event("SUBSCRIPTION_DATA", marketDataEvents())));

        Element barData = element(sanitised, 0, 0).getElement("barData");
        assertEquals(14005, barData.getElement("eidData").getValueAsInt32(0));
        Element bar = barData.getElement("barTickData").getValueAsElement(0);
        assertEquals(STAMP.toString(), bar.getElement("time").getValueAsDatetime().toString());
        assertEquals(1.1, bar.getElement("open").getValueAsFloat64());
        assertEquals(2.1, bar.getElement("high").getValueAsFloat64());
        assertEquals(3.1, bar.getElement("low").getValueAsFloat64());
        assertEquals(4.1, bar.getElement("close").getValueAsFloat64());
        assertEquals(100L, bar.getElement("volume").getValueAsInt64());
        assertEquals(101, bar.getElement("numEvents").getValueAsInt32());
        assertEquals(5.1, bar.getElement("value").getValueAsFloat64());
        Element quietBar = barData.getElement("barTickData").getValueAsElement(1);
        assertEquals(4.1, quietBar.getElement("open").getValueAsFloat64());
        assertEquals(0L, quietBar.getElement("volume").getValueAsInt64());
        assertEquals(0, quietBar.getElement("numEvents").getValueAsInt32());

        Element tickData = element(sanitised, 1, 0).getElement("tickData");
        assertEquals(14005, tickData.getElement("eidData").getValueAsInt32(0));
        Element tick = tickData.getElement("tickData").getValueAsElement(0);
        assertEquals(STAMP.toString(), tick.getElement("time").getValueAsDatetime().toString());
        assertEquals("TRADE", tick.getElement("type").getValueAsString());
        assertEquals(1.1, tick.getElement("value").getValueAsFloat64());
        assertEquals(102, tick.getElement("size").getValueAsInt32());
        assertEquals("R6,IS", tick.getElement("conditionCodes").getValueAsString());
        assertEquals("Q", tick.getElement("exchangeCode").getValueAsString());
        Element bid = tickData.getElement("tickData").getValueAsElement(1);
        assertEquals(6.1, bid.getElement("value").getValueAsFloat64());
        assertEquals(0, bid.getElement("size").getValueAsInt32());

        Element update = element(sanitised, 2, 0);
        assertEquals("TRADE", update.getElement("MKTDATA_EVENT_TYPE").getValueAsString());
        assertEquals(7.1, update.getElement("LAST_PRICE").getValueAsFloat64());
        assertEquals(103, update.getElement("ASK_SIZE").getValueAsInt32());
        assertEquals(0.0, update.getElement("RT_PX_CHG_PCT_1D").getValueAsFloat64());
        assertTrue(update.getElement("BID").isNull());
        assertFalse(update.getElement("IS_DELAYED_STREAM").getValueAsBool());
        assertEquals("13:05:07.000", update.getElement("TIME").getValueAsString());
    }

    /**
     * The name of the machine that recorded is not Bloomberg's to keep: it goes wherever it sits inside a string,
     * whatever the case, and whether or not the message is a data container. A session names the local bbcomm as
     * {@code bbcomm-<machine>-<number>}.
     */
    @Test
    public void thisMachinesName_goesOutOfEveryString() throws UnknownHostException {
        String machine = InetAddress.getLocalHost().getHostName();
        Element connectionUp = Invented.seq("SessionConnectionUp")
                .with(Invented.string("server", "127.0.0.1:8194"))
                .with(Invented.string("serverId", "bbcomm-" + machine + "-1234567"))
                .with(Invented.string("lowerCase", machine.toLowerCase(Locale.ROOT)))
                .with(Invented.string("encryptionStatus", "Clear"))
                .build();

        Recording sanitised = Sanitiser.sanitise(recording(event("SESSION_STATUS", connectionUp)));

        Element message = element(sanitised, 0, 0);
        assertEquals("bbcomm-MACHINE-SERIAL", message.getElement("serverId").getValueAsString());
        assertEquals("MACHINE", message.getElement("lowerCase").getValueAsString());
        assertEquals("127.0.0.1:8194", message.getElement("server").getValueAsString());
        assertEquals("Clear", message.getElement("encryptionStatus").getValueAsString());
    }

    /**
     * A machine name is replaced where it stands as a word of its own, and only a name long enough not to be a word of
     * Bloomberg's: a machine called {@code ibm} leaves {@code IBM US Equity} alone, and is still taken out of the
     * name blpapi gives the local bbcomm.
     */
    @Test
    public void aMachineName_isReplacedAsAWholeWord_andAShortOneOnlyInTheNameOfBbcomm() {
        Element connectionUp = Invented.seq("SessionConnectionUp")
                .with(Invented.string("serverId", "bbcomm-ibm-1234567"))
                .with(Invented.string("security", "IBM US Equity"))
                .with(Invented.string("seenOn", "seen on desktop-abc123 today"))
                .with(Invented.string("inside", "NOTDESKTOP-ABC1234"))
                .with(Invented.string("longServerId", "bbcomm-DESKTOP-ABC123-17"))
                .build();

        Recording shortName = Sanitiser.sanitise(recording(event("SESSION_STATUS", connectionUp)), List.of("ibm"));
        Recording longName = Sanitiser.sanitise(recording(event("SESSION_STATUS", connectionUp)),
                List.of("DESKTOP-ABC123"));

        assertEquals("bbcomm-MACHINE-SERIAL", element(shortName, 0, 0).getElement("serverId").getValueAsString());
        assertEquals("IBM US Equity", element(shortName, 0, 0).getElement("security").getValueAsString());
        Element message = element(longName, 0, 0);
        assertEquals("seen on MACHINE today", message.getElement("seenOn").getValueAsString());
        assertEquals("NOTDESKTOP-ABC1234", message.getElement("inside").getValueAsString());
        assertEquals("bbcomm-MACHINE-SERIAL", message.getElement("longServerId").getValueAsString());
    }

    /**
     * An exchange's trade id is replaced wherever it sits, by a number of the same length that is the same for the
     * same id throughout the recording, so a test still sees which trades are one and the same.
     */
    @Test
    public void tradeIds_areReplaced_theSameIdAlike() {
        Recording sanitised = Sanitiser.sanitise(recording(
                event("SUBSCRIPTION_DATA", trade("271009")), event("SUBSCRIPTION_DATA", trade("2725733")),
                event("SUBSCRIPTION_DATA", trade("271009"))));

        assertEquals("000001", element(sanitised, 0, 0).getElement("EVT_TRADE_IDENTIFIER_RT").getValueAsString());
        assertEquals("0000002", element(sanitised, 1, 0).getElement("EVT_TRADE_IDENTIFIER_RT").getValueAsString());
        assertEquals("000001", element(sanitised, 2, 0).getElement("EVT_TRADE_IDENTIFIER_RT").getValueAsString());
        assertEquals("000001", element(sanitised, 0, 0).getElement("EVT_TRADE_ORIGINAL_IDENTIFIER_RT")
                .getValueAsString());
    }

    /**
     * Bloomberg's own host and service names are replaced: the publisher a real-time message names, the source of an
     * error, which is a server and often a process number, and the node an error message names. The names blpapi
     * gives its own parts, such as {@code SubscriptionManager}, carry no number and are kept.
     */
    @Test
    public void bloombergsHostAndServiceNames_areReplaced() {
        Element update = Invented.seq("MarketDataEvents")
                .with(Invented.string("RT_API_MACHINE", "apipubx0@md1p-rr-923"))
                .build();
        Element failure = Invented.seq("SubscriptionFailure")
                .with(Invented.seq("reason")
                        .with(Invented.string("source", "bbdbl1"))
                        .with(Invented.integer("errorCode", 2))
                        .with(Invented.string("description", "Unknown/Invalid security [nid:3589] ")))
                .build();
        Element cancelled = Invented.seq("SubscriptionTerminated")
                .with(Invented.seq("reason")
                        .with(Invented.string("source", "SubscriptionManager"))
                        .with(Invented.string("description", "Subscription cancelled")))
                .build();
        Element fieldError = Invented.seq("fieldResponse")
                .with(Invented.arr("fieldData")
                        .add(Invented.seq("fieldData")
                                .with(Invented.string("id", "XXX"))
                                .with(Invented.seq("fieldError")
                                        .with(Invented.string("source", "apiflds@apigsp-rr-485"))
                                        .with(Invented.integer("code", 9))
                                        .with(Invented.string("message", "Unknown Field")))))
                .build();
        Element securityError = Invented.seq("HistoricalDataResponse")
                .with(Invented.seq("securityData")
                        .with(Invented.string("security", "XXX"))
                        .with(Invented.seq("securityError")
                                .with(Invented.string("source", "[nid:35607]:rsfmrsvc4"))
                                .with(Invented.string("message", "Unknown/Invalid Security  [nid:24137]"))))
                .build();

        Recording sanitised = Sanitiser.sanitise(recording(event("SUBSCRIPTION_DATA", update),
                event("SUBSCRIPTION_STATUS", failure), event("SUBSCRIPTION_STATUS", cancelled),
                event("RESPONSE", fieldError), event("RESPONSE", securityError)));

        assertEquals("HOST", element(sanitised, 0, 0).getElement("RT_API_MACHINE").getValueAsString());
        Element reason = element(sanitised, 1, 0).getElement("reason");
        assertEquals("SERVICE", reason.getElement("source").getValueAsString());
        assertEquals("Unknown/Invalid security [nid:NODE] ", reason.getElement("description").getValueAsString());
        assertEquals("SubscriptionManager", element(sanitised, 2, 0).getElement("reason").getElement("source")
                .getValueAsString());
        assertEquals("SERVICE", element(sanitised, 3, 0).getElement("fieldData").getValueAsElement(0)
                .getElement("fieldError").getElement("source").getValueAsString());
        Element error = element(sanitised, 4, 0).getElement("securityData").getElement("securityError");
        assertEquals("SERVICE", error.getElement("source").getValueAsString());
        assertEquals("Unknown/Invalid Security  [nid:NODE]", error.getElement("message").getValueAsString());
    }

    /**
     * A Server API host is known to Bloomberg by an id of two numbers, which a session names as its {@code serverId}
     * and an error message as {@code asid} and {@code asidSerial}, and the service an error names, {@code service ID},
     * carries a number too: they are replaced wherever they sit. The id blpapi gives
     * the local bbcomm is a machine name and a number, and only the machine name goes.
     */
    @Test
    public void aServerApiHostsId_isReplaced() {
        Element connectionUp = Invented.seq("SessionConnectionUp")
                .with(Invented.string("server", "MACHINE:8194"))
                .with(Invented.string("serverId", "12345-678901"))
                .build();
        Element streamsActivated = Invented.seq("SubscriptionStreamsActivated")
                .with(Invented.seq("endpoint")
                        .with(Invented.string("address", "MACHINE:8194"))
                        .with(Invented.string("serverId", "12345-678901")))
                .build();
        Element refused = Invented.seq("ReferenceDataResponse")
                .with(Invented.seq("responseError")
                        .with(Invented.integer("code", 28))
                        .with(Invented.string("message", "Failed to load parmcm asid 12345 asidSerial 678901 uuid 0 "
                                + "app 0: Server mode not allowed (service ID 123456)")))
                .build();
        Element desktop = Invented.seq("SessionConnectionUp")
                .with(Invented.string("serverId", "bbcomm-MACHINE-1234567"))
                .build();

        Recording sanitised = Sanitiser.sanitise(recording(event("SESSION_STATUS", connectionUp),
                event("SUBSCRIPTION_STATUS", streamsActivated), event("RESPONSE", refused),
                event("SESSION_STATUS", desktop)));

        assertEquals("SERVER", element(sanitised, 0, 0).getElement("serverId").getValueAsString());
        assertEquals("SERVER", element(sanitised, 1, 0).getElement("endpoint").getElement("serverId")
                .getValueAsString());
        assertEquals("Failed to load parmcm asid SERVER asidSerial SERVER uuid 0 app 0: Server mode not allowed"
                        + " (service ID SERVICE)",
                element(sanitised, 2, 0).getElement("responseError").getElement("message").getValueAsString());
        assertEquals("bbcomm-MACHINE-SERIAL", element(sanitised, 3, 0).getElement("serverId").getValueAsString());
        assertEquals(sanitised.events(), Sanitiser.scrubbed(sanitised).events());
    }

    /**
     * A user's entitlement ids are the user's data subscriptions: a few are kept, so that the answer keeps its shape,
     * each replaced by a stand-in, and the check of a committed recording finds real ones.
     */
    @Test
    public void aUsersEntitlements_areCutToAFewStandIns() {
        Element many = Invented.seq("UserEntitlementsResponse")
                .with("eids", Invented.arr("eids").add(Invented.integer("eids", 5))
                        .add(Invented.integer("eids", 7)).add(Invented.integer("eids", 11))
                        .add(Invented.integer("eids", 13)).add(Invented.integer("eids", 17)).build())
                .build();
        Element two = Invented.seq("UserEntitlementsResponse")
                .with("eids", Invented.arr("eids").add(Invented.integer("eids", 5))
                        .add(Invented.integer("eids", 11)).build())
                .build();
        Recording raw = recording(event("RESPONSE", many), event("RESPONSE", two));

        Recording sanitised = Sanitiser.sanitise(raw);

        Element eids = element(sanitised, 0, 0).getElement("eids");
        assertEquals(Schema.Datatype.INT32, eids.datatype());
        assertEquals(Sanitiser.ENTITLEMENTS_KEPT, eids.numValues());
        for (int i = 0; i < eids.numValues(); i++) assertEquals(i + 1, eids.getValueAsInt32(i));
        Element fewer = element(sanitised, 1, 0).getElement("eids");
        assertEquals(2, fewer.numValues());
        assertEquals(1, fewer.getValueAsInt32(0));
        assertEquals(2, fewer.getValueAsInt32(1));
        assertNotEquals(raw.events(), Sanitiser.scrubbed(raw).events());
        assertEquals(sanitised.events(), Sanitiser.scrubbed(sanitised).events());
    }

    /**
     * A field-service error sits in the {@code fieldData} of a field response, and its code is Bloomberg's error code,
     * not data: it is kept as every other error code is.
     */
    @Test
    public void theCodeOfAFieldServiceError_isKept() {
        Element response = Invented.seq("fieldResponse")
                .with(Invented.arr("fieldData")
                        .add(Invented.seq("fieldData")
                                .with(Invented.string("id", "XXX"))
                                .with(Invented.seq("fieldError")
                                        .with(Invented.string("category", "BAD_FLD"))
                                        .with(Invented.integer("code", 9))
                                        .with(Invented.string("message", "Unknown Field")))))
                .build();

        Recording sanitised = Sanitiser.sanitise(recording(event("RESPONSE", response)));

        assertEquals(9, element(sanitised, 0, 0).getElement("fieldData").getValueAsElement(0)
                .getElement("fieldError").getElement("code").getValueAsInt32());
    }

    /**
     * What the owner of the recordings chose to keep, since it is not market data and tests rely on its exact shape:
     * dates, times, condition and exchange codes, and the strikes of listed options.
     */
    @Test
    public void datesTimesConditionAndExchangeCodesAndStrikes_areKept() {
        Element instruments = Invented.seq("InstrumentListResponse")
                .with(Invented.arr("results")
                        .add(Invented.seq("results")
                                .with(Invented.string("security", "IBM US 12/18/26 C280<equity>"))
                                .with(Invented.string("description", "December 26 Calls on IBM US Strike 280.00"))))
                .build();

        Recording sanitised = Sanitiser.sanitise(recording(event("RESPONSE", tickResponse()),
                event("RESPONSE", instruments)));

        Element tick = element(sanitised, 0, 0).getElement("tickData").getElement("tickData").getValueAsElement(0);
        assertEquals(STAMP.toString(), tick.getElement("time").getValueAsDatetime().toString());
        assertEquals("R6,IS", tick.getElement("conditionCodes").getValueAsString());
        assertEquals("Q", tick.getElement("exchangeCode").getValueAsString());
        Element option = element(sanitised, 1, 0).getElement("results").getValueAsElement(0);
        assertEquals("IBM US 12/18/26 C280<equity>", option.getElement("security").getValueAsString());
        assertEquals("December 26 Calls on IBM US Strike 280.00", option.getElement("description").getValueAsString());
    }

    // ---- what is kept ---------------------------------------------------------------------------------------------

    @Test
    public void everyRead_isKept_unlessItIsANumberInsideAContainer() {
        Recording raw = recording(event("RESPONSE", referenceResponse()), event("RESPONSE", barResponse()),
                event("RESPONSE", tickResponse()), event("SUBSCRIPTION_DATA", marketDataEvents()),
                event("SUBSCRIPTION_STATUS", subscriptionFailure()));

        Recording sanitised = Sanitiser.sanitise(raw);

        int replaced = 0;
        for (int i = 0; i < raw.events().size(); i++) {
            Recording.Message message = raw.events().get(i).messages().get(0);
            boolean container = message.messageType().equals("MarketDataEvents");
            replaced += assertSanitisedReads(element(raw, i, 0), element(sanitised, i, 0), container);
        }
        assertEquals(25, replaced);
    }

    @Test
    public void errorCodes_areKept() {
        Recording sanitised = Sanitiser.sanitise(recording(event("RESPONSE", referenceResponse()),
                event("SUBSCRIPTION_STATUS", subscriptionFailure())));

        Element securities = element(sanitised, 0, 0).getElement("securityData");
        Element fieldException = securities.getValueAsElement(0).getElement("fieldExceptions").getValueAsElement(0);
        assertEquals("XXX", fieldException.getElement("fieldId").getValueAsString());
        assertEquals(9, fieldException.getElement("errorInfo").getElement("code").getValueAsInt32());
        assertEquals(15, securities.getValueAsElement(2).getElement("securityError").getElement("code")
                .getValueAsInt32());
        assertEquals(2, element(sanitised, 1, 0).getElement("reason").getElement("errorCode").getValueAsInt32());
    }

    @Test
    public void header_saysSanitised_andIsOtherwiseKept() {
        Recording raw = new Recording(Recording.Kind.SUBSCRIPTION, null, null, "ESA Index",
                new Recording.Key("ESA Index?fields=LAST_PRICE", "3f9a1c0b7e21aa"), "2026-09-06T10:00:00Z",
                "3.16.1-2", false, Recording.Source.MANUAL, "Provoked by hand",
                List.of(event("SUBSCRIPTION_DATA", marketDataEvents())));

        Recording sanitised = Sanitiser.sanitise(raw);

        assertTrue(sanitised.sanitised());
        assertEquals(raw.kind(), sanitised.kind());
        assertEquals(raw.operation(), sanitised.operation());
        assertEquals(raw.service(), sanitised.service());
        assertEquals(raw.subscription(), sanitised.subscription());
        assertEquals(raw.key(), sanitised.key());
        assertEquals(raw.recordedAt(), sanitised.recordedAt());
        assertEquals(raw.blpapiVersion(), sanitised.blpapiVersion());
        assertEquals(raw.source(), sanitised.source());
        assertEquals(raw.note(), sanitised.note());
        assertEquals("SUBSCRIPTION_DATA", sanitised.events().get(0).type());
        Recording.Message message = sanitised.events().get(0).messages().get(0);
        assertEquals("MarketDataEvents", message.messageType());
        assertEquals("request", message.correlationSlot());
        assertEquals("ESA Index", message.topic());
    }

    // ---- determinism and idempotence ------------------------------------------------------------------------------

    @Test
    public void sameInput_givesTheSameOutputTwice() {
        Recording raw = recording(event("RESPONSE", referenceResponse()), event("RESPONSE", tickResponse()));

        Recording first = Sanitiser.sanitise(raw);
        Recording second = Sanitiser.sanitise(raw);

        assertEquals(first, second);
        assertEquals(Recordings.toJson(first), Recordings.toJson(second));
        assertNotEquals(Recordings.toJson(raw), Recordings.toJson(first));

        Recorder.write(folder.resolve("raw"), folder.resolve("recorded"), raw, "IBM", KEY_HEX);
        Recording rawReadBack = Recordings.read(Recordings.file(folder.resolve("raw"), raw, "IBM", KEY_HEX));
        assertEquals(Recordings.toJson(first), Recordings.toJson(Sanitiser.sanitise(rawReadBack)));
    }

    @Test
    public void sanitisingASanitisedRecording_changesNothing_inMemoryOrOnDisk() throws IOException {
        Recording raw = recording(event("RESPONSE", referenceResponse()), event("RESPONSE", barResponse()));
        Recording sanitised = Sanitiser.sanitise(raw);

        assertSame(sanitised, Sanitiser.sanitise(sanitised));
        Recording unflagged = new Recording(sanitised.kind(), sanitised.operation(), sanitised.service(),
                sanitised.subscription(), sanitised.key(), sanitised.recordedAt(), sanitised.blpapiVersion(), false,
                sanitised.source(), sanitised.note(), sanitised.events());
        assertEquals(Recordings.toJson(sanitised), Recordings.toJson(Sanitiser.sanitise(unflagged)));

        Recorder.write(folder.resolve("first-raw"), folder.resolve("first"), raw, "IBM", KEY_HEX);
        Path first = Recordings.file(folder.resolve("first"), sanitised, "IBM", KEY_HEX);
        Recording readBack = Recordings.read(first);
        assertTrue(readBack.sanitised());
        Recorder.write(folder.resolve("second-raw"), folder.resolve("second"), readBack, "IBM", KEY_HEX);
        Path second = Recordings.file(folder.resolve("second"), sanitised, "IBM", KEY_HEX);
        assertArrayEquals(Files.readAllBytes(first), Files.readAllBytes(second));
    }

    // ---- what the sanitiser refuses -------------------------------------------------------------------------------

    @Test
    public void aNumberTheFormatDoesNotHold_failsSayingWhich() {
        Recording.Element text = new Recording.Element("PX_LAST", "FLOAT64", false, false,
                JsonNodeFactory.instance.textNode("150.5"), null, null);
        Recording.Element fieldData = new Recording.Element("fieldData", "SEQUENCE", false, false, null,
                List.of(text), null);
        Recording.Element response = new Recording.Element("ReferenceDataResponse", "SEQUENCE", false, false, null,
                List.of(fieldData), null);
        Recording recording = recording(new Recording.Event("RESPONSE",
                List.of(new Recording.Message("ReferenceDataResponse", null, "request", response))));

        IllegalArgumentException x = assertThrows(IllegalArgumentException.class,
                () -> Sanitiser.sanitise(recording));
        assertEquals("Cannot sanitise PX_LAST: FLOAT64 with value \"150.5\"", x.getMessage());
    }

    // ---- fixtures -------------------------------------------------------------------------------------------------

    /**
     * Three securities: the first with every kind of value a {@code fieldData} can hold and a field exception, the
     * second with two plain values, the third with a security error and no data. Nine numbers inside a container.
     */
    private static Element referenceResponse() {
        return Invented.seq("ReferenceDataResponse")
                .with(Invented.arr("securityData")
                        .add(Invented.securityData("IBM US Equity")
                                .with(Invented.arr("eidData")
                                        .add(Invented.integer("eidData", 14005))
                                        .add(Invented.integer("eidData", 14006)))
                                .with(Invented.integer("sequenceNumber", 0))
                                .with(Invented.arr("fieldExceptions")
                                        .add(Invented.seq("fieldExceptions")
                                                .with(Invented.string("fieldId", "XXX"))
                                                .with(Invented.errorInfo("errorInfo", "BAD_FLD", "INVALID_FIELD", 9,
                                                        "Field not valid"))))
                                .with(Invented.seq("fieldData")
                                        .with(Invented.number("PX_LAST", 150.5))
                                        .with(int64("VOLUME", 5_000_000_000L))
                                        .with(float32("PX_RATIO", 0.1f))
                                        .with(Invented.integer("PX_COUNT", 42))
                                        .with(Invented.number("PX_ZERO", 0.0))
                                        .with(Invented.number("PX_NAN", Double.NaN))
                                        .with(nullValue("PX_NULL", Schema.Datatype.FLOAT64))
                                        .with(Invented.string("NAME", "INTL BUSINESS MACHINES CORP"))
                                        .with(Invented.bool("IS_LISTED", true))
                                        .with(character("MARKET_STATUS", 'T'))
                                        .with(Invented.enumeration("MARKET_SECTOR_DES", "Equity"))
                                        .with(Invented.date("LAST_UPDATE_DT", new Datetime(2017, 1, 3)))
                                        .with(time("LAST_UPDATE_TM", new Datetime(13, 5, 7, 0)))
                                        .with(Invented.arr("DVD_HIST")
                                                .add(dividend(new Datetime(2016, 10, 25), 1.65))
                                                .add(dividend(new Datetime(2016, 7, 26), 1.60)))
                                        .with(array("EIDS", Schema.Datatype.INT32)
                                                .add(int32("EIDS", 7))
                                                .add(int32("EIDS", 0)))))
                        .add(Invented.securityData("MSFT US Equity")
                                .with(Invented.seq("fieldData")
                                        .with(Invented.number("PX_LAST", 410.25))
                                        .with(Invented.integer("PX_COUNT", 9))))
                        .add(Invented.securityData("XXX")
                                .with(array("eidData", Schema.Datatype.INT32))
                                .with(Invented.errorInfo("securityError", "BAD_SEC", "INVALID_SECURITY", 15,
                                        "Unknown/Invalid Security"))))
                .build();
    }

    private static Invented.Seq dividend(Datetime declared, double amount) {
        return Invented.seq("DVD_HIST")
                .with(Invented.date("Declared Date", declared))
                .with(Invented.number("Dividend Amount", amount));
    }

    /**
     * One security with a row per close, each with a date, a price and a volume: two numbers per row.
     */
    private static Element historicalResponse(String security, int sequenceNumber, double... closes) {
        Invented.Arr rows = Invented.arr("fieldData");
        for (int i = 0; i < closes.length; i++) {
            rows.add(Invented.seq("fieldData")
                    .with(Invented.date("date", new Datetime(2017, 1, 3 + i)))
                    .with(Invented.number("PX_LAST", closes[i]))
                    .with(int64("VOLUME", 3_000_000L + i)));
        }
        return Invented.seq("HistoricalDataResponse")
                .with(Invented.securityData(security)
                        .with(Invented.arr("eidData"))
                        .with(Invented.integer("sequenceNumber", sequenceNumber))
                        .with(Invented.arr("fieldExceptions"))
                        .with(rows))
                .build();
    }

    /**
     * Two bars, the second with no trades: eleven numbers inside a container, three zeros among the values.
     */
    private static Element barResponse() {
        return Invented.seq("IntradayBarResponse")
                .with(Invented.seq("barData")
                        .with(Invented.arr("eidData").add(Invented.integer("eidData", 14005)))
                        .with(Invented.bool("delayedSecurity", true))
                        .with(Invented.arr("barTickData")
                                .add(bar(100.25, 101.0, 99.5, 100.75, 12345, 67, 1234567.5))
                                .add(bar(100.75, 100.75, 100.75, 100.75, 0, 0, 0.0))))
                .build();
    }

    private static Invented.Seq bar(double open, double high, double low, double close, long volume, int numEvents,
                               double value) {
        return Invented.seq("barTickData")
                .with(Invented.datetime("time", STAMP))
                .with(Invented.number("open", open))
                .with(Invented.number("high", high))
                .with(Invented.number("low", low))
                .with(Invented.number("close", close))
                .with(int64("volume", volume))
                .with(Invented.integer("numEvents", numEvents))
                .with(Invented.number("value", value));
    }

    /**
     * A trade and a bid in the array of rows, inside the {@code tickData} sequence that is the response body and
     * keeps its {@code eidData}: three numbers inside a container, one zero among the values.
     */
    private static Element tickResponse() {
        return Invented.seq("IntradayTickResponse")
                .with(Invented.seq("tickData")
                        .with(Invented.arr("eidData").add(Invented.integer("eidData", 14005)))
                        .with(Invented.arr("tickData")
                                .add(Invented.seq("tickData")
                                        .with(Invented.datetime("time", STAMP))
                                        .with(Invented.enumeration("type", "TRADE"))
                                        .with(Invented.number("value", 100.25))
                                        .with(Invented.integer("size", 200))
                                        .with(Invented.string("conditionCodes", "R6,IS"))
                                        .with(Invented.string("exchangeCode", "Q")))
                                .add(Invented.seq("tickData")
                                        .with(Invented.datetime("time", STAMP))
                                        .with(Invented.enumeration("type", "BID"))
                                        .with(Invented.number("value", 100.0))
                                        .with(Invented.integer("size", 0)))))
                .build();
    }

    /**
     * A real-time update, its fields at the top level: two numbers inside a container.
     */
    private static Element marketDataEvents() {
        return Invented.seq("MarketDataEvents")
                .with(Invented.string("MKTDATA_EVENT_TYPE", "TRADE"))
                .with(Invented.string("MKTDATA_EVENT_SUBTYPE", "NEW"))
                .with(Invented.number("LAST_PRICE", 4500.25))
                .with(Invented.integer("ASK_SIZE", 12))
                .with(Invented.number("RT_PX_CHG_PCT_1D", 0.0))
                .with(nullValue("BID", Schema.Datatype.FLOAT64))
                .with(Invented.bool("IS_DELAYED_STREAM", false))
                .with(time("TIME", new Datetime(13, 5, 7, 0)))
                .with(Invented.date("EVT_TRADE_DATE_RT", new Datetime(2017, 1, 3)))
                .build();
    }

    /**
     * A real-time trade naming the exchange's id for it, and the id of the trade it corrects.
     */
    private static Element trade(String tradeId) {
        return Invented.seq("MarketDataEvents")
                .with(Invented.string("MKTDATA_EVENT_TYPE", "TRADE"))
                .with(Invented.string("EVT_TRADE_IDENTIFIER_RT", tradeId))
                .with(Invented.string("EVT_TRADE_ORIGINAL_IDENTIFIER_RT", "271009"))
                .build();
    }

    /**
     * A status message with an error code and no container. Its source is one blpapi names, which is kept.
     */
    private static Element subscriptionFailure() {
        return Invented.seq("SubscriptionFailure")
                .with(Invented.seq("reason")
                        .with(Invented.string("source", "SubscriptionManager"))
                        .with(Invented.integer("errorCode", 2))
                        .with(Invented.string("category", "BAD_SEC"))
                        .with(Invented.string("description", "Invalid security, rcode = -1"))
                        .with(Invented.string("subcategory", "INVALID_SECURITY")))
                .build();
    }

    // ---- helpers --------------------------------------------------------------------------------------------------

    private static Recording.Event event(String type, Element... elements) {
        List<Recording.Message> messages = new ArrayList<>();
        for (Element element : elements) {
            String topic = element.name().toString().equals("MarketDataEvents") ? "ESA Index" : "";
            messages.add(new Recording.Message(element.name().toString(), topic.isEmpty() ? null : topic, "request",
                    Recordings.of(element)));
        }
        return new Recording.Event(type, messages);
    }

    private static Recording recording(Recording.Event... events) {
        return new Recording(Recording.Kind.REQUEST, "ReferenceDataRequest", "//blp/refdata", null, null,
                "2026-09-06T10:00:00Z", "3.16.1-2", false, Recording.Source.AUTOMATIC, null, List.of(events));
    }

    private static Element element(Recording recording, int event, int message) {
        return Recordings.element(recording.events().get(event).messages().get(message).element());
    }

    /**
     * Every read the library makes of an element, on the raw tree against the sanitised tree: a number inside a
     * container differs unless it is zero or not finite, everything else is equal. Answers how many values were
     * replaced.
     */
    private static int assertSanitisedReads(Element raw, Element sanitised, boolean insideContainer) {
        String where = raw.name().toString();
        boolean inside = insideContainer || where.equals("fieldData") || (raw.isArray() && ROW_ARRAYS.contains(where));
        assertEquals(raw.name(), sanitised.name());
        assertEquals(raw.datatype(), sanitised.datatype(), where);
        assertEquals(raw.isArray(), sanitised.isArray(), where);
        assertEquals(raw.isNull(), sanitised.isNull(), where);
        assertEquals(raw.numValues(), sanitised.numValues(), where);
        assertEquals(raw.numElements(), sanitised.numElements(), where);
        int replaced = 0;
        for (int i = 0; i < raw.numElements(); i++) {
            replaced += assertSanitisedReads(raw.getElement(i), sanitised.getElement(i), inside);
        }
        if (raw.isArray() && raw.datatype() == Schema.Datatype.SEQUENCE) {
            for (int i = 0; i < raw.numValues(); i++) {
                replaced += assertSanitisedReads(raw.getValueAsElement(i), sanitised.getValueAsElement(i), inside);
            }
        } else if (raw.datatype() != Schema.Datatype.SEQUENCE) {
            for (int i = 0; i < raw.numValues(); i++) {
                if (assertSanitisedValue(raw, sanitised, i, inside)) replaced++;
            }
        }
        return replaced;
    }

    /**
     * Answers whether the value was replaced.
     */
    private static boolean assertSanitisedValue(Element raw, Element sanitised, int i, boolean inside) {
        String where = raw.name() + "[" + i + "]";
        Schema.Datatype datatype = raw.datatype();
        boolean number = datatype == Schema.Datatype.INT32 || datatype == Schema.Datatype.INT64
                || datatype == Schema.Datatype.FLOAT32 || datatype == Schema.Datatype.FLOAT64;
        boolean shape = number && (raw.getValueAsFloat64(i) == 0.0 || !Double.isFinite(raw.getValueAsFloat64(i)));
        if (!number || !inside || shape) {
            assertEquals(raw.getValueAsString(i), sanitised.getValueAsString(i), where);
            if (datatype == Schema.Datatype.DATE || datatype == Schema.Datatype.TIME
                    || datatype == Schema.Datatype.DATETIME) {
                assertEquals(raw.getValueAsDatetime(i).parts(), sanitised.getValueAsDatetime(i).parts(), where);
            }
            return false;
        }
        assertNotEquals(raw.getValueAsFloat64(i), sanitised.getValueAsFloat64(i), where);
        return true;
    }
}

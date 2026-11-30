package com.assylias.jbloomberg.api.impl;

import com.bloomberglp.blpapi.AuthOptions;
import com.bloomberglp.blpapi.CorrelationID;
import com.bloomberglp.blpapi.Event;
import com.bloomberglp.blpapi.EventHandler;
import com.bloomberglp.blpapi.EventQueue;
import com.bloomberglp.blpapi.Identity;
import com.bloomberglp.blpapi.Request;
import com.bloomberglp.blpapi.RequestTemplate;
import com.bloomberglp.blpapi.Service;
import com.bloomberglp.blpapi.Session;
import com.bloomberglp.blpapi.SubscriptionIterator;
import com.bloomberglp.blpapi.SubscriptionList;
import com.bloomberglp.blpapi.UserHandle;
import org.jspecify.annotations.Nullable;

import java.io.IOException;
import java.util.List;

/**
 * The Bloomberg session a double puts where the terminal would be.
 * <p>
 * Everything the library asks of a session is answered by the {@link Terminal} behind this one, which decides what
 * arrives and when; every other method of blpapi's session throws {@link UnsupportedOperationException} naming
 * itself, so a call the double was never built to answer fails loudly instead of reaching the real implementation.
 * The class it extends is only ever constructed, never started, so nothing here talks to Bloomberg.
 */
class RecordedSession extends Session {

    /**
     * What a double decides. One method per call the library makes on a Bloomberg session; the overloads it never
     * makes are not here, since the session refuses them.
     */
    interface Terminal {

        /**
         * Starts the session: whatever session status events the double delivers for a start arrive here, on the
         * handler the session was built with.
         */
        void startAsync() throws IOException;

        void stop() throws InterruptedException;

        /**
         * Opens a service: whether it opened arrives on the session's handler, as a service status under the
         * correlation id.
         */
        void openServiceAsync(String uri, CorrelationID correlationId) throws IOException;

        Service service(String uri);

        /**
         * Sends a request and answers the correlation id it was sent under. Whatever answers it is queued on the
         * request's own queue, which is where the caller pulls it from.
         *
         * @param identity the identity the request is sent as, or null for the session's own
         */
        CorrelationID sendRequest(Request request, @Nullable Identity identity, EventQueue queue,
                                  CorrelationID correlationId) throws IOException;

        /**
         * @param identity the identity the subscriptions belong to, or null for the session's own
         */
        void subscribe(SubscriptionList subscriptions, @Nullable Identity identity) throws IOException;

        void resubscribe(SubscriptionList subscriptions) throws IOException;

        void unsubscribe(SubscriptionList subscriptions) throws IOException;

        /**
         * Stops a request the caller has finished with.
         */
        void cancel(CorrelationID correlationId);

        /**
         * An identity to be authorised through an authorisation request, the Server API flow.
         */
        Identity createIdentity();

        /**
         * Asks for an identity to be authorised; the outcome arrives on the session's handler.
         */
        void generateAuthorizedIdentity(AuthOptions options, CorrelationID correlationId);

        /**
         * The identity of an authorisation that succeeded.
         */
        Identity authorizedIdentity(CorrelationID correlationId);

        /**
         * @param queue the queue the request's events go to, or null for the session's handler
         */
        CorrelationID sendAuthorizationRequest(Request request, Identity identity, @Nullable EventQueue queue,
                                               CorrelationID correlationId) throws IOException;
    }

    private final Terminal terminal;

    RecordedSession(Terminal terminal) {
        this.terminal = terminal;
    }

    // ---- what the library calls -----------------------------------------------------------------------------------

    @Override
    public void startAsync() throws IOException {
        terminal.startAsync();
    }

    @Override
    public void stop() throws InterruptedException {
        terminal.stop();
    }

    @Override
    public void openServiceAsync(String uri, CorrelationID correlationId) throws IOException {
        terminal.openServiceAsync(uri, correlationId);
    }

    @Override
    public Service getService(String uri) {
        return terminal.service(uri);
    }

    @Override
    public CorrelationID sendRequest(Request request, EventQueue queue, CorrelationID correlationId)
            throws IOException {
        return terminal.sendRequest(request, null, queue, correlationId);
    }

    @Override
    public CorrelationID sendRequest(Request request, Identity identity, EventQueue queue, CorrelationID correlationId)
            throws IOException {
        return terminal.sendRequest(request, identity, queue, correlationId);
    }

    @Override
    public void subscribe(SubscriptionList subscriptions, Identity identity) throws IOException {
        terminal.subscribe(subscriptions, identity);
    }

    @Override
    public void resubscribe(SubscriptionList subscriptions) throws IOException {
        terminal.resubscribe(subscriptions);
    }

    @Override
    public void unsubscribe(SubscriptionList subscriptions) throws IOException {
        terminal.unsubscribe(subscriptions);
    }

    @Override
    public void cancel(CorrelationID correlationId) {
        terminal.cancel(correlationId);
    }

    @Override
    public Identity createIdentity() {
        return terminal.createIdentity();
    }

    @Override
    public void generateAuthorizedIdentity(AuthOptions options, CorrelationID correlationId) {
        terminal.generateAuthorizedIdentity(options, correlationId);
    }

    @Override
    public Identity getAuthorizedIdentity(CorrelationID correlationId) {
        return terminal.authorizedIdentity(correlationId);
    }

    @Override
    public CorrelationID sendAuthorizationRequest(Request request, Identity identity, EventQueue queue,
                                                  CorrelationID correlationId) throws IOException {
        return terminal.sendAuthorizationRequest(request, identity, queue, correlationId);
    }

    @Override
    public CorrelationID sendAuthorizationRequest(Request request, Identity identity, CorrelationID correlationId)
            throws IOException {
        return terminal.sendAuthorizationRequest(request, identity, null, correlationId);
    }

    // ---- everything the library does not call ---------------------------------------------------------------------

    private static UnsupportedOperationException unsupported(String method) {
        return new UnsupportedOperationException("RecordedSession does not implement " + method);
    }

    @Override public boolean start() { throw unsupported("start()"); }
    @Override public void stop(StopOption option) { throw unsupported("stop(StopOption)"); }
    @Override public Event nextEvent() { throw unsupported("nextEvent()"); }
    @Override public Event nextEvent(long timeoutMillis) { throw unsupported("nextEvent(long)"); }
    @Override public Event tryNextEvent() { throw unsupported("tryNextEvent()"); }
    @Override public CorrelationID openServiceAsync(String uri) { throw unsupported("openServiceAsync(String)"); }
    @Override public boolean openService(String uri) { throw unsupported("openService(String)"); }
    @Override public void setEventHandler(EventHandler handler, Event.EventType type) { throw unsupported("setEventHandler(EventHandler, Event.EventType)"); }
    @Override public SubscriptionIterator subscriptionIterator() { throw unsupported("subscriptionIterator()"); }
    @Override public int subscriptionStatus(CorrelationID correlationId) { throw unsupported("subscriptionStatus(CorrelationID)"); }
    @Override public String subscriptionString(CorrelationID correlationId) { throw unsupported("subscriptionString(CorrelationID)"); }
    @Override public Identity getSessionIdentity() { throw unsupported("getSessionIdentity()"); }
    @Deprecated @Override public UserHandle createUserHandle() { throw unsupported("createUserHandle()"); }

    @Override public CorrelationID sendRequest(RequestTemplate template, CorrelationID correlationId) { throw unsupported("sendRequest(RequestTemplate, CorrelationID)"); }
    @Override public CorrelationID sendRequest(RequestTemplate template) { throw unsupported("sendRequest(RequestTemplate)"); }
    @Override public RequestTemplate createSnapshotRequestTemplate(String subscriptionString, CorrelationID correlationId, Identity identity) { throw unsupported("createSnapshotRequestTemplate(String, CorrelationID, Identity)"); }
    @Override public RequestTemplate createSnapshotRequestTemplate(String subscriptionString, CorrelationID correlationId) { throw unsupported("createSnapshotRequestTemplate(String, CorrelationID)"); }
    @Override public CorrelationID sendRequest(Request request, CorrelationID correlationId) { throw unsupported("sendRequest(Request, CorrelationID)"); }
    @Override public CorrelationID sendRequest(Request request, CorrelationID correlationId, String requestLabel) { throw unsupported("sendRequest(Request, CorrelationID, String)"); }
    @Override public CorrelationID sendRequest(Request request, Identity identity, CorrelationID correlationId) { throw unsupported("sendRequest(Request, Identity, CorrelationID)"); }
    @Override public CorrelationID sendRequest(Request request, Identity identity, CorrelationID correlationId, String requestLabel) { throw unsupported("sendRequest(Request, Identity, CorrelationID, String)"); }
    @Override public CorrelationID sendRequest(Request request, EventQueue queue, CorrelationID correlationId, String requestLabel) { throw unsupported("sendRequest(Request, EventQueue, CorrelationID, String)"); }
    @Override public CorrelationID sendRequest(Request request, Identity identity, EventQueue queue, CorrelationID correlationId, String requestLabel) { throw unsupported("sendRequest(Request, Identity, EventQueue, CorrelationID, String)"); }
    @Deprecated @Override public CorrelationID sendRequest(Request request, UserHandle user, CorrelationID correlationId) { throw unsupported("sendRequest(Request, UserHandle, CorrelationID)"); }
    @Deprecated @Override public CorrelationID sendRequest(Request request, UserHandle user, CorrelationID correlationId, String requestLabel) { throw unsupported("sendRequest(Request, UserHandle, CorrelationID, String)"); }
    @Deprecated @Override public CorrelationID sendRequest(Request request, UserHandle user, EventQueue queue, CorrelationID correlationId) { throw unsupported("sendRequest(Request, UserHandle, EventQueue, CorrelationID)"); }
    @Deprecated @Override public CorrelationID sendRequest(Request request, UserHandle user, EventQueue queue, CorrelationID correlationId, String requestLabel) { throw unsupported("sendRequest(Request, UserHandle, EventQueue, CorrelationID, String)"); }

    @Override public void subscribe(SubscriptionList subscriptions) { throw unsupported("subscribe(SubscriptionList)"); }
    @Override public void subscribe(SubscriptionList subscriptions, String requestLabel) { throw unsupported("subscribe(SubscriptionList, String)"); }
    @Override public void subscribe(SubscriptionList subscriptions, Identity identity, String requestLabel) { throw unsupported("subscribe(SubscriptionList, Identity, String)"); }
    @Deprecated @Override public void subscribe(SubscriptionList subscriptions, UserHandle user) { throw unsupported("subscribe(SubscriptionList, UserHandle)"); }
    @Deprecated @Override public void subscribe(SubscriptionList subscriptions, UserHandle user, String requestLabel) { throw unsupported("subscribe(SubscriptionList, UserHandle, String)"); }
    @Override public void resubscribe(SubscriptionList subscriptions, int resubscriptionId) { throw unsupported("resubscribe(SubscriptionList, int)"); }
    @Override public void resubscribe(SubscriptionList subscriptions, String requestLabel) { throw unsupported("resubscribe(SubscriptionList, String)"); }
    @Override public void resubscribe(SubscriptionList subscriptions, int resubscriptionId, String requestLabel) { throw unsupported("resubscribe(SubscriptionList, int, String)"); }
    @Override public void unsubscribe(SubscriptionList subscriptions, String requestLabel) { throw unsupported("unsubscribe(SubscriptionList, String)"); }
    @Deprecated @Override public void unsubscribe(CorrelationID correlationId) { throw unsupported("unsubscribe(CorrelationID)"); }

    @Override public void cancel(CorrelationID correlationId, String requestLabel) { throw unsupported("cancel(CorrelationID, String)"); }
    @Override public void cancel(List<CorrelationID> correlationIds) { throw unsupported("cancel(List<CorrelationID>)"); }
    @Override public void cancel(List<CorrelationID> correlationIds, String requestLabel) { throw unsupported("cancel(List<CorrelationID>, String)"); }
    @Override public CorrelationID generateAuthorizedIdentity(AuthOptions options) { throw unsupported("generateAuthorizedIdentity(AuthOptions)"); }
    @Override public CorrelationID generateToken() { throw unsupported("generateToken()"); }
    @Override public CorrelationID generateToken(CorrelationID correlationId) { throw unsupported("generateToken(CorrelationID)"); }
    @Override public CorrelationID generateToken(CorrelationID correlationId, EventQueue queue) { throw unsupported("generateToken(CorrelationID, EventQueue)"); }
    @Override public CorrelationID generateToken(String userId, String ipAddress, CorrelationID correlationId, EventQueue queue) { throw unsupported("generateToken(String, String, CorrelationID, EventQueue)"); }
    @Override public CorrelationID sendAuthorizationRequest(Request request, Identity identity, CorrelationID correlationId, String requestLabel) { throw unsupported("sendAuthorizationRequest(Request, Identity, CorrelationID, String)"); }
    @Override public CorrelationID sendAuthorizationRequest(Request request, Identity identity, EventQueue queue, CorrelationID correlationId, String requestLabel) { throw unsupported("sendAuthorizationRequest(Request, Identity, EventQueue, CorrelationID, String)"); }
    @Deprecated @Override public CorrelationID sendAuthorizationRequest(Request request, UserHandle user, CorrelationID correlationId) { throw unsupported("sendAuthorizationRequest(Request, UserHandle, CorrelationID)"); }
    @Deprecated @Override public CorrelationID sendAuthorizationRequest(Request request, UserHandle user, CorrelationID correlationId, String requestLabel) { throw unsupported("sendAuthorizationRequest(Request, UserHandle, CorrelationID, String)"); }
    @Deprecated @Override public CorrelationID sendAuthorizationRequest(Request request, UserHandle user, EventQueue queue, CorrelationID correlationId) { throw unsupported("sendAuthorizationRequest(Request, UserHandle, EventQueue, CorrelationID)"); }
    @Deprecated @Override public CorrelationID sendAuthorizationRequest(Request request, UserHandle user, EventQueue queue, CorrelationID correlationId, String requestLabel) { throw unsupported("sendAuthorizationRequest(Request, UserHandle, EventQueue, CorrelationID, String)"); }
}

package com.assylias.jbloomberg.api.impl;

import com.bloomberglp.blpapi.Element;
import com.bloomberglp.blpapi.Identity;
import com.bloomberglp.blpapi.Service;

import java.util.List;

/**
 * An authorised identity the double hands back. The library only ever holds one and gives it back to the session, so
 * there is nothing to answer here: every question blpapi allows about an identity is one a desktop terminal never
 * answers, and each throws {@link UnsupportedOperationException} naming itself.
 */
final class RecordedIdentity implements Identity {

    private final String name;

    RecordedIdentity(String name) {
        this.name = name;
    }

    @Override
    public String toString() {
        return name;
    }

    private UnsupportedOperationException unsupported(String method) {
        return new UnsupportedOperationException("RecordedIdentity does not implement " + method + "; identity: "
                + name);
    }

    @Override public boolean isAuthorized(Service service) { throw unsupported("isAuthorized(Service)"); }
    @Override public boolean hasEntitlements(int[] eids, Service service) { throw unsupported("hasEntitlements(int[], Service)"); }
    @Override public boolean hasEntitlements(int[] eids, Service service, List<Integer> failed) { throw unsupported("hasEntitlements(int[], Service, List)"); }
    @Override public boolean hasEntitlements(Element eids, Service service) { throw unsupported("hasEntitlements(Element, Service)"); }
    @Override public boolean hasEntitlements(Element eids, Service service, List<Integer> failed) { throw unsupported("hasEntitlements(Element, Service, List)"); }
    @Override public SeatType seatType() { throw unsupported("seatType()"); }
}

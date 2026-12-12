package com.assylias.jbloomberg.api.impl;

/**
 * The Bloomberg services this library opens. Callers never name one: the session picks it from the query.
 */
enum ServiceUri {

    REFERENCE_DATA("//blp/refdata"),
    MARKET_DATA("//blp/mktdata"),
    FIELD_INFORMATION("//blp/apiflds"),
    AUTHORIZATION("//blp/apiauth");

    private final String uri;

    ServiceUri(String uri) {
        this.uri = uri;
    }

    public String uri() {
        return uri;
    }

    @Override
    public String toString() {
        return uri;
    }
}

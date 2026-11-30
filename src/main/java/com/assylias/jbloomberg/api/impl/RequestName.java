package com.assylias.jbloomberg.api.impl;

/**
 * The request names of the services in {@link ServiceUri}.
 */
enum RequestName {

    REFERENCE_DATA("ReferenceDataRequest", ServiceUri.REFERENCE_DATA),
    HISTORICAL_DATA("HistoricalDataRequest", ServiceUri.REFERENCE_DATA),
    INTRADAY_BAR("IntradayBarRequest", ServiceUri.REFERENCE_DATA),
    INTRADAY_TICK("IntradayTickRequest", ServiceUri.REFERENCE_DATA),
    FIELD_INFO("FieldInfoRequest", ServiceUri.FIELD_INFORMATION),
    FIELD_SEARCH("FieldSearchRequest", ServiceUri.FIELD_INFORMATION),
    USER_ENTITLEMENTS("UserEntitlementsRequest", ServiceUri.AUTHORIZATION);

    private final String name;
    private final ServiceUri service;

    RequestName(String name, ServiceUri service) {
        this.name = name;
        this.service = service;
    }

    public ServiceUri service() {
        return service;
    }

    @Override
    public String toString() {
        return name;
    }
}

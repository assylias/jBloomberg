package com.assylias.jbloomberg.api.impl;

import com.bloomberglp.blpapi.Service;

import java.io.IOException;
import java.io.InputStream;
import java.io.UncheckedIOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Path;
import java.util.List;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;

/**
 * The definitions of Bloomberg's services the test doubles build requests and subscription messages from: extracts
 * of what a terminal publishes, written by the library's {@code SchemaExportTest} and shipped with the test fixtures
 * under {@code schema/}.
 * <p>
 * An extract holds only what the tests use, so a request or a message with an element the extract does not have is
 * refused as Bloomberg would refuse an unknown element. The responses of a request are not here: each recording brings
 * its own, see {@link ResponseSchema}.
 */
final class Schemas {

    /**
     * Where {@code SchemaExportTest} writes the extracts in a checkout.
     */
    static final Path EXTRACTS_SOURCE = Path.of("src", "testFixtures", "resources", "schema");

    /**
     * The services whose extracts are shipped.
     */
    static final List<String> SHIPPED = List.of("//blp/refdata", "//blp/mktdata", "//blp/apiflds", "//blp/apiauth",
            "//blp/instruments");

    private static final Map<String, Service> SERVICES = new ConcurrentHashMap<>();

    private Schemas() {
    }

    /**
     * The extract of a service, e.g. {@code //blp/refdata}, read once.
     *
     * @throws IllegalArgumentException when no extract of that service is shipped
     */
    static Service service(String uri) {
        return SERVICES.computeIfAbsent(uri, Schemas::read);
    }

    /**
     * Whether an extract of that service is shipped.
     */
    static boolean has(String uri) {
        return Schemas.class.getResource(resource(uri)) != null;
    }

    /**
     * The file name of a service's extract: {@code //blp/refdata} is {@code refdata.xml}.
     */
    static String fileName(String uri) {
        return uri.replaceFirst("^//blp/", "").replaceAll("[^A-Za-z0-9]", "_") + ".xml";
    }

    private static String resource(String uri) {
        return "/schema/" + fileName(uri);
    }

    private static Service read(String uri) {
        try (InputStream in = Schemas.class.getResourceAsStream(resource(uri))) {
            if (in == null) {
                throw new IllegalArgumentException("No definition of " + uri + " is shipped with the test fixtures");
            }
            return SchemaXml.deserialise(new String(in.readAllBytes(), StandardCharsets.US_ASCII), uri);
        } catch (IOException e) {
            throw new UncheckedIOException("Cannot read the definition of " + uri, e);
        }
    }
}

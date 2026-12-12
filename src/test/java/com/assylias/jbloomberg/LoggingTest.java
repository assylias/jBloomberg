package com.assylias.jbloomberg;

import org.junit.jupiter.api.Test;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.slf4j.helpers.NOPLogger;

import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;

/**
 * The logging API the library compiles and runs against must be one that a provider of SLF4J 2 binds to, otherwise
 * every line the library logs is lost for a consumer that has such a provider.
 */
public class LoggingTest {

    @Test
    public void theLoggingApiIsTheOneSlf4j2ProvidersBindTo() throws ClassNotFoundException {
        assertNotNull(Class.forName("org.slf4j.spi.SLF4JServiceProvider"));
    }

    @Test
    public void aLoggerOfTheLibraryReachesTheProviderOnTheClasspath() {
        Logger logger = LoggerFactory.getLogger("com.assylias.jbloomberg.Anything");

        assertFalse(logger instanceof NOPLogger, "the logger is the one that drops every line: " + logger.getClass());
    }
}

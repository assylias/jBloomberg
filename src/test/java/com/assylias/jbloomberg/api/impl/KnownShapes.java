package com.assylias.jbloomberg.api.impl;

import java.io.IOException;
import java.io.UncheckedIOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.stream.Stream;

/**
 * What the recordings say Bloomberg sends, for checking a message a test invents: one response definition derived
 * from the responses of every recording together, so that a name, a datatype or a nesting that no recording has is
 * refused. A status message, a {@code MarketDataEvents} message and an authorisation answer are built from
 * Bloomberg's own definitions, which check them already.
 */
final class KnownShapes {

    private static final ResponseSchema RECORDED = ResponseSchema.of("//blp/recorded", recordedResponses());

    private KnownShapes() {
    }

    /**
     * Fails when a response of the event has a shape no recording has.
     */
    static void check(Recording.Event event) {
        for (Recording.Message message : event.messages()) {
            if (!isResponse(message)) continue;
            try {
                Recordings.checkedAgainst(message, RECORDED.definition(message.messageType()));
            } catch (IllegalArgumentException e) {
                throw new AssertionError("No recording has a " + message.messageType() + " of this shape: "
                        + e.getMessage(), e);
            }
        }
    }

    private static boolean isResponse(Recording.Message message) {
        String type = message.messageType();
        return Recordings.adminDefinition(type) == null && Recordings.authorisationDefinition(type) == null
                && !type.equals("MarketDataEvents");
    }

    private static List<Recording.Message> recordedResponses() {
        List<Recording.Message> responses = new ArrayList<>();
        try (Stream<Path> files = Files.walk(Recordings.RECORDED)) {
            for (Path file : files.filter(f -> f.toString().endsWith(".json")).sorted().toList()) {
                for (Recording.Event event : Recordings.read(file).events()) {
                    for (Recording.Message message : event.messages()) {
                        if (isResponse(message)) responses.add(message);
                    }
                }
            }
        } catch (IOException e) {
            throw new UncheckedIOException(e);
        }
        return responses;
    }
}

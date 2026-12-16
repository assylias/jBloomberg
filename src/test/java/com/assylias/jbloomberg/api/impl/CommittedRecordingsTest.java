package com.assylias.jbloomberg.api.impl;

import com.bloomberglp.blpapi.VersionInfo;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.stream.Stream;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * The committed recordings as files: each where its kind says, named after its key, sanitised, free of the strings the
 * sanitiser replaces, and made by the blpapi the library ships. Whether a test looks each of them up is checked at
 * the end of a run of the whole suite, by {@link UnusedRecordings}.
 */
@Tag("unit")
public class CommittedRecordingsTest {

    private static final String SUFFIX = "-[0-9a-f]{12}\\.json";
    private static final int KEY_AND_EXTENSION = "0123456789ab.json".length();

    @Test
    public void everyFileIsARecordingInTheFolderOfItsOperationOrKind() throws IOException {
        List<String> wrong = new ArrayList<>();
        for (Path file : files()) {
            Path relative = Recordings.RECORDED.relativize(file);
            if (relative.getNameCount() != 2 || !relative.getFileName().toString().matches(".+" + SUFFIX)) {
                wrong.add(relative + " is not <folder>/<description>-<twelve hex characters>.json");
                continue;
            }
            Recording recording = Recordings.read(file);
            String folder = recording.kind() == Recording.Kind.REQUEST
                    ? recording.operation()
                    : recording.kind().name().toLowerCase(Locale.ROOT);
            if (!relative.getName(0).toString().equals(folder)) wrong.add(relative + " belongs in " + folder);
        }
        assertEquals(List.of(), wrong);
    }

    /**
     * Jackson wrote the committed recordings, and the reader and the writer of the format were written to replace it:
     * each recording read and written again must give back its bytes, so nothing is lost or changed on the way.
     */
    @Test
    public void everyRecordingWritesBackToItsOwnBytes() throws IOException {
        List<String> wrong = new ArrayList<>();
        for (Path file : files()) {
            String json = Files.readString(file, StandardCharsets.UTF_8);
            if (!RecordingWriter.toJson(RecordingReader.read(json)).equals(json)) {
                wrong.add(Recordings.RECORDED.relativize(file) + " is not written back the same");
            }
        }
        assertEquals(List.of(), wrong);
    }

    /**
     * A recording is found by the twelve characters ending its name, so they must be the start of the hash of its key
     * text, and that hash must be the one its header gives. A recording with no key is named after its description,
     * the name a test asks for it by.
     */
    @Test
    public void everyRecordingIsNamedAfterTheHashOfItsKey() throws IOException {
        List<String> wrong = new ArrayList<>();
        for (Path file : files()) {
            Recording recording = Recordings.read(file);
            String name = file.getFileName().toString();
            String description = name.substring(0, name.length() - KEY_AND_EXTENSION - 1);
            String keyHex = name.substring(description.length() + 1, name.length() - ".json".length());
            Recording.Key key = recording.key();
            if (key == null) {
                if (!keyHex.equals(Recordings.keyHex(Recordings.hash(description)))) {
                    wrong.add(name + " is not named after the hash of " + description);
                }
                continue;
            }
            if (!key.hash().equals(Recordings.hash(key.text()))) wrong.add(name + ": its hash is not that of its text");
            if (!keyHex.equals(Recordings.keyHex(key.hash()))) wrong.add(name + ": its name is not its hash");
            if (recording.kind() == Recording.Kind.REQUEST
                    && !key.text().contains("\nservice: " + recording.service() + "\nidentity: ")) {
                wrong.add(name + ": its key does not name its service and identity");
            }
            if (recording.kind() == Recording.Kind.SUBSCRIPTION && !key.text().equals(recording.subscription())
                    && !key.text().equals(description)) {
                wrong.add(name + ": its key is neither its subscription string nor its description");
            }
        }
        assertEquals(List.of(), wrong);
    }

    @Test
    public void noTwoRecordingsOfAFolderShareAKey() throws IOException {
        Map<String, Path> byKey = new HashMap<>();
        List<String> twice = new ArrayList<>();
        for (Path file : files()) {
            String name = file.getFileName().toString();
            String key = file.getParent().getFileName() + "/" + name.substring(name.length() - KEY_AND_EXTENSION);
            Path other = byKey.putIfAbsent(key, file);
            if (other != null) twice.add(other.getFileName() + " and " + name);
        }
        assertEquals(List.of(), twice);
    }

    @Test
    public void everyRecordingIsSanitised_andHoldsNoTradeIdNorAHostOrServiceName() throws IOException {
        List<String> wrong = new ArrayList<>();
        for (Path file : files()) {
            Recording recording = Recordings.read(file);
            if (!recording.sanitised()) wrong.add(file.getFileName() + " is not sanitised");
            if (!Sanitiser.scrubbed(recording).equals(recording)) {
                wrong.add(file.getFileName() + " holds a trade id, a host or service name, or this machine's name");
            }
        }
        assertEquals(List.of(), wrong);
    }

    /**
     * The suite replays what the blpapi the library ships produces, since blpapi builds the element trees and the
     * texts of its own errors on the client.
     */
    @Test
    public void everyRecordingWasMadeWithTheShippedBlpapi() throws IOException {
        List<String> other = new ArrayList<>();
        for (Path file : files()) {
            String version = Recordings.read(file).blpapiVersion();
            if (!version.equals(VersionInfo.versionIdentifier())) other.add(file.getFileName() + ": " + version);
        }
        assertEquals(List.of(), other, "made with another blpapi than " + VersionInfo.versionIdentifier());
    }

    private static List<Path> files() throws IOException {
        try (Stream<Path> walk = Files.walk(Recordings.RECORDED)) {
            List<Path> files = walk.filter(Files::isRegularFile).sorted().toList();
            assertTrue(files.size() > 50, files.size() + " recordings");
            return files;
        }
    }
}

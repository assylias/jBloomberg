package com.assylias.jbloomberg.api;

import com.assylias.jbloomberg.api.impl.Sessions;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;

import java.io.IOException;
import java.lang.reflect.Modifier;
import java.net.URISyntaxException;
import java.nio.file.FileSystem;
import java.nio.file.FileSystems;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Instant;
import java.util.List;
import java.util.Map;
import java.util.stream.Stream;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

@Tag("unit")
public class PublicApiTest {

    @Test
    public void theImplementationPackageExposesOnlyTheEntryPoint() throws Exception {
        assertEquals(List.of(Sessions.class.getName()), publicTypesOf(Sessions.class.getPackageName()));
    }

    @Test
    public void timedStartsWithTheSecurityAsEverySubscriptionRecordDoes() {
        Instant received = Instant.parse("2026-11-27T14:30:01Z");
        Object timed = new Timed<>("IBM US Equity", received, 42.0);
        if (timed instanceof Timed<?>(String security, Instant receivedAt, Object value)) {
            assertEquals("IBM US Equity", security);
            assertEquals(received, receivedAt);
            assertEquals(42.0, value);
        } else {
            throw new AssertionError(timed);
        }
    }

    private static List<String> publicTypesOf(String packageName) throws IOException, URISyntaxException {
        Path location = Path.of(Sessions.class.getProtectionDomain().getCodeSource().getLocation().toURI());
        if (Files.isDirectory(location)) return publicTypesIn(location.resolve(packageName.replace('.', '/')), packageName);
        try (FileSystem jar = FileSystems.newFileSystem(location, Map.of())) {
            return publicTypesIn(jar.getPath(packageName.replace('.', '/')), packageName);
        }
    }

    private static List<String> publicTypesIn(Path directory, String packageName) throws IOException {
        assertTrue(Files.isDirectory(directory), directory.toString());
        try (Stream<Path> files = Files.list(directory)) {
            return files.map(f -> f.getFileName().toString())
                    .filter(n -> n.endsWith(".class") && !n.contains("$") && !n.equals("package-info.class"))
                    .map(n -> packageName + "." + n.substring(0, n.length() - ".class".length()))
                    .filter(PublicApiTest::isPublic)
                    .sorted()
                    .toList();
        }
    }

    private static boolean isPublic(String className) {
        try {
            return Modifier.isPublic(Class.forName(className, false, PublicApiTest.class.getClassLoader()).getModifiers());
        } catch (ClassNotFoundException e) {
            throw new AssertionError(e);
        }
    }
}

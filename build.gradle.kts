import net.ltgt.gradle.errorprone.CheckSeverity
import net.ltgt.gradle.errorprone.errorprone
import org.gradle.api.tasks.testing.logging.TestExceptionFormat

plugins {
    `java-library`
    `java-test-fixtures`
    jacoco
    id("net.ltgt.errorprone") version "5.2.0"
}

group = "com.assylias"
version = "4.0.0"
description = "A high-level Java wrapper around the Bloomberg Java API (blpapi), for the Desktop API, the Server API and B-PIPE"

java {
    toolchain {
        languageVersion = JavaLanguageVersion.of(21)
    }
    withSourcesJar()
    withJavadocJar()
}

val blpapiVersion = providers.gradleProperty("blpapiVersion").get()

repositories {
    mavenCentral()
    // Bloomberg's redistributable blpapi jar is committed under lib/m2, the jar the build compiles against and
    // gradle/publishing.gradle.kts publishes as com.assylias:blpapi
    exclusiveContent {
        forRepository {
            maven {
                url = uri("lib/m2")
                metadataSources { artifact() }
            }
        }
        filter { includeModule("com.assylias", "blpapi") }
    }
}

dependencies {
    // No blpapi type appears in the public API, so the jar is an implementation (runtime) dependency of consumers.
    implementation("com.assylias:blpapi:$blpapiVersion")
    api("org.jspecify:jspecify:1.0.1")
    implementation("org.slf4j:slf4j-api:2.0.17")

    // The fixtures replay Bloomberg's own types, so blpapi is on their compile classpath as it is on the library's;
    // Jackson reads and writes the recordings and is theirs alone.
    testFixturesImplementation("com.assylias:blpapi:$blpapiVersion")
    testFixturesImplementation("com.fasterxml.jackson.core:jackson-databind:2.21.2")

    testImplementation(platform("org.junit:junit-bom:6.1.3"))
    testImplementation("org.junit.jupiter:junit-jupiter")
    testImplementation("org.mockito:mockito-core:5.23.0")
    // The sanitiser and the tests of the recording format read the JSON tree themselves
    testImplementation("com.fasterxml.jackson.core:jackson-databind:2.21.2")
    // UnusedRecordings listens to the run through the platform's launcher
    testImplementation("org.junit.platform:junit-platform-launcher")
    testRuntimeOnly("org.slf4j:slf4j-simple:2.0.17")

    errorprone("com.google.errorprone:error_prone_core:2.53.0")
    errorprone("com.uber.nullaway:nullaway:0.14.4")
}

tasks.withType<JavaCompile>().configureEach {
    options.encoding = "UTF-8"
    options.release = 21
    options.isDeprecation = true
    options.compilerArgs.addAll(listOf("-Xlint:all", "-Werror"))
}

// Error Prone's default checks run on every source set, and -Werror makes their warnings fail the compilation.
// NullAway holds the main and published test-fixture sources to their @NullMarked promises, the tests are not held to it.
// ReferenceEquality is off: the values compared with == are constants blpapi hands out (datatypes, event types, ...),
// and in the tests deliberate identity assertions.
listOf("compileJava", "compileTestFixturesJava", "compileTestJava").forEach { name ->
    tasks.named<JavaCompile>(name) {
        options.errorprone {
            enabled = true
            check("ReferenceEquality", CheckSeverity.OFF)
            check("NullAway", if (name == "compileTestJava") CheckSeverity.OFF else CheckSeverity.ERROR)
            option("NullAway:OnlyNullMarked", "true")
            option("NullAway:JSpecifyMode", "true")
        }
    }
}

listOf("compileJava", "compileTestFixturesJava").forEach { name ->
    tasks.named<JavaCompile>(name) {
        // Doclint on every comment, private ones included, which -Werror makes fatal: a broken reference or malformed
        // HTML fails the compilation. Missing comments are the javadoc task's concern: only the public API needs them.
        options.compilerArgs.add("-Xdoclint:all,-missing")

        doFirst {
            val version = javaCompiler.get().metadata.jvmVersion
            val parts = version.split('.', '+', '-', '_')
            val major = parts[0].toInt()
            val update = parts.getOrNull(2)?.toIntOrNull() ?: 0
            check(major > 21 || update >= 8) {
                "NullAway's JSpecify mode crashes javac before 21.0.8: the compiler is $version, use a newer JDK 21 or later"
            }
        }
    }
}

tasks.jar {
    manifest {
        attributes("Automatic-Module-Name" to "com.assylias.jbloomberg")
    }
}

tasks.withType<AbstractArchiveTask>().configureEach {
    isPreserveFileTimestamps = false
    isReproducibleFileOrder = true
}

// The documentation covers the public API only, impl packages excluded. Any doclint warning there fails the task: a
// public member without a comment, an undocumented parameter or return value, a broken reference. The build reaches the
// main documentation through javadocJar and the test fixtures' through check.
tasks.withType<Javadoc>().configureEach {
    exclude("com/assylias/jbloomberg/api/impl/**")
    (options as StandardJavadocDocletOptions).apply {
        addBooleanOption("Xdoclint:all", true)
        addBooleanOption("Xwerror", true)
    }
}

tasks.check {
    dependsOn(tasks.named("testFixturesJavadoc"))
}

// Test groups (JUnit tags) can be selected from the command line, e.g. ./gradlew test -Pgroups=requires-bloomberg
// The group intraday (tests that send intraday tick or bar requests to Bloomberg) is left out unless it is named too,
// e.g. -Pgroups=requires-bloomberg,intraday
val includedTestGroups = providers.gradleProperty("groups").map { it.split(',') }
val excludedTestGroups = providers.gradleProperty("excludedGroups").map { it.split(',') }

// Recording mode: ./gradlew test -Precord=missing records the responses that have no recording yet, -Precord=all
// records every response again. Both need a Bloomberg terminal; without the property the suite replays the files.
val recordingMode = providers.gradleProperty("record")

// A run of the whole default suite fails when a committed recording is looked up by no test: UnusedRecordings lists
// them in this file at the end of every run, and only a run that names no test, no group and no recording mode
// checks it, since any other run leaves recordings unused on purpose
val unusedRecordings = layout.buildDirectory.file("recordings-unused.txt")
val testsNamed = gradle.startParameter.taskRequests.any { request -> request.args.any { it.startsWith("--tests") } }

// Where RecordSessionEvents appends the progress of a manual recording run: ./gradlew test -Pprogress=<file>
val progressFile = providers.gradleProperty("progress")

// Whether the session of the outage run reconnects by itself: ./gradlew test -Pautorestart=true|false
val autoRestart = providers.gradleProperty("autorestart")

tasks.test {
    useJUnitPlatform {
        includedTestGroups.orNull?.let { includeTags(*it.toTypedArray()) }
        // A run that does not name its groups needs neither a terminal nor a person: the terminal group and the manual
        // recording runs are selected explicitly, e.g. -Pgroups=requires-bloomberg or -Pgroups=manual
        val defaultExclusions = if (includedTestGroups.orNull == null) listOf("requires-bloomberg", "manual") else listOf()
        val intradayExclusion = if (includedTestGroups.orNull?.contains("intraday") == true) listOf() else listOf("intraday")
        val exclusions = defaultExclusions + intradayExclusion + excludedTestGroups.getOrElse(listOf())
        if (exclusions.isNotEmpty()) excludeTags(*exclusions.toTypedArray())
    }
    // A run that names its groups or records does something a repeat must do again: its effect is outside what Gradle
    // tracks, so such a run is never up to date and never taken from the build cache
    if (includedTestGroups.isPresent || recordingMode.isPresent) {
        outputs.upToDateWhen { false }
        outputs.cacheIf { false }
    }
    // DocumentedExamplesTest reads the Markdown documents and its own source, to check that each Java example of the
    // documents is one that it runs: a change of a document alone must run the tests again
    inputs.files("README.md", "CONTRIBUTING.md", fileTree("docs") { include("**/*.md") },
            "src/test/java/com/assylias/jbloomberg/api/impl/DocumentedExamplesTest.java")
        .withPropertyName("documentedExamples")
        .withPathSensitivity(PathSensitivity.RELATIVE)
    // Mockito is loaded as an agent at launch: attaching it to the running JVM is deprecated and appends to the bootstrap class path
    val mockitoJar = configurations.testRuntimeClasspath.map { cp -> cp.files.single { it.name.startsWith("mockito-core-") } }
    jvmArgumentProviders.add(CommandLineArgumentProvider { listOf("-javaagent:${mockitoJar.get().absolutePath}") })
    // Agents append to the bootstrap class path, which the JVM reports with a warning while class data sharing is on
    jvmArgs("-Xshare:off")
    systemProperty("org.slf4j.simpleLogger.defaultLogLevel", "info")
    systemProperty("org.slf4j.simpleLogger.logFile", "System.out")
    recordingMode.orNull?.let { systemProperty("jbloomberg.record", it) }
    progressFile.orNull?.let { systemProperty("jbloomberg.record.progress", it) }
    autoRestart.orNull?.let { systemProperty("jbloomberg.record.autorestart", it) }
    testLogging {
        events("failed")
        exceptionFormat = TestExceptionFormat.FULL
    }
    // Same class name patterns as Maven Surefire's defaults: helper classes (Mock*, Stub*) and Issue17 are not test classes
    include("**/Test*.class", "**/*Test.class", "**/*Tests.class", "**/*TestCase.class",
            "**/RecordSessionEvents.class")
    finalizedBy(tasks.jacocoTestReport)
    val wholeSuite = !testsNamed && !includedTestGroups.isPresent && !recordingMode.isPresent
    val unused = unusedRecordings
    doFirst { unused.get().asFile.delete() }
    doLast {
        val report = unused.get().asFile
        if (wholeSuite && report.exists() && report.readText().isNotBlank()) {
            throw GradleException("No test looks up these committed recordings; delete them or use them:\n" +
                    report.readText())
        }
    }
}

tasks.jacocoTestReport {
    dependsOn(tasks.test)
    reports {
        xml.required = true
        html.required = true
    }
}

apply(from = "gradle/publishing.gradle.kts")

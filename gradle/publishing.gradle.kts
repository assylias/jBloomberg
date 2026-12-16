// Publication to Maven Central through the Central Portal: each bundle is one deployment, uploaded by hand.
//   ./gradlew bundleForMavenCentral   com.assylias:jbloomberg, in every release
//   ./gradlew bundleBlpapi            com.assylias:blpapi, only in a release that changes blpapiVersion, since Central
//                                     refuses a version it already has; uploaded and published before jbloomberg
// Both refuse artifacts that are not signed. The key is given as -PsigningKey (ASCII-armoured or base64 secret key) or
// -PsigningKeyFile, with -PsigningPassword, or as a GnuPG key ring (signing.keyId, signing.password,
// signing.secretKeyRingFile). Everything is staged in build/staging-deploy, which ./gradlew checkMavenConsumer
// [-Pmaven=<mvn executable>] resolves from to build src/maven-consumer, a Maven project that depends on jbloomberg as
// the README and docs/testing.md tell Maven users to.

import org.gradle.api.publish.PublishingExtension
import org.gradle.api.publish.maven.MavenPom
import org.gradle.api.publish.maven.MavenPublication
import org.gradle.api.publish.maven.tasks.PublishToMavenRepository
import org.gradle.plugins.signing.SigningExtension
import java.security.MessageDigest
import java.util.Base64

apply(plugin = "maven-publish")
apply(plugin = "signing")

val jbloombergVersion = version.toString()
val blpapiVersion = providers.gradleProperty("blpapiVersion").get()
val blpapiDir = layout.projectDirectory.dir("lib/m2/com/assylias/blpapi/$blpapiVersion")
val blpapiLicense = layout.projectDirectory.file("lib/BLPAPI-LICENSE.txt")

// blpapi-3.26.10.1.jar is Bloomberg's Java API jar as Bloomberg's SDK ships it, unmodified; the javadoc jar packs the
// SDK's API documentation; the sources jar holds only Bloomberg's licence and a README, since Bloomberg publishes no
// source. A new blpapi version needs the SHA-256 of its three files here.
val blpapiSha256 = mapOf(
    "blpapi-3.26.10.1.jar" to "0c621173a4cc353ea26a9ae8e652b96f1e282b82b202733e3130021b91c6b80b",
    "blpapi-3.26.10.1-sources.jar" to "26f22d09d83fb1fd6b4842b6603c139983a29cd8bc97f55d0294452f1ea810fd",
    "blpapi-3.26.10.1-javadoc.jar" to "2dc3a57ecdda771868b63063da6fa893ee9555b403f11025bbb3b9906cbbc4f2",
)

val stagingDir = layout.buildDirectory.dir("staging-deploy")
val jbloombergPath = "com/assylias/jbloomberg/$jbloombergVersion"
val blpapiPath = "com/assylias/blpapi/$blpapiVersion"

tasks.withType<Jar>().configureEach {
    metaInf {
        from(layout.projectDirectory.file("LICENSE.md")) { rename { "LICENSE" } }
        from(layout.projectDirectory.file("NOTICE"))
    }
}

// The test fixtures get a sources jar and a javadoc jar of their own, published as variants of the fixtures' capability
// so that an IDE finds FakeBloombergSession's source and documentation as it finds the library's.
val testFixturesJava = project.extensions.getByType<SourceSetContainer>()["testFixtures"].allJava
val testFixturesSourcesJar = tasks.register<Jar>("testFixturesSourcesJar") {
    archiveClassifier = "test-fixtures-sources"
    from(testFixturesJava)
}
val testFixturesJavadocJar = tasks.register<Jar>("testFixturesJavadocJar") {
    archiveClassifier = "test-fixtures-javadoc"
    from(tasks.named<Javadoc>("testFixturesJavadoc"))
}
listOf("testFixturesSourcesElements" to (DocsType.SOURCES to testFixturesSourcesJar),
    "testFixturesJavadocElements" to (DocsType.JAVADOC to testFixturesJavadocJar)).forEach { (name, docs) ->
    val elements = configurations.consumable(name) {
        attributes {
            attribute(Usage.USAGE_ATTRIBUTE, objects.named(Usage.JAVA_RUNTIME))
            attribute(Category.CATEGORY_ATTRIBUTE, objects.named(Category.DOCUMENTATION))
            attribute(Bundling.BUNDLING_ATTRIBUTE, objects.named(Bundling.EXTERNAL))
            attribute(DocsType.DOCS_TYPE_ATTRIBUTE, objects.named(docs.first))
        }
        outgoing.capability("$group:${project.name}-test-fixtures:$jbloombergVersion")
        outgoing.artifact(docs.second)
    }
    (components["java"] as AdhocComponentWithVariants).addVariantsFromConfiguration(elements.get()) {
        mapToMavenScope("runtime")
        mapToOptional()
    }
}

fun MavenPom.jbloombergScm() {
    scm {
        connection = "scm:git:git@github.com:assylias/jBloomberg.git"
        developerConnection = "scm:git:git@github.com:assylias/jBloomberg.git"
        url = "https://github.com/assylias/jBloomberg"
    }
}

configure<PublishingExtension> {
    publications {
        create<MavenPublication>("jbloomberg") {
            from(components["java"])
            suppressPomMetadataWarningsFor("testFixturesApiElements")
            suppressPomMetadataWarningsFor("testFixturesRuntimeElements")
            suppressPomMetadataWarningsFor("testFixturesSourcesElements")
            suppressPomMetadataWarningsFor("testFixturesJavadocElements")
            pom {
                name = "jBloomberg"
                description = project.description
                url = "https://github.com/assylias/jBloomberg"
                licenses {
                    license {
                        name = "The Apache Software License, Version 2.0"
                        url = "https://www.apache.org/licenses/LICENSE-2.0.txt"
                        distribution = "repo"
                    }
                }
                developers {
                    developer {
                        id = "assylias"
                        name = "Yann Le Tallec"
                        email = "yann@assylias.com"
                    }
                }
                jbloombergScm()
            }
        }
        create<MavenPublication>("blpapi") {
            groupId = "com.assylias"
            artifactId = "blpapi"
            version = blpapiVersion
            artifact(blpapiDir.file("blpapi-$blpapiVersion.jar"))
            artifact(blpapiDir.file("blpapi-$blpapiVersion-sources.jar")) {
                classifier = "sources"
            }
            artifact(blpapiDir.file("blpapi-$blpapiVersion-javadoc.jar")) {
                classifier = "javadoc"
            }
            // Published beside the jar so that the POM's licence URL lives exactly as long as the artifact it describes.
            artifact(blpapiLicense) {
                classifier = "license"
                extension = "txt"
            }
            pom {
                name = "Bloomberg Java API (blpapi)"
                description = "Unmodified redistribution of the Bloomberg Java API (blpapi $blpapiVersion) under Bloomberg's license terms"
                url = "https://www.bloomberg.com/professional/support/api-library/"
                licenses {
                    license {
                        name = "Bloomberg BLPAPI License"
                        url = "https://repo1.maven.org/maven2/$blpapiPath/blpapi-$blpapiVersion-license.txt"
                        distribution = "repo"
                        comments = providers.fileContents(blpapiLicense).asText.map { it.replace("\r\n", "\n").trim() }
                    }
                }
                developers {
                    developer {
                        name = "Bloomberg Finance L.P."
                        organization = "Bloomberg Finance L.P."
                        organizationUrl = "https://www.bloomberg.com"
                    }
                }
                jbloombergScm()
            }
        }
    }
    repositories {
        maven {
            name = "staging"
            url = uri(stagingDir)
        }
    }
}

configure<SigningExtension> {
    val signingKeyFile = providers.gradleProperty("signingKeyFile").orNull
    val rawSigningKey = signingKeyFile?.let { file(it).readText() }
        ?: providers.gradleProperty("signingKey").orNull
    val signingKey = rawSigningKey?.trim()?.let { key ->
        if (key.startsWith("-----BEGIN")) key
        else String(Base64.getDecoder().decode(key.replace("\\s".toRegex(), "")))
    }
    val signingPassword = providers.gradleProperty("signingPassword").getOrElse("")
    val signingKeyId = providers.gradleProperty("signing.keyId").orNull
    if (signingKey != null) {
        useInMemoryPgpKeys(signingKeyId, signingKey, signingPassword)
        sign(the<PublishingExtension>().publications)
    } else if (signingKeyId != null) {
        sign(the<PublishingExtension>().publications)
    }
}

val verifyBlpapi = tasks.register("verifyBlpapi") {
    group = "verification"
    description = "Checks that the blpapi files in lib/m2 are the ones whose SHA-256 is recorded."
    val dir = blpapiDir
    val names = listOf("", "-sources", "-javadoc").map { "blpapi-$blpapiVersion$it.jar" }
    val expected = blpapiSha256
    doLast {
        val wrong = names.filter { name ->
            val file = dir.file(name).asFile
            val recorded = expected[name]
            recorded == null || !file.isFile ||
                    MessageDigest.getInstance("SHA-256").digest(file.readBytes())
                        .joinToString("") { "%02x".format(it) } != recorded
        }
        if (wrong.isNotEmpty()) {
            throw GradleException("These blpapi files are missing or differ from the SHA-256 recorded in " +
                    "gradle/publishing.gradle.kts: ${wrong.joinToString()}")
        }
    }
}

tasks.matching { it.name.startsWith("publishBlpapiPublicationTo") }.configureEach { dependsOn(verifyBlpapi) }

tasks.withType<PublishToMavenRepository>().configureEach {
    val path = when (name) {
        "publishJbloombergPublicationToStagingRepository" -> jbloombergPath
        "publishBlpapiPublicationToStagingRepository" -> blpapiPath
        else -> null
    }
    if (path != null) {
        val staged = stagingDir.map { it.dir(path) }
        doFirst { staged.get().asFile.deleteRecursively() }
    }
}

fun registerBundle(taskName: String, publication: String, path: String, archive: String) =
    tasks.register<Zip>(taskName) {
        group = "publishing"
        description = "Zips the staged $archive, signed and with checksums, as one Central Portal deployment."
        dependsOn("publish${publication}PublicationToStagingRepository")
        from(stagingDir) { include("$path/**") }
        archiveFileName = "$archive-bundle.zip"
        destinationDirectory = layout.buildDirectory.dir("distributions")
        val dir = stagingDir.map { it.dir(path) }
        doFirst {
            val root = dir.get().asFile
            val derived = setOf("asc", "md5", "sha1", "sha256", "sha512")
            val artifacts = root.listFiles().orEmpty().filter { it.isFile && it.extension !in derived }
            if (artifacts.isEmpty()) throw GradleException("Nothing is staged in $root")
            val unsigned = artifacts.filterNot { File(it.path + ".asc").isFile }.map { it.name }
            if (unsigned.isNotEmpty()) {
                throw GradleException("Not signed, so Central would refuse them: ${unsigned.joinToString()}. Give " +
                        "the build a key with -PsigningKey and -PsigningPassword (see gradle/publishing.gradle.kts).")
            }
            val withoutChecksums = artifacts.filterNot { a -> listOf("md5", "sha1").all { File("${a.path}.$it").isFile } }
            if (withoutChecksums.isNotEmpty()) {
                throw GradleException("No MD5 or SHA-1 for: ${withoutChecksums.joinToString { it.name }}")
            }
        }
    }

registerBundle("bundleForMavenCentral", "Jbloomberg", jbloombergPath, "jbloomberg-$jbloombergVersion")
registerBundle("bundleBlpapi", "Blpapi", blpapiPath, "blpapi-$blpapiVersion")

tasks.register<Exec>("checkMavenConsumer") {
    group = "verification"
    description = "Builds src/maven-consumer, which depends on the staged jbloomberg and its test fixtures, with Maven."
    dependsOn("publishAllPublicationsToStagingRepository")
    val work = layout.buildDirectory.dir("maven-consumer").get().asFile
    val repository = File(work, "repository")
    // Windows finds a command without its extension only when it is an .exe, and Maven's is mvn.cmd
    val windows = System.getProperty("os.name").startsWith("Windows")
    executable = providers.gradleProperty("maven").getOrElse(if (windows) "mvn.cmd" else "mvn")
    args("--batch-mode", "--file", layout.projectDirectory.file("src/maven-consumer/pom.xml").asFile.path,
        "-Djbloomberg.version=$jbloombergVersion",
        "-Dstaging.url=${stagingDir.get().asFile.toURI()}",
        "-Dmaven.repo.local=${repository.path}",
        "-Dconsumer.build.directory=${File(work, "target").path}",
        "verify")
    doFirst { File(repository, "com/assylias").deleteRecursively() }
}

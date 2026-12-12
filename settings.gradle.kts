plugins {
    // Lets Gradle download the JDK requested by java.toolchain when it is not installed (CI, fresh machines)
    id("org.gradle.toolchains.foojay-resolver-convention") version "1.0.0"
}

rootProject.name = "jbloomberg"

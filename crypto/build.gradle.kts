import org.jetbrains.kotlin.gradle.dsl.JvmTarget

// Pure Kotlin/JVM cryptography: device signatures, the session handshake,
// AEAD and group-secret derivations. Only standard constructions, built from
// the platform JCA provider (ECDSA, ECDH, AES-GCM, HMAC, SHA-256) and Bouncy
// Castle's HKDF; nothing here invents a primitive (design §7).
plugins {
    alias(libs.plugins.kotlin.jvm)
}

java {
    sourceCompatibility = JavaVersion.VERSION_17
    targetCompatibility = JavaVersion.VERSION_17
}

kotlin {
    compilerOptions {
        jvmTarget.set(JvmTarget.JVM_17)
    }
}

dependencies {
    // HKDF (RFC 5869) through the lightweight API; no JCA provider is registered.
    // Phase 5 uses the same library for Argon2id.
    implementation(libs.bouncycastle)

    testImplementation(platform(libs.junit.bom))
    testImplementation(libs.junit.jupiter)
    testRuntimeOnly(libs.junit.platform.launcher)
    testImplementation(libs.kotest.property)
}

tasks.test {
    useJUnitPlatform()
    testLogging {
        events("failed")
        exceptionFormat = org.gradle.api.tasks.testing.logging.TestExceptionFormat.FULL
    }
}

tasks.named<org.jetbrains.kotlin.gradle.tasks.KotlinCompile>("compileTestKotlin") {
    compilerOptions.optIn.add("io.kotest.common.ExperimentalKotest")
}

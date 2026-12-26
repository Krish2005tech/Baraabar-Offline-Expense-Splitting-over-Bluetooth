import org.jetbrains.kotlin.gradle.dsl.JvmTarget

// Pure Kotlin/JVM: money, splits, balances, events and projection. No Android
// dependency, so every rule here is tested with fast JVM unit tests.
plugins {
    alias(libs.plugins.kotlin.jvm)
    alias(libs.plugins.kotlin.serialization)
}

java {
    sourceCompatibility = JavaVersion.VERSION_17
    targetCompatibility = JavaVersion.VERSION_17
}

kotlin {
    compilerOptions {
        jvmTarget.set(JvmTarget.JVM_17)
        optIn.add("kotlinx.serialization.ExperimentalSerializationApi")
    }
}

dependencies {
    // Event signatures (ECDSA P-256) and key handling; pure JVM.
    api(project(":crypto"))
    // Compact, standard protobuf encoding for event bodies (smaller than JSON over BLE).
    implementation(libs.kotlinx.serialization.protobuf)

    testImplementation(platform(libs.junit.bom))
    testImplementation(libs.junit.jupiter)
    testRuntimeOnly(libs.junit.platform.launcher)
    // Property-based tests (balances sum to zero, order independence).
    testImplementation(libs.kotest.property)
    testImplementation(libs.kotlinx.coroutines.test)
}

tasks.test {
    useJUnitPlatform()
    testLogging {
        events("failed")
        exceptionFormat = org.gradle.api.tasks.testing.logging.TestExceptionFormat.FULL
    }
}

// PropTestConfig(seed = …) is marked experimental in kotest; only the tests use it.
tasks.named<org.jetbrains.kotlin.gradle.tasks.KotlinCompile>("compileTestKotlin") {
    compilerOptions.optIn.add("io.kotest.common.ExperimentalKotest")
}

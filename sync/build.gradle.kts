import org.jetbrains.kotlin.gradle.dsl.JvmTarget

// Pure Kotlin/JVM: the event log abstraction, ingest validation, the sync
// protocol and the Transport interface. The in-memory fakes (store, transport,
// simulated phones) are test fixtures, so :data can reuse the store contract tests.
plugins {
    alias(libs.plugins.kotlin.jvm)
    alias(libs.plugins.kotlin.serialization)
    `java-test-fixtures`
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
    api(project(":domain"))
    api(libs.kotlinx.coroutines.core)
    implementation(libs.kotlinx.serialization.protobuf)

    // The store contract is written for JUnit 4 so that Robolectric (JUnit 4) in :data can run it too.
    testFixturesApi(libs.junit4)
    testFixturesApi(libs.kotlinx.coroutines.test)

    testImplementation(platform(libs.junit.bom))
    testImplementation(libs.junit.jupiter)
    testRuntimeOnly(libs.junit.vintage.engine)
    testRuntimeOnly(libs.junit.platform.launcher)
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

// Only main sources use kotlinx.serialization (wire formats).
tasks.named<org.jetbrains.kotlin.gradle.tasks.KotlinCompile>("compileKotlin") {
    compilerOptions.optIn.add("kotlinx.serialization.ExperimentalSerializationApi")
}

tasks.named<org.jetbrains.kotlin.gradle.tasks.KotlinCompile>("compileTestKotlin") {
    compilerOptions.optIn.add("io.kotest.common.ExperimentalKotest")
    compilerOptions.optIn.add("kotlinx.coroutines.ExperimentalCoroutinesApi")
    compilerOptions.optIn.add("kotlinx.serialization.ExperimentalSerializationApi")
}

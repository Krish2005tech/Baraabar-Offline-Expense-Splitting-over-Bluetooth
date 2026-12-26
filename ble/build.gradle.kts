import org.jetbrains.kotlin.gradle.dsl.JvmTarget

// Android BLE transport: advertiser, scanner, and GATT in both roles,
// implementing the :sync Transport interface. No third-party libraries:
// direct android.bluetooth APIs, as the brief requires.
plugins {
    alias(libs.plugins.android.library)
    alias(libs.plugins.kotlin.android)
}

android {
    namespace = "com.baraabar.ble"
    compileSdk = 35

    defaultConfig {
        minSdk = 26
    }

    compileOptions {
        sourceCompatibility = JavaVersion.VERSION_17
        targetCompatibility = JavaVersion.VERSION_17
    }

    testOptions {
        unitTests.all {
            it.testLogging {
                events("failed")
                exceptionFormat = org.gradle.api.tasks.testing.logging.TestExceptionFormat.FULL
            }
        }
    }
}

kotlin {
    compilerOptions {
        jvmTarget.set(JvmTarget.JVM_17)
    }
}

dependencies {
    api(project(":sync"))
    implementation(libs.kotlinx.coroutines.android)

    testImplementation(libs.junit4)
}

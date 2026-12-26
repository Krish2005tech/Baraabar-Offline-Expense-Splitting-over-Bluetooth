import com.android.build.api.artifact.SingleArtifact
import org.jetbrains.kotlin.gradle.dsl.JvmTarget

// The installable app. Phases 3–4: a developer screen for checking BLE sync
// and QR joining on real phones. The full screens arrive in Phase 5.
plugins {
    alias(libs.plugins.android.application)
    alias(libs.plugins.kotlin.android)
    alias(libs.plugins.kotlin.compose)
}

android {
    namespace = "com.baraabar.app"
    compileSdk = 35

    defaultConfig {
        applicationId = "com.baraabar.app"
        minSdk = 26
        targetSdk = 35
        versionCode = 1
        versionName = "0.4.0"
    }

    buildTypes {
        release {
            isMinifyEnabled = false
        }
    }

    compileOptions {
        sourceCompatibility = JavaVersion.VERSION_17
        targetCompatibility = JavaVersion.VERSION_17
    }

    buildFeatures {
        compose = true
    }
}

kotlin {
    compilerOptions {
        jvmTarget.set(JvmTarget.JVM_17)
    }
}

// The brief forbids network access: fail the build if any library's manifest sneaks INTERNET in.
androidComponents {
    onVariants { variant ->
        val name = variant.name.replaceFirstChar { it.uppercase() }
        val manifest = variant.artifacts.get(SingleArtifact.MERGED_MANIFEST)
        val check = tasks.register("check${name}NoInternetPermission") {
            group = "verification"
            description = "Fails if the merged ${variant.name} manifest requests the INTERNET permission."
            inputs.file(manifest)
            doLast {
                val text = manifest.get().asFile.readText()
                if (Regex("""android\.permission\.INTERNET""").containsMatchIn(text)) {
                    throw GradleException("The merged ${variant.name} manifest requests INTERNET; Baraabar must stay offline.")
                }
            }
        }
        tasks.matching { it.name == "assemble$name" }.configureEach { dependsOn(check) }
    }
}

dependencies {
    implementation(project(":data"))
    implementation(project(":ble"))

    implementation(platform(libs.compose.bom))
    implementation(libs.compose.ui)
    implementation(libs.compose.foundation)
    implementation(libs.compose.material3)
    implementation(libs.activity.compose)
    implementation(libs.lifecycle.viewmodel.compose)
    implementation(libs.lifecycle.runtime.compose)
    implementation(libs.kotlinx.coroutines.android)

    implementation(libs.zxing.core)
    implementation(libs.camerax.camera2)
    implementation(libs.camerax.lifecycle)
    implementation(libs.camerax.view)
}

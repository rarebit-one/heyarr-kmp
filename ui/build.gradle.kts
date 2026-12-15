import com.android.build.api.dsl.KotlinMultiplatformAndroidLibraryTarget
import org.jetbrains.kotlin.gradle.dsl.JvmTarget

plugins {
    alias(libs.plugins.kotlin.multiplatform)
    alias(libs.plugins.kotlin.compose)
    alias(libs.plugins.compose.multiplatform)
}

// Android target is registered only when an SDK is present — see the same note in
// :core/build.gradle.kts. On an SDK-less desktop box this module stays JVM-only and the
// desktop app builds unaffected; CI (setup-android) builds the android variant.
val hasAndroidSdk = extra["hasAndroidSdk"] as Boolean

if (hasAndroidSdk) {
    apply(plugin = "com.android.kotlin.multiplatform.library")
    // Android Lint over the android variant, as `:<module>:build` (desktop CI) ran it under
    // com.android.library; the Android-KMP plugin leaves it to this separate plugin.
    apply(plugin = "com.android.lint")
}

kotlin {
    // The shared Compose-Multiplatform design layer: the design tokens (`Tokens`), the
    // media → accent theme table (`MediaThemes`) and the self-hosted fonts (`HeyarrFonts`).
    // Compose-typed (Color/Dp), so it lives apart from the pure `:core` — but still cross-platform, ready for the android/ios
    // targets that arrive when heyarr-mobile folds in.
    jvm {
        // Compile desktop consumers for JDK 21 while using the same toolchain as CI.
        compilerOptions.jvmTarget.set(JvmTarget.JVM_21)
    }

    if (hasAndroidSdk) {
        // The Android-KMP library plugin's target (AGP 9), configured by type because the plugin
        // is applied conditionally (see :core).
        (this as ExtensionAware).extensions.configure<KotlinMultiplatformAndroidLibraryTarget> {
            namespace = "one.rarebit.heyarr.ui"
            // 37.1: Compose 1.13 AARs require the minor API level. The published AAR keeps
            // minCompileSdk = 1, so consumers are not forced onto it.
            compileSdk {
                version = release(37) { minorApiLevel = 1 }
            }
            minSdk = 33
            aarMetadata { minCompileSdk = 1 }
            // Compose resources (the self-hosted fonts) reach the app through the Android
            // resource pipeline, which this plugin leaves off unless asked for.
            androidResources { enable = true }
            // Android artifacts retain the bytecode level supported by the app's minSdk.
            compilerOptions.jvmTarget.set(JvmTarget.JVM_17)
        }
    }

    jvmToolchain(21)

    sourceSets {
        val commonMain by getting {
            dependencies {
                // `api` so consumers (the desktop app, later the android app) see the
                // pure MediaType enum the theme table is keyed on without re-declaring it.
                api(project(":core"))
                implementation(compose.runtime)
                implementation(compose.foundation)
                implementation(compose.ui)
                // The shared components (buttons, chips, tables, toasts) and the theme are
                // Material 3; its types (Typography, ColorScheme) are part of this API.
                api(compose.material3)
                implementation(compose.materialIconsExtended)
                // Compose resources: the self-hosted fonts ship ONCE, from this module's
                // composeResources/font, to both apps (desktop jar + android assets).
                implementation(compose.components.resources)
            }
        }
        val commonTest by getting {
            dependencies {
                implementation(kotlin("test"))
            }
        }
    }
}

// The generated `Res` accessors stay internal: apps reach the fonts through the typed
// families in `theme/HeyarrFonts.kt`, never through resource ids.
compose.resources {
    packageOfResClass = "one.rarebit.heyarr.ui.generated.resources"
    publicResClass = false
}

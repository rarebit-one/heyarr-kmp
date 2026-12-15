import java.util.Base64

plugins {
    // AGP 9 compiles this module's Kotlin itself (built-in Kotlin): no kotlin-android plugin.
    alias(libs.plugins.android.application)
    alias(libs.plugins.kotlin.compose)
    alias(libs.plugins.kotlin.serialization)
    // Writes res/raw/aboutlibraries.json (libraries, versions, licence texts) for
    // Settings → Open-source licences.
    alias(libs.plugins.aboutlibraries.android)
}

// ── The deployment this build points at ──────────────────────────────────────
// A reserved name (RFC 6761 `.test`) that never resolves: an unconfigured build reaches no one.
val placeholderBaseUrl = "https://heyarr.example.test:7777"

fun heyarrSite(property: String): String? = providers.gradleProperty(property).orNull?.trim()?.takeIf {
    it.isNotEmpty()
}

/** A Kotlin string literal for buildConfigField, so a value can never break out of its quotes. */
fun buildConfigString(value: String): String =
    "\"" + value.replace("\\", "\\\\").replace("\"", "\\\"").replace("$", "\\$") + "\""

// ── Release version + signing ────────────────────────────────────────────────
// `versionName` comes from the git tag: CI passes `-PreleaseVersionName=$GITHUB_REF_NAME`
// (the tag, e.g. `v0.2.1`); a plain local build falls back to the constant below.
// `versionCode` is DERIVED from it (major*10000 + minor*100 + patch) so it is
// monotonic with the tag and never has to be hand-bumped.
val releaseVersionName: String =
    providers.gradleProperty("releaseVersionName").orNull
        ?.trim()?.removePrefix("v")?.takeIf { it.isNotEmpty() }
        ?: "0.5.0"

fun versionCodeOf(name: String): Int {
    val parts = name.substringBefore('-').split('.').map { it.toIntOrNull() ?: 0 }
    return parts.getOrElse(0) { 0 } * 10_000 + parts.getOrElse(1) { 0 } * 100 + parts.getOrElse(2) { 0 }
}

// Signing material is read from the environment (CI: repo secrets) or gradle
// properties (locally: ~/.gradle/gradle.properties). NOTHING is ever committed —
// `*.jks` is git-ignored and the keystore is materialised into build/ from base64.
// The keys live at ~/.config/rarebit-android-signing/ and in 1Password (Sysadmins).
fun releaseSecret(env: String, property: String): String? = System.getenv(env)?.takeIf { it.isNotBlank() }
    ?: providers.gradleProperty(property).orNull?.takeIf { it.isNotBlank() }

val releaseKeystoreBase64 = releaseSecret("RELEASE_KEYSTORE_BASE64", "release.keystoreBase64")
val releaseKeystorePassword = releaseSecret("RELEASE_KEYSTORE_PASSWORD", "release.keystorePassword")
val releaseKeyAlias = releaseSecret("RELEASE_KEY_ALIAS", "release.keyAlias")
val releaseKeyPassword = releaseSecret("RELEASE_KEY_PASSWORD", "release.keyPassword")

// Present only when the base64 keystore was supplied; otherwise the release build
// type stays unsigned (a local `assembleRelease` still works, it just isn't signed).
val releaseKeystore: File? = releaseKeystoreBase64?.let { encoded ->
    layout.buildDirectory.file("release-signing/release.jks").get().asFile.apply {
        parentFile.mkdirs()
        writeBytes(Base64.getMimeDecoder().decode(encoded))
    }
}

android {
    namespace = "one.rarebit.heyarr.mobile"
    // 37.1 (API 37 plus AGP 9's minor API level) for the androidx libraries that require it to
    // compile against: Compose 1.13 AARs need 37.1. targetSdk (below) is what sets the platform
    // behaviour the app opts into, and it stays 35.
    compileSdk {
        version = release(37) { minorApiLevel = 1 }
    }

    defaultConfig {
        applicationId = "one.rarebit.heyarr.mobile"
        // minSdk 33: the published `voidbind-client` Android variant is minSdk 33
        // (StrongBox + a platform Ed25519 provider + the modern BiometricPrompt API).
        minSdk = 33
        targetSdk = 35
        versionCode = versionCodeOf(releaseVersionName)
        versionName = releaseVersionName
        testInstrumentationRunner = "androidx.test.runner.AndroidJUnitRunner"

        // The deployment this build points at, from Gradle properties (locally
        // ~/.gradle/gradle.properties; CI release builds: repo secrets as
        // ORG_GRADLE_PROJECT_*). Never committed: this repository is public and a
        // deployment's address is its own. Without them the app points at a reserved
        // placeholder and finds its node by mDNS, or the user types it in Settings.
        //  - heyarrBaseUrl: the default node URL (overridable at runtime in Settings).
        //  - heyarrDnsHost: the split-horizon DNS name discovery tries after mDNS.
        //  - heyarrCleartextHosts: see the release network-security config below.
        buildConfigField(
            "String",
            "HEYARR_BASE_URL",
            buildConfigString(heyarrSite("heyarrBaseUrl") ?: placeholderBaseUrl),
        )
        buildConfigField("String", "HEYARR_DNS_HOST", buildConfigString(heyarrSite("heyarrDnsHost").orEmpty()))
    }

    buildFeatures {
        compose = true
        buildConfig = true
    }

    compileOptions {
        isCoreLibraryDesugaringEnabled = true
        sourceCompatibility = JavaVersion.VERSION_17
        targetCompatibility = JavaVersion.VERSION_17
    }

    signingConfigs {
        create("release") {
            // Left unconfigured (and unreferenced) when no keystore was supplied.
            releaseKeystore?.let { keystore ->
                storeFile = keystore
                storePassword = releaseKeystorePassword
                keyAlias = releaseKeyAlias
                keyPassword = releaseKeyPassword
            }
        }
    }

    buildTypes {
        release {
            // minify stays OFF until proguard rules exist for the reflective bits.
            isMinifyEnabled = false
            signingConfig = releaseKeystore?.let { signingConfigs.getByName("release") }
        }
    }

    packaging {
        resources {
            // :ui's Compose resources (fonts, artwork) ship as assets/composeResources/…, where
            // Compose's Android reader looks first. Under the Android-KMP library plugin they are
            // also packed as Java resources at the APK root; the reader only falls back to those
            // when the asset is missing, so that second copy is dead weight. Keep one, as before.
            excludes += "composeResources/**"
        }
    }

    lint {
        // AGP 8.7.3's bundled lint uses a Kotlin 2.0-era UAST analyzer that throws
        // IncompatibleClassChangeError on our Kotlin 2.3.20 module metadata, crashing
        // lintVitalRelease during `assembleRelease` (debug is unaffected — it skips
        // lint-vital). Don't run lint as part of the release build; `./gradlew lint`
        // is still available on demand. Revisit when AGP ships a Kotlin 2.3-compatible lint.
        checkReleaseBuilds = false
    }
}

// ── Release network-security config ───────────────────────────────────────────
// Release builds forbid cleartext except to the hosts named in `heyarrCleartextHosts`
// (comma-separated: a node's raw LAN IP, the http fallback a user can point Settings at
// while its TLS name is unreachable) plus the emulator loopback and localhost. Generated
// rather than committed because those hosts are a deployment's own. Debug builds keep
// src/debug's allow-everything config, so this only feeds the release variant.
abstract class NetworkSecurityConfigTask : DefaultTask() {
    @get:Input
    abstract val cleartextHosts: ListProperty<String>

    @get:OutputDirectory
    abstract val outputDir: DirectoryProperty

    @TaskAction
    fun write() {
        val hosts = cleartextHosts.get() + listOf("10.0.2.2", "localhost")
        val domains = hosts.distinct().joinToString("\n") { host ->
            require(host.all { it.isLetterOrDigit() || it in ".-:" }) { "not a host name or IP: $host" }
            """        <domain includeSubdomains="false">$host</domain>"""
        }
        val file = outputDir.file("xml/network_security_config.xml").get().asFile
        file.parentFile.mkdirs()
        file.writeText(
            """
            |<?xml version="1.0" encoding="utf-8"?>
            |<!-- Generated by androidApp/build.gradle.kts from heyarrCleartextHosts. -->
            |<network-security-config>
            |    <base-config cleartextTrafficPermitted="false" />
            |    <domain-config cleartextTrafficPermitted="true">
            |$domains
            |    </domain-config>
            |</network-security-config>
            |
            """.trimMargin(),
        )
    }
}

val releaseNetworkSecurityConfig = tasks.register<NetworkSecurityConfigTask>("releaseNetworkSecurityConfig") {
    cleartextHosts.set(
        heyarrSite("heyarrCleartextHosts").orEmpty().split(',').map { it.trim() }.filter { it.isNotEmpty() },
    )
    // AGP relocates this to build/generated/res/<task> when it wires it into the variant below.
    outputDir.set(layout.buildDirectory.dir("generated/heyarrSite/res"))
}

androidComponents {
    onVariants(selector().withBuildType("release")) { variant ->
        variant.sources.res?.addGeneratedSourceDirectory(
            releaseNetworkSecurityConfig,
            NetworkSecurityConfigTask::outputDir,
        )
    }
}

kotlin {
    compilerOptions {
        jvmTarget.set(org.jetbrains.kotlin.gradle.dsl.JvmTarget.JVM_17)
    }
}

dependencies {
    // ── Shared heyarr-kmp modules ────────────────────────────────────────────────
    // The pure client layer (:core) and shared Compose tokens (:ui). This app still
    // carries its own copies of the not-yet-converged code (HeyarrApi, McpModels,
    // Credential, transports — see Gate A/B); only the drift-free leaves are shared.
    implementation(project(":core"))
    implementation(project(":ui"))
    // The space client, from rarebit-one/spaces-kmp: SpaceKeyring + SpaceOpen (opening a space
    // over its key history), the snapshot envelope and change-id framing.
    implementation(libs.spaces.vault.client)

    // ── Compose UI ───────────────────────────────────────────────────────────────
    val composeBom = platform(libs.androidx.compose.bom)
    implementation(composeBom)
    implementation(libs.androidx.compose.ui)
    implementation(libs.androidx.compose.ui.graphics)
    implementation(libs.androidx.compose.ui.tooling.preview)
    implementation(libs.androidx.compose.material3)
    // The design system's glyphs (media kinds, transport, nav) — the extended set; the
    // core set lacks Tv / MenuBook / Podcasts / Cast / Replay10 and friends.
    implementation(libs.androidx.compose.material.icons.extended)
    debugImplementation(libs.androidx.compose.ui.tooling)

    implementation(libs.androidx.core.ktx)
    implementation(libs.androidx.activity.compose)
    implementation(libs.androidx.lifecycle.runtime.compose)
    implementation(libs.androidx.lifecycle.viewmodel.compose)
    implementation(libs.kotlinx.coroutines.android)

    // ── Navigation ───────────────────────────────────────────────────────────────
    // Typed routes (nav/Routes.kt). kotlinx-serialization is here for ROUTE ARGUMENTS
    // ONLY — wire JSON stays hand-read on net/JsonScan, the repo's convention.
    implementation(libs.androidx.navigation.compose)
    implementation(libs.kotlinx.serialization.core)
    // Test-only: the route round-trip test encodes through JSON; the app never does.
    testImplementation(libs.kotlinx.serialization.json)

    // HTTP for the login seam, library browse, blob-stream and personal-state fetches.
    implementation(libs.okhttp)
    // Posters. Rides the SAME OkHttp client (AppGraph) so a poster fetch carries the
    // credential through net/AuthInterceptor without ever seeing it.
    implementation(libs.coil.compose)

    // QR encoding for the `void-which-binds:login?…` tuple (pure Java — the BitMatrix half is
    // JVM-unit-tested; only the Bitmap conversion touches Android).
    implementation(libs.zxing.core)

    // ── Voidbind shared client (the identity seam) ──────────────────────────────
    // `WebLoginClient`/`LoginQr` (QR web-login, wire-identical to voidbind-go),
    // `DeviceIdentity` + the hardware-sealed `DeviceKeyStore` (ADR-0001), `Cert`,
    // and the `DevicePairing` relay flow that enrols this device. Resolved from
    // GitHub Packages (settings.gradle.kts).
    implementation(libs.void.which.binds.client)
    // The device custody both relying-party apps share (void-which-binds-kmp#156): the sealed
    // keyring, sealed secret store, BiometricGate, space crypto and the Cruciform pairing URIs,
    // constructed with CustodyProfile.HEYARR so every enrolled phone keeps its keys. It brings
    // androidx.biometric; the prompt needs a FragmentActivity, and a modern fragment so it still
    // extends the ComponentActivity that activity-compose's setContent requires.
    implementation(libs.void.which.binds.custody.android)
    implementation(libs.androidx.fragment)

    // ── Invite QR scanning (Enrol → scan the Mac's `void-which-binds:pair?…` QR) ───────
    // CameraX preview + analysis with ML Kit barcode decoding — the same stack and
    // versions as the Voidbind authenticator (voidbind-kmp androidApp), so both apps
    // scan alike on the same phone. Validation of what was scanned is the library's
    // `Invite.decode` (device/PairInvite), never a re-derived parser.
    implementation(libs.androidx.camera.core)
    implementation(libs.androidx.camera.camera2)
    implementation(libs.androidx.camera.lifecycle)
    implementation(libs.androidx.camera.view)
    implementation(libs.mlkit.barcode.scanning)

    // ── Media3 / ExoPlayer (M10 playback) ───────────────────────────────────────
    // The player itself, the PlayerView (transport controls) and the OkHttp-backed
    // HTTP data source. ExoPlayer's HTTP data source issues Range requests and
    // handles 206 partial content natively; we point it at the authenticated blob
    // endpoint and inject the Authorization header as a default request property.
    implementation(libs.androidx.media3.exoplayer)
    implementation(libs.androidx.media3.ui)
    implementation(libs.androidx.media3.datasource.okhttp)
    // The audio queue lives in a MediaSessionService (notification controls, survives the
    // Activity); the app talks to it through a MediaController behind the AudioPlayer seam.
    implementation(libs.androidx.media3.session)
    // Google Cast (heyarr-kmp#250, cast/): the Cast SDK's session, notification and lock-screen
    // controls over the Default Media Receiver, and the MediaRouteButton that picks a receiver.
    // Not Media3's CastPlayer: its timeline is the receiver's, which restarts at zero on every
    // restart seek of the live repackage; the film-absolute clock is cast/CastManager's.
    implementation(libs.play.services.cast.framework)
    implementation(libs.androidx.mediarouter)

    // ── The reader ──────────────────────────────────────────────────────────────
    // EPUB and comic archives through the Readium Kotlin toolkit, fetched over the
    // authenticated blob route through a DefaultHttpClient callback (reader/ReaderHttp).
    // Readium needs core library desugaring (compileOptions below).
    implementation(libs.readium.shared)
    implementation(libs.readium.streamer)
    implementation(libs.readium.navigator)
    // PDF through Jetpack's PdfViewerFragment (reader/PdfReaderFragment), not Readium's
    // PDFium adapter, whose natives do not load on a 16 KB-page device (#162).
    implementation(libs.androidx.pdf.viewer.fragment)
    coreLibraryDesugaring(libs.desugar.jdk.libs)

    // ── Unit tests (pure JVM — no Android runtime) ──────────────────────────────
    testImplementation(libs.junit)
    // LicencesScreen's parser reads JSON with org.json, which android.jar only stubs.
    testImplementation(libs.org.json)
    testImplementation(libs.kotlinx.coroutines.test)
    // ── On-device smoke test (.github/workflows/instrumented.yml) ───────────────
    // The JVM unit tests cannot see Android-only behaviour — the Series regex that
    // compiled on the desktop JVM and threw on the phone's ICU engine took every
    // Detail screen down (#49). One Compose test renders real screens on an emulator.
    androidTestImplementation(composeBom)
    androidTestImplementation(libs.androidx.compose.ui.test.junit4)
    debugImplementation(libs.androidx.compose.ui.test.manifest)
    androidTestImplementation(libs.androidx.test.ext.junit)
    androidTestImplementation(libs.androidx.test.runner)
    // PdfReaderSmokeTest hosts the PDF reader fragment in an empty FragmentActivity.
    androidTestImplementation(libs.androidx.fragment.testing)
    debugImplementation(libs.androidx.fragment.testing.manifest)
}

// Corrections to what the AboutLibraries plugin reads from POMs: CameraX core is
// Apache-2.0 and bundles libyuv (BSD-3-Clause), whose POM entry carries a URL only.
aboutLibraries {
    collect {
        configPath = file("aboutlibraries")
    }
}

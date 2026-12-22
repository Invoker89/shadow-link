import org.jetbrains.kotlin.gradle.dsl.JvmTarget
import java.util.Properties

plugins {
    id("com.android.library")
    id("org.jetbrains.kotlin.android")
}

// Diagnostics build flag (-PnovaDiagnostics) kept from Link NET. Normal builds,
// including Shadow Link releases, leave it off.
val novaDiagnostics = providers.gradleProperty("novaDiagnostics").isPresent

// Secret for WSS handshakes to Link NET own domains. Optional in the merged
// build: comes from NOVA_TG_CF_SECRET or novaTgCfSecret in local.properties.
val tgCfWsSecret: String = run {
    System.getenv("NOVA_TG_CF_SECRET")?.trim()?.takeIf { it.isNotEmpty() }
        ?: rootProject.file("local.properties")
            .takeIf { it.exists() }
            ?.let { file ->
                Properties().apply { file.inputStream().use(::load) }
                    .getProperty("novaTgCfSecret")
                    ?.trim()
            }
            ?.takeIf { it.isNotEmpty() }
        ?: ""
}

// Relay key for this Link NET release (literal, intentionally in sources).
val relayKeyId: String = "nova-android-169"
val relayKeyToken: String = "3Q5LyTnoGU0dtQd22pWi2NZdgSHudTgy"

val operaRelayPassword: String = run {
    System.getenv("NOVA_OPERA_RELAY_PASSWORD")?.trim()?.takeIf { it.isNotEmpty() }
        ?: rootProject.file("local.properties")
            .takeIf { it.exists() }
            ?.let { file ->
                Properties().apply { file.inputStream().use(::load) }
                    .getProperty("novaOperaRelayPassword")
                    ?.trim()
            }
            ?.takeIf { it.isNotEmpty() }
        ?: relayKeyToken
}

/** Value goes into a Kotlin string literal, so quotes and slashes are escaped. */
fun String.asBuildConfigString(): String =
    "\"" + replace("\\", "\\\\").replace("\"", "\\\"") + "\""

android {
    namespace = "com.shadow.linknet"
    compileSdk = 36
    // Same NDK as the host :app module and the CI image (single NDK per build).
    ndkVersion = "27.0.12077973"

    buildFeatures {
        buildConfig = true
    }

    defaultConfig {
        minSdk = 24
        targetSdk = 34

        buildConfigField("boolean", "DIAGNOSTICS", novaDiagnostics.toString())
        manifestPlaceholders["novaDiagnosticsEnabled"] = novaDiagnostics.toString()
        manifestPlaceholders["novaMainEnabled"] = (!novaDiagnostics).toString()

        // Link NET used product flavors (github/fdroid) and app-level version
        // fields. The merged app has no flavors, so expose the same constants
        // through BuildConfig explicitly (fdroid semantics: updater off).
        buildConfigField("boolean", "UPDATER_ENABLED", "false")
        buildConfigField("String", "FLAVOR", "\"fdroid\"")
        buildConfigField("int", "VERSION_CODE", "170")
        buildConfigField("String", "VERSION_NAME", "\"1.35.3\"")

        buildConfigField("String", "TG_CF_WS_SECRET", tgCfWsSecret.asBuildConfigString())
        buildConfigField("String", "OPERA_RELAY_PASSWORD", operaRelayPassword.asBuildConfigString())
        buildConfigField("String", "RELAY_KEY_ID", relayKeyId.asBuildConfigString())

        consumerProguardFiles("proguard-rules.pro")

        // Only ABIs that have the bundled native libraries in jniLibs.
        ndk {
            abiFilters += listOf("arm64-v8a", "armeabi-v7a")
        }
    }

    externalNativeBuild {
        cmake {
            path = file("src/main/cpp/CMakeLists.txt")
            version = "3.22.1"
        }
    }

    compileOptions {
        sourceCompatibility = JavaVersion.VERSION_1_8
        targetCompatibility = JavaVersion.VERSION_1_8
    }
    kotlin {
        compilerOptions {
            jvmTarget.set(JvmTarget.JVM_1_8)
        }
    }
}

dependencies {
    if (novaDiagnostics) {
        implementation("com.google.zxing:core:3.5.3")
    }
    implementation("org.apache.commons:commons-compress:1.27.1")
    implementation("org.tukaani:xz:1.10")
    implementation("androidx.core:core-ktx:1.13.1")
    implementation("androidx.appcompat:appcompat:1.7.0")
    implementation("com.google.android.material:material:1.12.0")
    implementation("androidx.constraintlayout:constraintlayout:2.2.1")
    implementation("com.squareup.okhttp3:okhttp:4.12.0")
    implementation("org.bouncycastle:bcprov-jdk18on:1.80")
    implementation("androidx.work:work-runtime-ktx:2.10.5")
    // Go core classes (nova.Nova wrapper) extracted from nova-core-api24-stripped.aar.
    // Its native libs (libgojni.so) live in src/main/jniLibs; the AAR itself cannot be
    // a direct local dependency of a library module.
    implementation(files("libs/nova-core-api.jar"))
    implementation("info.guardianproject:tor-android:0.4.8.22")
    testImplementation("junit:junit:4.13.2")
    testImplementation("org.json:json:20240303")
}

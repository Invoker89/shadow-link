import org.jetbrains.kotlin.gradle.dsl.JvmTarget
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import java.util.Properties

plugins {
    id("com.android.application")
    id("org.jetbrains.kotlin.android")
}

val abis = setOf("armeabi-v7a", "arm64-v8a", "x86", "x86_64")

// Release signing: secrets come from CI environment variables or local.properties.
// The keystore itself must NOT be committed to the repository.
val localProperties = Properties().apply {
    val propertiesFile = rootProject.file("local.properties")
    if (propertiesFile.exists()) propertiesFile.inputStream().use { load(it) }
}

fun signingSecret(name: String): String? = System.getenv(name) ?: localProperties.getProperty(name)

val releaseKeystoreFile = file(signingSecret("KEYSTORE_FILE") ?: "release.keystore")
val releaseKeystorePassword = signingSecret("KEYSTORE_PASSWORD")
val releaseKeyAlias = signingSecret("KEY_ALIAS")
val releaseKeyPassword = signingSecret("KEY_PASSWORD")
val releaseSigningReady = releaseKeystoreFile.exists() &&
        releaseKeystorePassword != null && releaseKeyAlias != null && releaseKeyPassword != null

// РњРµС‚РєР° СЃР±РѕСЂРєРё: РїРѕРїР°РґР°РµС‚ РІ РѕС‚С‡С‘С‚ РґРёР°РіРЅРѕСЃС‚РёРєРё Рё РІ С€Р°РїРєСѓ С„Р°Р№Р»РѕРІРѕРіРѕ Р»РѕРіР°,
// С‡С‚РѕР±С‹ РїРѕ РїСЂРёСЃР»Р°РЅРЅРѕРјСѓ Р»РѕРіСѓ СЃСЂР°Р·Сѓ Р±С‹Р»Рѕ РІРёРґРЅРѕ, РєР°РєР°СЏ РёРјРµРЅРЅРѕ СЃР±РѕСЂРєР° Сѓ С‡РµР»РѕРІРµРєР°.
val buildGitHash: String = runCatching {
    val process = ProcessBuilder("git", "rev-parse", "--short", "HEAD")
        .directory(rootDir)
        .redirectErrorStream(true)
        .start()
    val output = process.inputStream.bufferedReader().readText().trim()
    process.waitFor()
    output.ifEmpty { "nogit" }
}.getOrElse { "nogit" }

val buildTimeStamp: String = SimpleDateFormat("yyyy-MM-dd HH:mm", Locale.US)
    .format(Date())

val buildStamp: String = "$buildGitHash | $buildTimeStamp"

android {
    namespace = "io.github.romanvht.byedpi"
    //noinspection GradleDependency
    compileSdk = 36

    defaultConfig {
        applicationId = "io.github.ewenloy.byedpixtg"
        minSdk = 24
        //noinspection OldTargetApi
        targetSdk = 34
        versionCode = 176
        versionName = "3.7.85-v2"

        // Build stamp: shows up in diagnostics and in the log header.
        buildConfigField("String", "BUILD_STAMP", "\"$buildStamp\"")

        testInstrumentationRunner = "androidx.test.runner.AndroidJUnitRunner"

        ndk {
            abiFilters.addAll(abis)
        }
    }

    buildFeatures {
        buildConfig = true
        viewBinding = true
    }

    packaging {
        resources {
            // Merged app pulls both bcprov and jspecify; both ship the same
            // Java 9 OSGi manifest / module-info entries.
            pickFirsts += setOf(
                "META-INF/versions/9/OSGI-INF/MANIFEST.MF",
                "META-INF/versions/**/module-info.class",
            )
            // Dead weight from BouncyCastle (shared with :linknet rules).
            excludes += setOf(
                "org/bouncycastle/pqc/crypto/picnic/lowmcL1.bin.properties",
                "org/bouncycastle/pqc/crypto/picnic/lowmcL3.bin.properties",
                "org/bouncycastle/pqc/crypto/picnic/lowmcL5.bin.properties",
                "org/bouncycastle/x509/CertPathReviewerMessages_de.properties",
            )
        }
    }

    signingConfigs {
        create("release") {
            if (releaseSigningReady) {
                storeFile = releaseKeystoreFile
                storePassword = releaseKeystorePassword
                keyAlias = releaseKeyAlias
                keyPassword = releaseKeyPassword
            }
        }
    }

    buildTypes {
        release {
            buildConfigField("String", "VERSION_NAME",  "\"${defaultConfig.versionName}\"")
            proguardFiles(getDefaultProguardFile("proguard-android-optimize.txt"), "proguard-rules.pro")
            isMinifyEnabled = true
            isShrinkResources = true
            if (releaseSigningReady) {
                signingConfig = signingConfigs.getByName("release")
            } else {
                println("WARNING: release signing is not configured; the release APK will be UNSIGNED (set KEYSTORE_PASSWORD, KEY_ALIAS, KEY_PASSWORD and provide the keystore file)")
            }
        }
        debug {
            buildConfigField("String", "VERSION_NAME",  "\"${defaultConfig.versionName}-debug\"")
            if (releaseSigningReady) {
                signingConfig = signingConfigs.getByName("release")
            }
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

    sourceSets {
        getByName("main") {
            // tglibs вЂ” prebuilt libtgwsproxy.so (Rust MTProto WS СЏРґСЂРѕ).
            // РћС‚РґРµР»СЊРЅР°СЏ РїР°РїРєР° РѕР±СЏР·Р°С‚РµР»СЊРЅР°: runNdkBuild РїРёС€РµС‚ РІ NDK_LIBS_OUT=src/main/jniLibs
            // Рё РѕС‡РёС‰Р°РµС‚ РµС‘ РїСЂРё РєР°Р¶РґРѕР№ СЃР±РѕСЂРєРµ, СѓРґР°Р»СЏСЏ С‡СѓР¶РёРµ .so.
            jniLibs.srcDirs("src/main/jniLibs", "src/main/tglibs")
        }
    }

    externalNativeBuild {
        cmake {
            path = file("src/main/cpp/CMakeLists.txt")
            version = "3.22.1"
        }
    }

    // https://android.izzysoft.de/articles/named/iod-scan-apkchecks?lang=en#blobs
    dependenciesInfo {
        // Disables dependency metadata when building APKs.
        includeInApk = false
        // Disables dependency metadata when building Android App Bundles.
        includeInBundle = false
    }

    splits {
        abi {
            isEnable = true
            reset()
            include(*abis.toTypedArray())
            isUniversalApk = true
        }
    }

    lint {
        // lintVitalRelease Р·Р°РјРµС‚РЅРѕ СѓРґР»РёРЅСЏРµС‚ assembleRelease (РїРѕР»РЅС‹Р№ Р°РЅР°Р»РёР· R8-РІС‹С…РѕРґР°).
        // РџРѕ СѓРјРѕР»С‡Р°РЅРёСЋ РІС‹РєР»СЋС‡РµРЅ РґР»СЏ Р±С‹СЃС‚СЂРѕР№ РёС‚РµСЂР°С†РёРё; РІРєР»СЋС‡Р°РµС‚СЃСЏ -PrunLint.
        val runLint = project.hasProperty("runLint")
        checkReleaseBuilds = runLint
        abortOnError = runLint
    }
}

dependencies {
    //noinspection GradleDependency
    implementation("androidx.core:core-ktx:1.17.0")
    implementation("androidx.fragment:fragment-ktx:1.8.9")
    implementation("androidx.appcompat:appcompat:1.7.1")
    implementation("androidx.lifecycle:lifecycle-runtime-ktx:2.9.4")
    implementation("androidx.preference:preference-ktx:1.2.1")
    implementation("com.google.android.material:material:1.13.0")
    implementation("com.google.code.gson:gson:2.14.0")
    // JNA for libtgwsproxy.so (Rust MTProto proxy)
    implementation("net.java.dev.jna:jna:5.14.0@aar")
    // DataStore for TG WS proxy settings
    implementation("androidx.datastore:datastore-preferences:1.1.1")
    implementation(project(":linknet"))
    implementation("androidx.work:work-runtime-ktx:2.10.5")
    testImplementation("junit:junit:4.13.2")
    androidTestImplementation("androidx.test.ext:junit:1.3.0")
    androidTestImplementation("androidx.test.espresso:espresso-core:3.7.0")
}

tasks.register<Exec>("runNdkBuild") {
    group = "build"

    val ndkDir = android.ndkDirectory
    executable = if (System.getProperty("os.name").startsWith("Windows", ignoreCase = true)) {
        "$ndkDir\\ndk-build.cmd"
    } else {
        "$ndkDir/ndk-build"
    }
    setArgs(listOf(
        "NDK_PROJECT_PATH=build/intermediates/ndkBuild",
        "NDK_LIBS_OUT=src/main/jniLibs",
        "APP_BUILD_SCRIPT=src/main/jni/Android.mk",
        "NDK_APPLICATION_MK=src/main/jni/Application.mk"
    ))

    // Р‘РµР· РѕР±СЉСЏРІР»РµРЅРЅС‹С… inputs/outputs Exec-Р·Р°РґР°С‡Р° РІС‹РїРѕР»РЅСЏРµС‚СЃСЏ Р’РЎР•Р“Р”Рђ, Рё ndk-build
    // Р·Р°РЅРѕРІРѕ РїРµСЂРµСЃРѕР±РёСЂР°Р» hev-socks5-tunnel РЅР° РєР°Р¶РґРѕР№ СЃР±РѕСЂРєРµ вЂ” СЌС‚Рѕ РґРµСЃСЏС‚РєРё СЃРµРєСѓРЅРґ.
    // РўРµРїРµСЂСЊ Gradle РїРѕРјРµС‡Р°РµС‚ РµС‘ UP-TO-DATE, РїРѕРєР° native-РёСЃС…РѕРґРЅРёРєРё РЅРµ РјРµРЅСЏР»РёСЃСЊ.
    inputs.dir("src/main/jni")
    inputs.dir("src/main/cpp")
    outputs.dir("src/main/jniLibs")

    // РђРІР°СЂРёР№РЅС‹Р№ РѕР±С…РѕРґ РґР»СЏ Р±С‹СЃС‚СЂРѕР№ РёС‚РµСЂР°С†РёРё РїРѕ Kotlin: ./gradlew assembleDebug -PskipNdk
    onlyIf { !project.hasProperty("skipNdk") }

    println("Command: $commandLine")
}

tasks.preBuild {
    dependsOn("runNdkBuild")
}

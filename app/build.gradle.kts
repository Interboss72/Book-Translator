import java.util.Properties
import java.net.URL

plugins {
    // AGP 9.4 has built-in Kotlin support: org.jetbrains.kotlin.android must
    // NOT be applied (it errors). Kotlin version still mirrored from core via
    // the version catalog for the compiler used under the hood.
    alias(libs.plugins.android.application)
    alias(libs.plugins.compose.compiler)
    alias(libs.plugins.kotlin.serialization)
}


// Release signing is supplied by CI/localPropertiesFilePath. Plain local
// builds stay unsigned rather than silently inventing a key.
val signingProperties = Properties().apply {
    val path = providers.gradleProperty("localPropertiesFilePath").orNull
    if (path != null) {
        val file = file(path)
        if (file.isFile) file.inputStream().use(::load)
    }
}

// The only number to bump on a release: MAJOR.MINOR.PATCH, optionally with a
// suffix ("1.0.0-rc1"). versionCode is derived from it, so the two can never
// disagree; a prerelease keeps the code of its final build, which only matters
// for sideloaded builds (GitHub releases, never Play).
val appVersionName = "0.2.0"

// MAJOR*10000 + MINOR*100 + PATCH: 1.0.0 -> 10000, 1.2.3 -> 10203.
val appVersionCode = appVersionName.substringBefore('-').split('.').let { parts ->
    fun part(index: Int) = parts.getOrNull(index).orEmpty().takeWhile(Char::isDigit).toIntOrNull() ?: 0
    part(0) * 10_000 + part(1) * 100 + part(2)
}

android {
    namespace = "dev.mirutime.app"
    compileSdk = 37

    defaultConfig {
        applicationId = "com.interboss.booktranslator"
        minSdk = 26
        targetSdk = 37
        versionCode = appVersionCode
        versionName = appVersionName
        testInstrumentationRunner = "androidx.test.runner.AndroidJUnitRunner"
        val gitCommit = providers.exec {
            commandLine("git", "rev-parse", "--short", "HEAD")
        }.standardOutput.asText.get().trim().ifBlank { "dev" }
        buildConfigField("String", "GIT_COMMIT", "\"$gitCommit\"")
    }

    flavorDimensions += "edition"
    productFlavors {
        create("plain") {
            dimension = "edition"
            versionNameSuffix = ""
        }
        create("manga") {
            dimension = "edition"
            versionNameSuffix = "-manga"
        }
    }

    buildFeatures {
        compose = true
        resValues = true
        buildConfig = true
        aidl = true
    }

    testOptions {
        unitTests.isReturnDefaultValues = true
    }

    signingConfigs {
        val store = signingProperties.getProperty("storeFile")
        if (!store.isNullOrBlank()) {
            create("release") {
                storeFile = file(store)
                storePassword = signingProperties.getProperty("storePassword")
                keyAlias = signingProperties.getProperty("keyAlias")
                keyPassword = signingProperties.getProperty("keyPassword")
            }
        }
    }

    buildTypes {
        debug {
            signingConfig = signingConfigs.getByName("debug")
            applicationIdSuffix = ".debug"
            versionNameSuffix = "-debug"
            resValue("string", "app_name", "Book Translator Debug")
        }
        release {
            signingConfigs.findByName("release")?.let { signingConfig = it }
            isMinifyEnabled = true
            isShrinkResources = true
            proguardFiles(
                getDefaultProguardFile("proguard-android-optimize.txt"),
                "proguard-rules.pro",
            )
        }
    }

    splits {
        abi {
            isEnable = providers.gradleProperty("abiSplits")
                .map(String::toBoolean)
                .getOrElse(false)
            reset()
            include("arm64-v8a")
            isUniversalApk = true
        }
    }

    bundle {
        language {
            enableSplit = false
        }
    }

    compileOptions {
        sourceCompatibility = JavaVersion.VERSION_17
        targetCompatibility = JavaVersion.VERSION_17
    }
    kotlin {
        compilerOptions {
            jvmTarget.set(org.jetbrains.kotlin.gradle.dsl.JvmTarget.JVM_17)
        }
    }
}

// Prepare offline Tesseract models for both CI and ordinary local Termux builds.
// Existing non-empty files are kept, so subsequent builds work fully offline.
val prepareTesseractData = tasks.register("prepareTesseractData") {
    val modelDir = layout.projectDirectory.dir("src/main/assets/tessdata")
    outputs.files("rus.traineddata", "eng.traineddata")
    doLast {
        val directory = modelDir.asFile.apply { mkdirs() }
        mapOf(
            "rus" to "https://raw.githubusercontent.com/tesseract-ocr/tessdata_fast/main/rus.traineddata",
            "eng" to "https://raw.githubusercontent.com/tesseract-ocr/tessdata_fast/main/eng.traineddata",
        ).forEach { (language, source) ->
            val target = File(directory, "$language.traineddata")
            if (!target.isFile || target.length() == 0L) {
                val temporary = File(directory, "$language.traineddata.download")
                try {
                    val connection = URL(source).openConnection() as java.net.HttpURLConnection
                    connection.connectTimeout = 20_000
                    connection.readTimeout = 60_000
                    connection.inputStream.use { input -> temporary.outputStream().use { output -> input.copyTo(output) } }
                    connection.disconnect()
                    check(temporary.length() > 100_000L) { "Downloaded Tesseract model is unexpectedly small: $language" }
                    check(temporary.renameTo(target)) { "Cannot install Tesseract model: $language" }
                } finally {
                    temporary.delete()
                }
            }
            check(target.isFile && target.length() > 100_000L) { "Missing or invalid Tesseract model: $language" }
        }
    }
}

tasks.named("preBuild").configure {
    dependsOn(prepareTesseractData)
}

dependencies {
    "mangaImplementation"(project(":manga-translate"))
    implementation(project(":ui-kit"))
    implementation(project(":core-log"))
    implementation(project(":image-loader"))
    implementation(project(":feature-tts"))
    implementation(project(":feature-reader"))
    implementation(project(":pdf-epub-engine"))
    implementation(libs.kotlinx.coroutines.android)
    implementation(libs.kotlinx.serialization.json)
    implementation(libs.androidx.sqlite.bundled)
    implementation(platform(libs.compose.bom))
    implementation(libs.compose.ui)
    implementation(libs.compose.foundation)
    implementation(libs.compose.material3)
    implementation(libs.compose.material.icons.core)
    implementation(libs.compose.material.icons.extended)
    implementation(libs.compose.ui.tooling.preview)
    implementation(libs.activity.compose)
    implementation(libs.androidx.lifecycle.process)
    implementation(libs.navigation.compose)
    implementation(libs.androidx.work.runtime.ktx)
    implementation(libs.androidx.webkit)
    implementation(libs.coil.compose)
    implementation(libs.palette)
    implementation(libs.media3.exoplayer)
    implementation(libs.media3.exoplayer.hls)
    implementation(libs.media3.exoplayer.dash)
    implementation(libs.media3.ui)
    implementation(libs.media3.datasource.okhttp)
    implementation(libs.okhttp)
    // Offline OCR runs in a dedicated non-isolated service process.
    implementation("cz.adaptech.tesseract4android:tesseract4android:4.9.0")
    // PDFBox is used only inside PdfRenderService (isolated process).
    implementation(libs.pdfbox.android)
    // PDFBox loads this optional decoder reflectively for JPEG 2000 (JPX) images.
    implementation(libs.jp2.android)
    testImplementation(libs.junit)
    testImplementation(libs.kotlinx.coroutines.test)
    testImplementation(libs.androidx.sqlite.bundled.jvm)
    androidTestImplementation(libs.androidx.test.runner)
    androidTestImplementation(libs.androidx.test.core.ktx)
    androidTestImplementation(libs.androidx.test.ext.junit)
    androidTestImplementation(libs.androidx.sqlite.bundled)
    androidTestImplementation(libs.kotlinx.coroutines.test)
    implementation(project(":core-reader-model"))
    implementation(project(":mirutime-core"))
    implementation(project(":mirutime-data"))
    implementation(project(":translator"))
}

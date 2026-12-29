plugins {
    alias(libs.plugins.android.application)
    alias(libs.plugins.kotlin.compose)
    alias(libs.plugins.licensee)
}

// Release Please writes the release's version here (release-please-config.json).
val fluxVersion = "0.1.0-alpha.4" // x-release-please-version

/**
 * Android installs an update only when its number is higher. 0.1.0-alpha.4 is
 * 100_004: two digits each for minor and patch, then three for the
 * pre-release, where alpha, beta and rc count from 0, 300 and 600 and the
 * release itself is 999.
 */
fun versionCodeOf(version: String): Int {
    val pattern = Regex("""(\d+)\.(\d{1,2})\.(\d{1,2})(?:-(alpha|beta|rc)\.([12]?\d{1,2}))?""")
    val match = requireNotNull(pattern.matchEntire(version)) { "No version code for $version" }
    val (major, minor, patch, stage, number) = match.destructured
    val start = mapOf("alpha" to 0, "beta" to 300, "rc" to 600, "" to 999).getValue(stage)
    return ((major.toInt() * 100 + minor.toInt()) * 100 + patch.toInt()) * 1000 + start + (number.toIntOrNull() ?: 0)
}

android {
    namespace = "dev.vibecook.flux"
    compileSdk { version = release(37) { minorApiLevel = 2 } }

    defaultConfig {
        applicationId = "dev.vibecook.flux"
        minSdk = 25 // Fire OS 6
        // Fire OS 16. An app for 37 needs a permission to reach a home network.
        targetSdk = 36
        versionCode = versionCodeOf(fluxVersion)
        versionName = fluxVersion
    }

    buildFeatures {
        compose = true
    }

    compileOptions {
        sourceCompatibility = JavaVersion.VERSION_17
        targetCompatibility = JavaVersion.VERSION_17
    }

    testOptions {
        unitTests.isIncludeAndroidResources = true
    }

    lint {
        warningsAsErrors = true
        // Dependabot does these.
        disable += listOf("AndroidGradlePluginVersion", "GradleDependency", "NewerVersionAvailable", "OldTargetApi")
        // These are rules for phones. A TV has one density and square icons.
        disable += listOf("IconLauncherShape", "IconMissingDensityFolder")
    }
}

// Fails on a library under another licence. The app carries the list, and the
// licence itself in assets/THIRD_PARTY_LICENSES.txt: add another one there, too.
licensee {
    allow("Apache-2.0")
    bundleAndroidAsset = true
}

kotlin {
    compilerOptions {
        allWarningsAsErrors = true
    }
}

dependencies {
    implementation(libs.flux.core)
    implementation(platform(libs.compose.bom))
    implementation(libs.activity.compose)
    implementation(libs.coil.compose)
    implementation(libs.coil.network)
    implementation(libs.compose.foundation)
    implementation(libs.lifecycle.compose)
    implementation(libs.media3.exoplayer)
    implementation(libs.media3.hls)
    implementation(libs.media3.session)
    implementation(libs.media3.ui)
    implementation(libs.tv.material)
    testImplementation(platform(libs.compose.bom))
    testImplementation(libs.compose.test)
    testImplementation(libs.junit)
    testImplementation(libs.okhttp.mockwebserver)
    testImplementation(libs.robolectric)
}

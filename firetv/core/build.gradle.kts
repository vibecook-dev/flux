plugins {
    alias(libs.plugins.kotlin.jvm)
    alias(libs.plugins.kotlin.serialization)
}

group = "dev.vibecook.flux"

kotlin {
    compilerOptions {
        jvmTarget = org.jetbrains.kotlin.gradle.dsl.JvmTarget.JVM_17
        allWarningsAsErrors = true
    }
}

java {
    sourceCompatibility = JavaVersion.VERSION_17
    targetCompatibility = JavaVersion.VERSION_17
}

dependencies {
    api(libs.okhttp)
    implementation(libs.coroutines.core)
    implementation(libs.serialization.json)
    testImplementation(libs.coroutines.test)
    testImplementation(libs.junit)
    testImplementation(libs.okhttp.mockwebserver)
}

tasks.test {
    // The server's golden wire samples (see web/src/api/golden.test.ts).
    val golden = projectDir.resolve("../../web/src/api/__golden__/golden.json")
    inputs.file(golden)
    systemProperty("flux.golden", golden.path)
    // Set by scripts/smoke-test.py for a server that lives for one run.
    inputs.property("smoke", providers.environmentVariable("FLUX_SMOKE_NAME").orElse(""))
}

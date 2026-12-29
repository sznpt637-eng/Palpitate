plugins {
    alias(libs.plugins.android.application)
    alias(libs.plugins.kotlin.android)
    alias(libs.plugins.kotlin.compose)
}

android {
    namespace = "cn.seventzs.agent"
    compileSdk = 35
    defaultConfig {
        applicationId = "cn.seventzs.agent"
        minSdk = 30
        targetSdk = 35
        testInstrumentationRunner = "cn.seventzs.agent.qa.OfflinePilot"
        versionCode = 16
        versionName = "0.5.9"
    }
    if (providers.gradleProperty("candidateTest").isPresent) testBuildType = "release"
    compileOptions {
        sourceCompatibility = JavaVersion.VERSION_17
        targetCompatibility = JavaVersion.VERSION_17
    }
    buildFeatures { compose = true }
    testOptions { unitTests.isIncludeAndroidResources = true }
}
kotlin { compilerOptions { jvmTarget.set(org.jetbrains.kotlin.gradle.dsl.JvmTarget.JVM_17) } }

dependencies {
    // Match the app runtime for the standalone Android instrumentation APK.
    androidTestImplementation("androidx.collection:collection:1.4.4")
    androidTestImplementation("androidx.core:core-ktx:1.13.1")
    testImplementation(libs.junit)
    testImplementation(libs.robolectric)
    testImplementation(libs.kotlinx.coroutines.test)
    testImplementation("org.json:json:20240303")
    implementation(libs.kotlinx.coroutines.android)
    implementation(libs.kotlinx.serialization.json)
    implementation(libs.okhttp)
    implementation(libs.androidx.activity.compose)
    implementation(libs.androidx.lifecycle.viewmodel.compose)
    implementation(libs.androidx.lifecycle.runtime.ktx)
    implementation(platform(libs.compose.bom))
    implementation(libs.compose.ui)
    implementation(libs.compose.material3)
    implementation("androidx.compose.material:material-icons-core")
}

// Network checks must be requested explicitly. The normal release build is fully deterministic.
val liveMode = providers.gradleProperty("liveCheck").orNull
if (liveMode == null) {
    tasks.register("offlineDemo") {
        dependsOn("testDebugUnitTest")
        val trace = layout.buildDirectory.file("reports/demo/trace.json")
        val template = rootProject.file("demo/index.html")
        val output = layout.buildDirectory.file("reports/demo/index.html")
        inputs.files(trace, template)
        outputs.file(output)
        doLast {
            val json = trace.get().asFile.readText().replace("<","\\u003c")
            output.get().asFile.writeText(template.readText().replace("__DEMO_TRACES__", json))
        }
    }
}
tasks.withType<Test>().configureEach {
    // Compose keeps a frame dispatcher across activities. Isolate Robolectric classes
    // so a looper reset by a previous class cannot stall the next UI test.
    forkEvery = 1
    if (name == "testDebugUnitTest" && liveMode == null) {
        val trace = layout.buildDirectory.file("reports/demo/trace.json")
        outputs.file(trace)
        systemProperty("demo.report", trace.get().asFile.absolutePath)
        val corpus = layout.buildDirectory.file("reports/demo/semantic.json")
        outputs.file(corpus)
        systemProperty("semantic.report",corpus.get().asFile.absolutePath)
    }
    systemProperty("robolectric.dependency.repo.url", "https://repo.maven.apache.org/maven2")
    if (liveMode == null) {
        exclude("**/LiveCheck*")
    } else {
        require(liveMode in listOf("weather", "agent", "exa"))
        filter { includeTestsMatching("cn.seventzs.agent.LiveCheck.${liveMode}") }
        systemProperty("java.net.useSystemProxies", "true")
        testLogging { events("passed", "failed", "standardOut") }
        outputs.upToDateWhen { false }
    }
}

plugins {
    alias(libs.plugins.android.library)
}

android {
    namespace = "com.kinetism.sensor"
    compileSdk {
        version =
            release(37) {
                minorApiLevel = 2
            }
    }

    defaultConfig {
        minSdk = 26
    }

    compileOptions {
        sourceCompatibility = JavaVersion.VERSION_17
        targetCompatibility = JavaVersion.VERSION_17
    }

    testOptions {
        unitTests.isIncludeAndroidResources = true
        // -PresearchSample makes ResearchSampleGeneratorTest write a synthetic recording to build/research-samples.
        unitTests.all { test ->
            if (project.hasProperty("researchSample")) {
                val samples = layout.buildDirectory.dir("research-samples")
                test.systemProperty("kinetism.sampleDir", samples.get().asFile.absolutePath)
                test.outputs.upToDateWhen { false }
            }
        }
    }
}

dependencies {
    api(project(":core:domain"))
    api(libs.kotlinx.coroutines.android)
    implementation(libs.androidx.core.ktx)
    implementation(libs.androidx.lifecycle.service)
    implementation(libs.nordic.ble.ktx)

    testImplementation(libs.junit)
    testImplementation(libs.kotlin.test)
    testImplementation(libs.kotlinx.coroutines.test)
    testImplementation(libs.kotlinx.serialization.json)
    testImplementation(libs.robolectric)
}

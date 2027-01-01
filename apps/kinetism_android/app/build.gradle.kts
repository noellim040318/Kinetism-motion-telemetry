import java.util.Base64
import java.util.Properties

plugins {
    alias(libs.plugins.android.application)
    alias(libs.plugins.kotlin.compose)
    alias(libs.plugins.kotlin.serialization)
}

val localProps =
    Properties().apply {
        val file = rootProject.file("local.properties")
        if (file.exists()) file.inputStream().use { load(it) }
    }

fun config(
    key: String,
    env: String,
): String = (localProps.getProperty(key) ?: System.getenv(env) ?: "").trim()

/** A secret or service-role key must never be compiled into an APK. */
fun isSecretKey(key: String): Boolean {
    if (key.startsWith("sb_secret_")) return true
    val parts = key.split('.')
    if (parts.size != 3) return false
    val body = parts[1].padEnd((parts[1].length + 3) / 4 * 4, '=')
    val payload = runCatching { String(Base64.getUrlDecoder().decode(body)) }.getOrDefault("")
    return payload.contains("\"service_role\"")
}

val supabaseUrl = config("kinetism.supabase.url", "KINETISM_SUPABASE_URL")
val supabaseKey = config("kinetism.supabase.publishableKey", "KINETISM_SUPABASE_KEY")
if (isSecretKey(supabaseKey)) {
    throw GradleException(
        "kinetism.supabase.publishableKey is a secret/service_role key. Use the publishable (anon) key only.",
    )
}

fun String.quoted(): String = "\"" + replace("\\", "\\\\").replace("\"", "\\\"") + "\""

val keystoreProps =
    Properties().apply {
        val file = rootProject.file("keystore.properties")
        if (file.exists()) file.inputStream().use { load(it) }
    }

android {
    namespace = "com.kinetism.app"
    compileSdk {
        version =
            release(37) {
                minorApiLevel = 2
            }
    }

    defaultConfig {
        // Its own id, so the prototype installs beside the original app and never touches its data.
        applicationId = "com.kinetism.pt"
        minSdk = 26
        targetSdk = 37
        versionCode = 1
        versionName = "1.0.0"

        buildConfigField("String", "SUPABASE_URL", supabaseUrl.quoted())
        buildConfigField("String", "SUPABASE_PUBLISHABLE_KEY", supabaseKey.quoted())
        buildConfigField("String", "FIREBASE_PROJECT_ID", config("kinetism.firebase.projectId", "KINETISM_FIREBASE_PROJECT_ID").quoted())
        buildConfigField("String", "FIREBASE_APP_ID", config("kinetism.firebase.appId", "KINETISM_FIREBASE_APP_ID").quoted())
        buildConfigField("String", "FIREBASE_API_KEY", config("kinetism.firebase.apiKey", "KINETISM_FIREBASE_API_KEY").quoted())
        buildConfigField("String", "FIREBASE_SENDER_ID", config("kinetism.firebase.senderId", "KINETISM_FIREBASE_SENDER_ID").quoted())
    }

    signingConfigs {
        if (keystoreProps.getProperty("storeFile") != null) {
            create("release") {
                storeFile = rootProject.file(keystoreProps.getProperty("storeFile"))
                storePassword = keystoreProps.getProperty("storePassword")
                keyAlias = keystoreProps.getProperty("keyAlias")
                keyPassword = keystoreProps.getProperty("keyPassword")
            }
        }
    }

    buildTypes {
        release {
            isMinifyEnabled = true
            isShrinkResources = true
            proguardFiles(getDefaultProguardFile("proguard-android-optimize.txt"), "proguard-rules.pro")
            signingConfig = signingConfigs.findByName("release") ?: signingConfigs.getByName("debug")
        }
    }

    compileOptions {
        sourceCompatibility = JavaVersion.VERSION_17
        targetCompatibility = JavaVersion.VERSION_17
    }

    buildFeatures {
        compose = true
        buildConfig = true
    }

    packaging {
        resources {
            excludes += setOf("/META-INF/{AL2.0,LGPL2.1}", "/META-INF/versions/9/previous-compilation-data.bin")
        }
    }

    testOptions {
        unitTests.isIncludeAndroidResources = true
    }
}

dependencies {
    implementation(project(":core:domain"))
    implementation(project(":core:sensor"))
    implementation(project(":core:data"))
    implementation(project(":core:ui"))

    implementation(libs.androidx.core.ktx)
    implementation(libs.androidx.activity.compose)
    implementation(libs.androidx.lifecycle.runtime.compose)
    implementation(libs.androidx.lifecycle.viewmodel.compose)
    implementation(libs.androidx.lifecycle.process)
    implementation(libs.androidx.navigation.compose)
    implementation(libs.androidx.work.runtime)
    implementation(libs.androidx.datastore.preferences)
    implementation(libs.kotlinx.serialization.json)
    implementation(platform(libs.firebase.bom))
    implementation(libs.firebase.messaging)

    testImplementation(libs.junit)
    testImplementation(libs.kotlin.test)
    testImplementation(libs.kotlinx.coroutines.test)
    testImplementation(libs.robolectric)
    testImplementation(libs.androidx.test.core)
    testImplementation(libs.compose.ui.test.junit4)
    debugImplementation(libs.compose.ui.test.manifest)
}

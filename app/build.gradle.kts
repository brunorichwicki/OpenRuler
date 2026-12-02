import java.util.Base64

plugins {
    id("com.android.application")
    id("org.jetbrains.kotlin.android")
    id("org.jetbrains.kotlin.plugin.compose")
}

// Versão injetada pelo GitHub Actions (-PappVersionCode / -PappVersionName).
// versionCode crescente permite instalar cada build por cima da anterior.
val appVersionCode: Int = (project.findProperty("appVersionCode") as String?)?.toIntOrNull() ?: 1
val appVersionName: String = (project.findProperty("appVersionName") as String?) ?: "1.1.0"

// Keystore de debug ESTÁVEL. Se app/openruler-debug.keystore não existir (ex.: build local),
// ela é decodificada de keystore/openruler-debug.keystore.b64. Assim o APK gerado no PC e o
// gerado pelo GitHub Actions têm a MESMA assinatura e podem ser instalados um sobre o outro.
val debugKeystoreFile = file("openruler-debug.keystore")
val debugKeystoreB64 = rootProject.file("keystore/openruler-debug.keystore.b64")
if (!debugKeystoreFile.exists() && debugKeystoreB64.exists()) {
    debugKeystoreFile.writeBytes(
        Base64.getMimeDecoder().decode(debugKeystoreB64.readText())
    )
}

android {
    namespace = "com.openruler.app"
    compileSdk = 35

    defaultConfig {
        applicationId = "com.openruler.app"
        minSdk = 29
        targetSdk = 35
        versionCode = appVersionCode
        versionName = appVersionName
    }

    signingConfigs {
        create("openrulerDebug") {
            if (debugKeystoreFile.exists()) {
                storeFile = debugKeystoreFile
                storeType = "pkcs12"
                storePassword = "android"
                keyAlias = "androiddebugkey"
                keyPassword = "android"
            }
        }
    }

    buildTypes {
        getByName("debug") {
            if (debugKeystoreFile.exists()) {
                signingConfig = signingConfigs.getByName("openrulerDebug")
            }
        }
        release {
            isMinifyEnabled = false
        }
    }

    compileOptions {
        sourceCompatibility = JavaVersion.VERSION_17
        targetCompatibility = JavaVersion.VERSION_17
    }

    kotlinOptions {
        jvmTarget = "17"
    }

    buildFeatures {
        compose = true
    }

    packaging {
        jniLibs {
            useLegacyPackaging = false
        }
    }

    testOptions {
        unitTests.isReturnDefaultValues = true
    }
}

dependencies {
    implementation("androidx.core:core-ktx:1.15.0")
    implementation("androidx.lifecycle:lifecycle-runtime-ktx:2.8.7")
    implementation("androidx.activity:activity-compose:1.9.3")
    implementation("org.jetbrains.kotlinx:kotlinx-coroutines-android:1.9.0")
    implementation(platform("androidx.compose:compose-bom:2024.12.01"))
    implementation("androidx.compose.ui:ui")
    implementation("androidx.compose.ui:ui-graphics")
    implementation("androidx.compose.material3:material3")
    implementation("androidx.compose.material:material-icons-extended")
    implementation("com.google.ar:core:1.48.0")

    testImplementation("junit:junit:4.13.2")
}

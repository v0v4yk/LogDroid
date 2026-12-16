import com.android.build.api.variant.impl.VariantOutputImpl

plugins {
    id("com.android.application") version "8.7.3"
    id("org.jetbrains.kotlin.android") version "2.0.21"
    id("org.jetbrains.kotlin.plugin.compose") version "2.0.21"
    id("org.jetbrains.kotlin.kapt") version "2.0.21"
}
android {
    namespace = "org.logdroid.app"
    compileSdk = 35
    defaultConfig {
        applicationId = "org.logdroid.app"
        minSdk = 26
        targetSdk = 35
        versionCode = 1
        versionName = "0.1.0"
    }
    buildFeatures { compose = true }
    compileOptions {
        sourceCompatibility = JavaVersion.VERSION_17
        targetCompatibility = JavaVersion.VERSION_17
    }
}
androidComponents {
    onVariants { variant ->
        variant.outputs.forEach { output ->
            // AGP 8.7 exposes the APK filename on the implementation.
            val apk = output as VariantOutputImpl
            apk.outputFileName.set(output.versionName.map { version ->
                val suffix = if (variant.buildType == "release") "-unsigned" else "-${variant.name}"
                "LogDroid-$version$suffix.apk"
            })
        }
    }
}
kotlin { jvmToolchain(17) }
dependencies {
    implementation(platform("androidx.compose:compose-bom:2024.12.01"))
    implementation("androidx.activity:activity-compose:1.10.0")
    implementation("androidx.compose.material3:material3")
    implementation("androidx.lifecycle:lifecycle-viewmodel-ktx:2.8.7")
    implementation("androidx.lifecycle:lifecycle-runtime-compose:2.8.7")
    implementation("androidx.room:room-runtime:2.6.1")
    implementation("androidx.room:room-ktx:2.6.1")
    implementation("androidx.room:room-paging:2.6.1")
    kapt("androidx.room:room-compiler:2.6.1")
    implementation("androidx.paging:paging-compose:3.3.5")
    testImplementation("junit:junit:4.13.2")
}


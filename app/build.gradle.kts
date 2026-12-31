import java.io.FileInputStream
import java.util.Properties

plugins {
    id("com.android.application")
    id("org.jetbrains.kotlin.android")
    id("org.jetbrains.kotlin.plugin.compose")
}

android {
    namespace = "com.bitlockerdroid"
    compileSdk = 34
    buildToolsVersion = "35.0.0"

    defaultConfig {
        applicationId = "com.bitlockerdroid"
        minSdk = 33
        targetSdk = 34
        // Increment for each release; Git history can be rewritten independently.
        versionCode = 191
        versionName = "1.6.0"

        ndk {
            abiFilters += listOf("arm64-v8a", "armeabi-v7a", "x86_64")
        }

        ndkVersion = "26.3.11579264"

        externalNativeBuild {
            cmake {
                arguments += listOf(
                    "-DBLD_FVE_SHADOW=" + if (providers.gradleProperty("bldFveShadow").orNull == "true") "ON" else "OFF",
                    "-DANDROID_STL=none",
                    "-DCMAKE_BUILD_TYPE=Release",
                    "-DANDROID_SUPPORT_FLEXIBLE_PAGE_SIZES=ON"
                )
            }
        }
    }

    val releaseKeystoreConfigured: Boolean = run {
        val rootProps = rootProject.file("keystore.properties")
        val appProps = file("keystore.properties")
        val propFile = when {
            rootProps.exists() -> rootProps
            appProps.exists() -> appProps
            else -> null
        }
        val keystoreProps = Properties()
        if (propFile != null && propFile.canRead()) {
            FileInputStream(propFile).use { keystoreProps.load(it) }
        }
        val storeFilePath = System.getenv("KEYSTORE_PATH")
            ?: keystoreProps.getProperty("STORE_FILE")
            ?: project.findProperty("RELEASE_STORE_FILE") as? String
        val candidateFile = storeFilePath?.let { path ->
            val f = file(path)
            if (f.exists()) f else rootProject.file(path)
        }
        candidateFile != null && candidateFile.exists()
    }

    signingConfigs {
        create("release") {
            // Check for keystore.properties in root project or app directory
            val rootProps = rootProject.file("keystore.properties")
            val appProps = file("keystore.properties")
            val propFile = when {
                rootProps.exists() -> rootProps
                appProps.exists() -> appProps
                else -> null
            }

            val keystoreProps = Properties()
            if (propFile != null && propFile.canRead()) {
                FileInputStream(propFile).use { keystoreProps.load(it) }
            }

            val storeFilePath = System.getenv("KEYSTORE_PATH")
                ?: keystoreProps.getProperty("STORE_FILE")
                ?: project.findProperty("RELEASE_STORE_FILE") as? String

            val candidateFile = storeFilePath?.let { path ->
                val f = file(path)
                if (f.exists()) f else rootProject.file(path)
            }

            if (candidateFile != null && candidateFile.exists()) {
                storeFile = candidateFile
                storePassword = System.getenv("KEYSTORE_PASSWORD")
                    ?: keystoreProps.getProperty("STORE_PASSWORD")
                    ?: project.findProperty("RELEASE_STORE_PASSWORD") as? String
                    ?: ""
                keyAlias = System.getenv("KEY_ALIAS")
                    ?: keystoreProps.getProperty("KEY_ALIAS")
                    ?: project.findProperty("RELEASE_KEY_ALIAS") as? String
                    ?: ""
                keyPassword = System.getenv("KEY_PASSWORD")
                    ?: keystoreProps.getProperty("KEY_PASSWORD")
                    ?: project.findProperty("RELEASE_KEY_PASSWORD") as? String
                    ?: ""
            } else if (System.getenv("ALLOW_DEBUG_RELEASE_SIGNING") == "true") {
                initWith(getByName("debug"))
            }
        }
    }

    buildTypes {
        release {
            isMinifyEnabled = true
            isShrinkResources = true
            if (releaseKeystoreConfigured || System.getenv("ALLOW_DEBUG_RELEASE_SIGNING") == "true") {
                signingConfig = signingConfigs.getByName("release")
            }
            proguardFiles(
                getDefaultProguardFile("proguard-android-optimize.txt"),
                "proguard-rules.pro"
            )
        }
    }

    externalNativeBuild {
        cmake {
            path = file("../native/CMakeLists.txt")
            version = "3.22.1"
        }
    }

    compileOptions {
        sourceCompatibility = JavaVersion.VERSION_17
        targetCompatibility = JavaVersion.VERSION_17
    }

    kotlinOptions {
        jvmTarget = "17"
    }

    testOptions {
        unitTests.isReturnDefaultValues = true
    }

    buildFeatures {
        aidl = true
        compose = true
        buildConfig = true
    }

    packaging {
        jniLibs {
            // Uncompressed native libs aligned to 16 KB page boundaries (Android 15+ standard).
            useLegacyPackaging = false
        }
        resources {
            // Avoid common duplicate META-INF entries from dependencies.
            excludes += setOf(
                "META-INF/*.version",
                "META-INF/*.kotlin_module",
                "META-INF/versions/9/previous-compilation-data.bin"
            )
        }
    }
}

dependencies {
    implementation("dev.rikka.shizuku:api:13.1.5")
    implementation("dev.rikka.shizuku:provider:13.1.5")
    val composeBom = platform("androidx.compose:compose-bom:2024.10.01")
    implementation(composeBom)
    androidTestImplementation(composeBom)

    implementation("androidx.compose.ui:ui")
    implementation("androidx.compose.ui:ui-graphics")
    implementation("androidx.compose.ui:ui-tooling-preview")
    implementation("androidx.compose.material3:material3")
    implementation("androidx.activity:activity-compose:1.9.3")
    implementation("androidx.lifecycle:lifecycle-viewmodel-compose:2.8.7")
    implementation("androidx.lifecycle:lifecycle-runtime-compose:2.8.7")
    debugImplementation("androidx.compose.ui:ui-tooling")

    implementation("androidx.core:core-ktx:1.13.1")
    implementation("androidx.appcompat:appcompat:1.7.0")
    implementation("com.google.android.material:material:1.12.0")
    implementation("androidx.preference:preference-ktx:1.2.1")
    implementation("androidx.recyclerview:recyclerview:1.3.2")

    // Biometric Vault (credential encryption uses Android Keystore directly
    // in KeyGuardService; security-crypto was removed as unused)
    implementation("androidx.biometric:biometric:1.2.0-alpha05")

    // Non-root USB Mass Storage support
    implementation("me.jahnen.libaums:core:0.10.0")

    // QR Code generation for LAN Wireless Sharing
    implementation("com.google.zxing:core:3.5.3")

    // Unit testing
    testImplementation("junit:junit:4.13.2")
    testImplementation("org.json:json:20240303")
}


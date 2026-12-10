plugins {
    alias(libs.plugins.android.application)
    alias(libs.plugins.kotlin.android)
    alias(libs.plugins.kotlin.compose)
    alias(libs.plugins.google.services)
    alias(libs.plugins.hilt)
    alias(libs.plugins.ksp)
}

android {
    namespace = "com.openmdm.agent"
    compileSdk = 35

    defaultConfig {
        applicationId = "com.openmdm.agent"
        minSdk = 24  // Android 7.0 (Nougat)
        targetSdk = 35
        versionCode = 18
        versionName = "1.17.1"

        testInstrumentationRunner = "androidx.test.runner.AndroidJUnitRunner"

        buildConfigField("String", "MDM_SERVER_URL", "\"${findProperty("mdmServerUrl") ?: "http://10.0.2.2:3000/mdm"}\"")
        buildConfigField("String", "DEVICE_SECRET", "\"${findProperty("deviceSecret") ?: "change-me-in-production"}\"")

        // ============================================
        // Phase 2b — TLS certificate pinning for the openmdm server
        // ============================================
        //
        // Read from gradle properties (set in ~/.gradle/gradle.properties,
        // the repo's gradle.properties, or via -P flags from a build
        // script). When any of these are blank, ServerCertificatePinner
        // leaves pinning disabled — which is the correct behavior for
        // dev builds against a local openmdm. Production APKs MUST
        // supply all three or the Phase 2b pinned-key enrollment is a
        // net security regression (a MITM on first-enroll can capture
        // the device's public key).
        //
        // To obtain the SPKI hash of the server certificate:
        //   openssl s_client -servername mdm.example.com \
        //       -connect mdm.example.com:443 </dev/null 2>/dev/null \
        //     | openssl x509 -pubkey -noout \
        //     | openssl pkey -pubin -outform der \
        //     | openssl dgst -sha256 -binary \
        //     | openssl enc -base64
        //
        // Prepend the result with `sha256/` when you supply it, e.g.:
        //   -PopenmdmServerPin="sha256/7fRQnPOo2oWUjYSg0m1+MLKJDhAnrs9AV9bjSF3dHRY="
        //
        // Pin trust anchors (roots), never a leaf or an intermediate:
        // managed CAs such as AWS ACM rotate both on every renewal. A fleet
        // that pinned leaf + intermediate was locked out by one renewal.
        buildConfigField(
            "String",
            "MDM_SERVER_HOST",
            "\"${findProperty("openmdmServerHost") ?: ""}\""
        )
        // Comma-separated `sha256/...` pins. Since 1.17.1 these must be
        // trust anchors only (ServerCertificatePinnerTest enforces it).
        buildConfigField(
            "String",
            "MDM_SERVER_PINS",
            "\"${findProperty("openmdmServerPins") ?: ""}\""
        )
        // Public key (base64 X.509 SPKI, ECDSA P-256) that verifies
        // pinning-override orders. Blank = override disabled.
        buildConfigField(
            "String",
            "PIN_OVERRIDE_PUBLIC_KEY",
            "\"${findProperty("openmdmPinOverrideKey") ?: ""}\""
        )
        // The app(s) this device exists to run, comma-separated, first
        // installed wins (e.g. a prod package and its staging variant). The
        // launcher waits for it, opens it, and unenroll removes it.
        buildConfigField(
            "String",
            "KIOSK_APP_PACKAGES",
            "\"${findProperty("openmdmKioskAppPackages") ?: ""}\""
        )
    }

    buildTypes {
        release {
            isMinifyEnabled = true
            isShrinkResources = true
            proguardFiles(
                getDefaultProguardFile("proguard-android-optimize.txt"),
                "proguard-rules.pro"
            )
        }
        debug {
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
        buildConfig = true
    }

    testOptions {
        unitTests {
            isIncludeAndroidResources = true
            isReturnDefaultValues = true
        }
    }

    packaging {
        resources {
            excludes += listOf(
                "META-INF/LICENSE.md",
                "META-INF/LICENSE-notice.md",
                "META-INF/AL2.0",
                "META-INF/LGPL2.1"
            )
        }
    }
}

dependencies {
    // OpenMDM Library
    implementation(project(":library"))

    // Core Android
    implementation(libs.androidx.core.ktx)
    implementation(libs.androidx.lifecycle.runtime.ktx)
    implementation(libs.androidx.lifecycle.service)
    implementation(libs.androidx.activity.compose)
    implementation(libs.androidx.work.runtime.ktx)
    implementation(libs.androidx.datastore.preferences)
    implementation(libs.androidx.security.crypto)

    // Compose
    implementation(platform(libs.androidx.compose.bom))
    implementation(libs.androidx.ui)
    implementation(libs.androidx.ui.graphics)
    implementation(libs.androidx.ui.tooling.preview)
    implementation(libs.androidx.material3)
    implementation(libs.androidx.material.icons.extended)
    debugImplementation(libs.androidx.ui.tooling)

    // Networking
    implementation(libs.retrofit)
    implementation(libs.retrofit.converter.gson)
    implementation(libs.okhttp)
    implementation(libs.okhttp.logging)

    // Dependency Injection
    implementation(libs.hilt.android)
    ksp(libs.hilt.compiler)
    implementation(libs.hilt.work)
    ksp(libs.hilt.work.compiler)
    implementation(libs.hilt.navigation.compose)

    // Firebase Cloud Messaging: push-delivered commands
    implementation(platform(libs.firebase.bom))
    implementation(libs.firebase.messaging)

    // Room Database
    implementation(libs.room.runtime)
    implementation(libs.room.ktx)
    ksp(libs.room.compiler)

    // Coroutines
    implementation(libs.coroutines.core)
    implementation(libs.coroutines.android)

    // Unit Testing
    testImplementation(libs.junit)
    testImplementation(libs.mockk)
    testImplementation(libs.truth)
    testImplementation(libs.robolectric)
    testImplementation(libs.coroutines.test)
    testImplementation(libs.turbine)
    testImplementation(libs.androidx.test.core)
    // Behavioural oracles (laws + model + generated histories + calibrations).
    // Built with Kotlin 2.4: keep our stdlib and skip its metadata check (below).
    testImplementation("br.com.zoila.oracles:oracles:0.1.0") {
        exclude(group = "org.jetbrains.kotlin", module = "kotlin-stdlib")
    }
    testImplementation(libs.androidx.work.testing)
    testImplementation(libs.okhttp.mockwebserver)

    // Android Instrumentation Testing
    androidTestImplementation(libs.androidx.test.core)
    androidTestImplementation(libs.androidx.test.runner)
    androidTestImplementation(libs.androidx.test.rules)
    androidTestImplementation(libs.androidx.test.ext.junit)
    androidTestImplementation(libs.mockk.android)
    androidTestImplementation(libs.truth)
    androidTestImplementation(libs.coroutines.test)
}

// oracles-kt is compiled with a newer Kotlin than this module; its API is plain enough to read.
tasks.withType<org.jetbrains.kotlin.gradle.tasks.KotlinCompile>().configureEach {
    if (name.contains("UnitTest")) compilerOptions.freeCompilerArgs.add("-Xskip-metadata-version-check")
}

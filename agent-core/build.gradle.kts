import com.vanniktech.maven.publish.SonatypeHost

plugins {
    alias(libs.plugins.android.library)
    alias(libs.plugins.kotlin.android)
    alias(libs.plugins.kotlin.compose)
    alias(libs.plugins.hilt)
    alias(libs.plugins.ksp)
    alias(libs.plugins.maven.publish)
}

/**
 * The OpenMDM agent as a library: service, enrollment, command handling,
 * kiosk launcher, local unlock, TLS pinning, self-update and provisioning.
 *
 * A host app depends on this module, subclasses OpenMdmAgentApplication (or
 * calls OpenMdmAgent.install itself) with an AgentConfig, and owns only its
 * <application> attributes, branding resources and signing. See :agent.
 */
android {
    // Kotlin packages stay com.openmdm.agent.*; the namespace only names the
    // generated R class, which must not collide with a host app's.
    namespace = "com.openmdm.agent.core"
    compileSdk = 35

    defaultConfig {
        minSdk = 24  // Android 7.0 (Nougat)
        consumerProguardFiles("consumer-rules.pro")
        testInstrumentationRunner = "androidx.test.runner.AndroidJUnitRunner"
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

    testOptions {
        unitTests {
            isIncludeAndroidResources = true
            isReturnDefaultValues = true
            // Robolectric suites outgrow Gradle's 512 MB test JVM default.
            all { it.maxHeapSize = "2g" }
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
    // `api`: the host's Hilt component is generated in the app module and
    // must see every type this module's @Provides methods return.
    api(project(":library"))

    api(libs.androidx.core.ktx)
    api(libs.androidx.lifecycle.runtime.ktx)
    api(libs.androidx.lifecycle.service)
    implementation(libs.androidx.activity.compose)
    api(libs.androidx.work.runtime.ktx)
    api(libs.androidx.datastore.preferences)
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
    api(libs.retrofit)
    implementation(libs.retrofit.converter.gson)
    api(libs.okhttp)
    implementation(libs.okhttp.logging)

    // Dependency Injection
    api(libs.hilt.android)
    ksp(libs.hilt.compiler)
    api(libs.hilt.work)
    ksp(libs.hilt.work.compiler)
    implementation(libs.hilt.navigation.compose)

    // Firebase Cloud Messaging: push-delivered commands. The host applies the
    // google-services plugin with its own Firebase project.
    implementation(platform(libs.firebase.bom))
    api(libs.firebase.messaging)

    // Room Database
    api(libs.room.runtime)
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

// Maven Central through the Central Portal. Coordinates and POM come from
// gradle.properties (root and module). The release workflow passes the portal
// token and the signing key as ORG_GRADLE_PROJECT_* variables; without a key
// (a local publishToMavenLocal) the artifacts go out unsigned.
mavenPublishing {
    publishToMavenCentral(SonatypeHost.CENTRAL_PORTAL, automaticRelease = true)
    if (providers.gradleProperty("signingInMemoryKey").isPresent) signAllPublications()
}

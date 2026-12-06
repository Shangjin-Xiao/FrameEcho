plugins {
    alias(libs.plugins.android.application)
    alias(libs.plugins.kotlin.android)
    alias(libs.plugins.kotlin.compose)
}

val robolectricSdk: Configuration by configurations.creating {
    isCanBeConsumed = false
    isCanBeResolved = true
    isTransitive = false
}

val robolectricSdkDir = layout.buildDirectory.dir("robolectric-sdk")
val prepareRobolectricSdk = tasks.register<Sync>("prepareRobolectricSdk") {
    from(robolectricSdk)
    into(robolectricSdkDir)
}

android {
    namespace = "com.shangjin.frameecho"
    compileSdk = 36
    val resolvedVersionName = providers.gradleProperty("VERSION_NAME").orElse("1.0.0").get()
    val resolvedVersionCode = providers.gradleProperty("VERSION_CODE").orElse("1").get().toInt()

    defaultConfig {
        applicationId = "com.shangjin.frameecho"
        minSdk = 26
        targetSdk = 36
        versionCode = resolvedVersionCode
        versionName = resolvedVersionName

        testInstrumentationRunner = "androidx.test.runner.AndroidJUnitRunner"
    }

    val hasReleaseSigning =
        providers.gradleProperty("RELEASE_STORE_FILE").isPresent &&
            providers.gradleProperty("RELEASE_STORE_PASSWORD").isPresent &&
            providers.gradleProperty("RELEASE_KEY_ALIAS").isPresent &&
            providers.gradleProperty("RELEASE_KEY_PASSWORD").isPresent

    signingConfigs {
        if (hasReleaseSigning) {
            create("release") {
                storeFile = file(providers.gradleProperty("RELEASE_STORE_FILE").get())
                storePassword = providers.gradleProperty("RELEASE_STORE_PASSWORD").get()
                keyAlias = providers.gradleProperty("RELEASE_KEY_ALIAS").get()
                keyPassword = providers.gradleProperty("RELEASE_KEY_PASSWORD").get()
            }
        }
    }

    buildTypes {
        release {
            isMinifyEnabled = true
            isShrinkResources = true
            if (hasReleaseSigning) {
                signingConfig = signingConfigs.getByName("release")
            } else {
                gradle.taskGraph.whenReady {
                    val releaseTasks = listOf(
                        ":app:assembleRelease",
                        ":app:assembleGithubRelease",
                        ":app:assemblePlayRelease",
                        ":app:bundleRelease",
                        ":app:bundleGithubRelease",
                        ":app:bundlePlayRelease"
                    )
                    if (releaseTasks.any { hasTask(it) }) {
                        throw GradleException("Release signing config is missing. Please provide RELEASE_STORE_FILE, RELEASE_STORE_PASSWORD, RELEASE_KEY_ALIAS, and RELEASE_KEY_PASSWORD properties.")
                    }
                }
            }
            proguardFiles(
                getDefaultProguardFile("proguard-android-optimize.txt"),
                "proguard-rules.pro"
            )
        }
    }

    flavorDimensions += "distribution"
    productFlavors {
        create("github") {
            dimension = "distribution"
            buildConfigField("boolean", "ENABLE_IN_APP_UPDATE", "true")
        }
        create("play") {
            dimension = "distribution"
            buildConfigField("boolean", "ENABLE_IN_APP_UPDATE", "false")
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

    androidResources {
        localeFilters += listOf("en", "es", "ja", "zh-rCN")
    }

    testOptions {
        unitTests {
            isIncludeAndroidResources = true
            all {
                it.dependsOn(prepareRobolectricSdk)
                it.systemProperty("robolectric.offline", "true")
                it.systemProperty(
                    "robolectric.dependency.dir",
                    robolectricSdkDir.get().asFile.absolutePath
                )
                System.getProperty("startupBenchmarkWarmup")?.let { v ->
                    it.systemProperty("startupBenchmarkWarmup", v)
                }
                System.getProperty("startupBenchmarkIterations")?.let { v ->
                    it.systemProperty("startupBenchmarkIterations", v)
                }
                System.getProperty("captureStartupScreenshotsDir")?.let { v ->
                    it.systemProperty("captureStartupScreenshotsDir", v)
                }
            }
        }
    }
}

dependencies {
    robolectricSdk(libs.robolectric.android.all.sdk34)
    implementation(project(":core:model"))
    implementation(project(":core:media"))
    implementation(project(":core:common"))

    // AndroidX Core
    implementation(libs.androidx.core.ktx)
    implementation(libs.androidx.lifecycle.runtime.ktx)
    implementation(libs.androidx.lifecycle.runtime.compose)
    implementation(libs.androidx.lifecycle.viewmodel.compose)
    implementation(libs.androidx.activity.compose)

    // Compose
    implementation(platform(libs.androidx.compose.bom))
    implementation(libs.androidx.compose.ui)
    implementation(libs.androidx.compose.ui.graphics)
    implementation(libs.androidx.compose.ui.tooling.preview)
    implementation(libs.androidx.compose.material3)
    implementation(libs.androidx.compose.material.icons.extended)
    debugImplementation(libs.androidx.compose.ui.tooling)

    // Media3
    implementation(libs.androidx.media3.exoplayer)
    implementation(libs.androidx.media3.common)

    // Coroutines
    implementation(libs.kotlinx.coroutines.android)

    // DataStore
    implementation(libs.androidx.datastore.preferences)

    // Testing
    testImplementation(platform(libs.androidx.compose.bom))
    testImplementation(libs.junit)
    testImplementation(libs.androidx.junit)
    testImplementation(libs.androidx.test.core.ktx)
    testImplementation(libs.androidx.compose.ui.test.junit4)
    testImplementation(libs.robolectric)
    testImplementation(libs.mockk)
    testImplementation(libs.kotlinx.coroutines.test)
}

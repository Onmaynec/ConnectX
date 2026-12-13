plugins {
    alias(libs.plugins.android.application)
    alias(libs.plugins.kotlin.android)
    alias(libs.plugins.kotlin.compose)
}

// GitHub checks out the merge commit for PRs and the exact push commit on main.
// Unattributed local builds deliberately carry no inferred source identity.
val ciCommit = providers.environmentVariable("GITHUB_SHA").orNull
    ?.takeIf { providers.environmentVariable("GITHUB_ACTIONS").orNull == "true" && it.matches(Regex("[0-9a-f]{40}")) }
    ?: "-"

android {
    namespace = "dev.connectx.app"
    compileSdk = 36

    defaultConfig {
        applicationId = "dev.connectx"
        minSdk = 29
        targetSdk = 36
        versionCode = 20
        versionName = "0.4.0-alpha.4"
        buildConfigField("String", "SOURCE_COMMIT", "\"$ciCommit\"")
        testInstrumentationRunner = "androidx.test.runner.AndroidJUnitRunner"
    }

    buildTypes {
        release {
            isMinifyEnabled = false
            proguardFiles(
                getDefaultProguardFile("proguard-android-optimize.txt"),
                "proguard-rules.pro",
            )
        }
    }

    buildFeatures {
        compose = true
        buildConfig = true
    }

    sourceSets {
        getByName("main") {
            assets.srcDir(rootProject.file("licenses"))
        }
    }

    compileOptions {
        sourceCompatibility = JavaVersion.VERSION_17
        targetCompatibility = JavaVersion.VERSION_17
    }

    packaging {
        resources.excludes += "/META-INF/{AL2.0,LGPL2.1}"
    }
}

kotlin {
    jvmToolchain(17)
}

dependencies {
    implementation(project(":core:model"))
    implementation(project(":core:designsystem"))
    implementation(project(":strategy:api"))
    implementation(project(":vpn:api"))
    implementation(project(":vpn:nativebridge"))
    implementation(project(":vpn:service"))

    implementation(libs.androidx.core)
    implementation(libs.androidx.activity.compose)

    implementation(platform(libs.androidx.compose.bom))
    implementation(libs.androidx.compose.ui)
    implementation(libs.androidx.compose.foundation)
    implementation(libs.androidx.compose.material3)
    implementation(libs.androidx.compose.ui.tooling.preview)

    testImplementation(libs.junit)
    androidTestImplementation(project(":vpn:relay"))
    androidTestImplementation(libs.androidx.test.ext.junit)
    androidTestImplementation(libs.androidx.test.runner)
    debugImplementation(libs.androidx.compose.ui.tooling)
}

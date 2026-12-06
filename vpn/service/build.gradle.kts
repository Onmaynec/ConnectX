plugins {
    alias(libs.plugins.android.library)
    alias(libs.plugins.kotlin.android)
}

android {
    namespace = "dev.connectx.vpn.service"
    compileSdk = 36

    defaultConfig {
        minSdk = 29
    }

    compileOptions {
        sourceCompatibility = JavaVersion.VERSION_17
        targetCompatibility = JavaVersion.VERSION_17
    }
}

kotlin {
    jvmToolchain(17)
}

dependencies {
    implementation(project(":strategy:api"))
    implementation(project(":vpn:api"))
    implementation(project(":vpn:nativebridge"))
    implementation(project(":vpn:relay"))
    implementation(libs.androidx.core)
    testImplementation(libs.junit)
}

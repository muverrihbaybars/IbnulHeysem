plugins {
    id("com.android.application")
    id("org.jetbrains.kotlin.android")
}

val buildNumber = (System.getenv("GITHUB_RUN_NUMBER") ?: "1").toInt()
val versionPrefix = providers.gradleProperty("appVersionPrefix").get()

android {
    namespace = "com.bee.ibnulheysem"
    compileSdk = 35

    defaultConfig {
        applicationId = "com.bee.ibnulheysem"
        minSdk = 29
        targetSdk = 35
        versionCode = buildNumber
        versionName = "$versionPrefix.$buildNumber"
    }

    signingConfigs {
        create("release") {
            storeFile = rootProject.file("keystore/ibnulheysem.jks")
            storePassword = "ibnulheysem2026"
            keyAlias = "ibnulheysem"
            keyPassword = "ibnulheysem2026"
            enableV1Signing = false
            enableV2Signing = true
            enableV3Signing = true
        }
    }

    buildTypes {
        release {
            isMinifyEnabled = false
            signingConfig = signingConfigs.getByName("release")
        }
    }

    compileOptions {
        sourceCompatibility = JavaVersion.VERSION_17
        targetCompatibility = JavaVersion.VERSION_17
    }
}

kotlin {
    compilerOptions {
        jvmTarget.set(org.jetbrains.kotlin.gradle.dsl.JvmTarget.JVM_17)
    }
}

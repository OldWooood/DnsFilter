import java.io.FileInputStream
import java.util.Properties

plugins {
    id("com.android.application")
    id("org.jetbrains.kotlin.plugin.compose") version "2.5.0"
}

// 读取签名配置文件
val keystorePropertiesFile = rootProject.file("key.properties")
val keystoreProperties = Properties()
if (keystorePropertiesFile.exists()) {
    keystoreProperties.load(FileInputStream(keystorePropertiesFile))
}

// 签名配置完整性：缺失的必填项在此收集，Release 任务执行前统一校验并给出明确报错，
// 而不是静默打出未签名包或在配置期因强转崩溃（Debug/单测不受影响）。
val requiredSigningProperties = listOf("storeFile", "storePassword", "keyAlias", "keyPassword")
val missingSigningProperties = requiredSigningProperties.filter {
    keystoreProperties.getProperty(it).isNullOrBlank()
}

gradle.taskGraph.whenReady {
    val releaseTaskRequested = allTasks.any {
        it.name == "assembleRelease" || it.name == "bundleRelease" || it.name == "packageRelease"
    }
    if (releaseTaskRequested && !keystorePropertiesFile.exists()) {
        throw GradleException(
            "key.properties not found: release builds must be signed. " +
                "Create key.properties at the project root (storeFile/storePassword/keyAlias/keyPassword) " +
                "or build a debug variant instead."
        )
    }
    if (releaseTaskRequested && missingSigningProperties.isNotEmpty()) {
        throw GradleException(
            "key.properties is missing required signing properties: ${missingSigningProperties.joinToString()}"
        )
    }
}

android {
    namespace = "com.deatrg.dnsfilter"
    compileSdk = 37
    compileSdkMinor = 1

    defaultConfig {
        applicationId = "com.deatrg.dnsfilter"
        minSdk = 29
        targetSdk = 37
        versionCode = 45
        versionName = "3.2.5"

        testInstrumentationRunner = "androidx.test.runner.AndroidJUnitRunner"
    }

    // 签名配置（字段缺失时保持为空，由上面的 taskGraph 校验在 Release 任务前拦截）
    signingConfigs {
        create("release") {
            keystoreProperties.getProperty("storeFile")?.let { storeFile = file(it) }
            storePassword = keystoreProperties.getProperty("storePassword")
            keyAlias = keystoreProperties.getProperty("keyAlias")
            keyPassword = keystoreProperties.getProperty("keyPassword")
        }
    }

    buildTypes {
        release {
            isMinifyEnabled = true
            isShrinkResources = true
            proguardFiles(
                getDefaultProguardFile("proguard-android-optimize.txt"),
                "proguard-rules.pro"
            )
            if (keystorePropertiesFile.exists()) {
                signingConfig = signingConfigs.getByName("release")
            }
        }
    }

    // 本项目无原生代码（.so），按 ABI 分包只会产生内容等价的重复 APK，
    // 因此输出单一 universal APK。

    compileOptions {
        sourceCompatibility = JavaVersion.VERSION_17
        targetCompatibility = JavaVersion.VERSION_17
    }

    buildFeatures {
        buildConfig = true
    }

    testOptions {
        unitTests {
            // JVM 单测遇到 Android stub（如 SystemClock）时返回默认值而非抛 Stub!，
            // 使依赖时钟的纯逻辑（如 DnsQueryExecutor 基础路径）可在单测覆盖。
            isReturnDefaultValues = true
        }
    }
}

kotlin {
    jvmToolchain(17)
}

dependencies {
    implementation(libs.androidx.core.ktx)
    implementation(libs.androidx.lifecycle.runtime.ktx)
    implementation(libs.androidx.lifecycle.viewmodel.compose)
    implementation(libs.androidx.lifecycle.runtime.compose)
    implementation(libs.androidx.activity.compose)

    implementation(platform(libs.androidx.compose.bom))
    implementation(libs.androidx.ui)
    implementation(libs.androidx.ui.graphics)
    implementation(libs.androidx.ui.tooling.preview)
    implementation(libs.androidx.material3)
    // Dns / FilterAlt / PowerSettingsNew 等图标仅在 extended 集，core 缺失；
    // release 构建由 R8 裁剪未用图标，体积无实际问题，故保留 extended。
    implementation(libs.androidx.material.icons.extended)
    implementation(libs.androidx.navigation.compose)

    implementation(libs.androidx.datastore.preferences)

    implementation(libs.okhttp)
    implementation(libs.kotlinx.coroutines.core)
    implementation(libs.kotlinx.coroutines.android)

    debugImplementation(libs.androidx.ui.tooling)
    testImplementation(libs.junit)
    testImplementation(libs.kotlinx.coroutines.test)
    androidTestImplementation(libs.androidx.junit)
    androidTestImplementation(libs.androidx.espresso.core)
    androidTestImplementation(platform(libs.androidx.compose.bom))
    androidTestImplementation(libs.androidx.ui.test.junit4)
}

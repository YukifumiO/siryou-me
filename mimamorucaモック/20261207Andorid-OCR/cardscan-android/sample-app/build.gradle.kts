import java.util.zip.ZipFile

plugins {
    alias(libs.plugins.android.application)
    alias(libs.plugins.kotlin.compose)
}

android {
    namespace = "com.mimamoruca.cardscan.sample"
    compileSdk = 36

    defaultConfig {
        applicationId = "com.mimamoruca.cardscan.sample"
        minSdk = 28
        targetSdk = 36
        versionCode = 1
        versionName = "1.0.0"

        testInstrumentationRunner = "androidx.test.runner.AndroidJUnitRunner"

        // Library versions for the debug device-info log (docs/指示文_Android_デバッグ.md, 3-3).
        buildConfigField("String", "MLKIT_TEXT_RECOGNITION_VERSION", "\"${libs.versions.mlkitTextRecognition.get()}\"")
        buildConfigField("String", "CAMERAX_VERSION", "\"${libs.versions.camerax.get()}\"")
        buildConfigField("String", "PLAY_SERVICES_WALLET_VERSION", "\"${libs.versions.playServicesWallet.get()}\"")
    }

    buildTypes {
        debug {
            isMinifyEnabled = false
        }
        release {
            isMinifyEnabled = true
            isShrinkResources = true
            proguardFiles(
                getDefaultProguardFile("proguard-android-optimize.txt"),
                "proguard-rules.pro"
            )
        }
    }

    buildFeatures {
        compose = true
        buildConfig = true
    }

    compileOptions {
        sourceCompatibility = JavaVersion.VERSION_17
        targetCompatibility = JavaVersion.VERSION_17
    }

    testOptions {
        unitTests {
            isIncludeAndroidResources = true
        }
    }
}

kotlin {
    compilerOptions {
        jvmTarget.set(org.jetbrains.kotlin.gradle.dsl.JvmTarget.JVM_17)
    }
}

dependencies {
    implementation(project(":cardscan:core"))
    // Wired only in CardScannerFactory (single DI/Factory composition root)
    implementation(project(":cardscan:googlepay"))
    implementation(project(":cardscan:mlkit"))

    implementation(libs.androidx.core.ktx)
    implementation(libs.androidx.activity.compose)
    implementation(libs.androidx.lifecycle.runtime.ktx)
    implementation(libs.androidx.lifecycle.runtime.compose)
    implementation(libs.androidx.lifecycle.viewmodel.compose)
    implementation(libs.kotlinx.coroutines.android)

    implementation(platform(libs.androidx.compose.bom))
    implementation(libs.androidx.compose.ui)
    implementation(libs.androidx.compose.ui.graphics)
    implementation(libs.androidx.compose.ui.tooling.preview)
    implementation(libs.androidx.compose.material3)

    debugImplementation(libs.androidx.compose.ui.tooling)
    debugImplementation(libs.androidx.compose.ui.test.manifest)

    testImplementation(libs.junit)
    testImplementation(libs.kotlinx.coroutines.test)
    testImplementation(libs.robolectric)
    testImplementation(libs.androidx.test.core)
    testImplementation(platform(libs.androidx.compose.bom))
    testImplementation(libs.androidx.compose.ui.test.junit4)

    androidTestImplementation(libs.androidx.test.ext.junit)
    androidTestImplementation(libs.androidx.test.runner)
    androidTestImplementation(libs.androidx.test.core)
    androidTestImplementation(libs.androidx.espresso.core)
    androidTestImplementation(platform(libs.androidx.compose.bom))
    androidTestImplementation(libs.androidx.compose.ui.test.junit4)
}

/**
 * Checks that the debug tooling (docs/指示文_Android_デバッグ.md, 3) is not in the release APK:
 * no "CardScanDebug" log tag, no debug overlay / debug image input classes or strings.
 * Run: ./gradlew :sample-app:verifyReleaseHasNoDebugTooling
 */
val verifyReleaseHasNoDebugTooling by tasks.registering {
    group = "verification"
    description = "Fails if debug-only scan tooling is present in the release APK."
    dependsOn("assembleRelease")
    val apkDir = layout.buildDirectory.dir("outputs/apk/release")
    doLast {
        val apk = apkDir.get().asFile.listFiles { f -> f.extension == "apk" }?.firstOrNull()
            ?: throw GradleException("release APK not found in ${apkDir.get().asFile}")
        val forbidden = listOf(
            "CardScanDebug",
            "DebugTestCardBitmapGenerator",
            "DebugMlKitImageScanner",
            "OCRの文字(Debug)",
            "デバッグ設定(Debug)",
            "読み取り方を選ぶ（Debug）",
            "番号の帯の決め方（2段は",
            "前処理の中身（浮き出しは",
            "番号の型（4-4-4-4 など）の切り替え",
            "おすすめの設定にする",
            "画質の確認（悪いフレームは読まずに待つ）",
            "浮き出し文字の前処理を比べる",
            "露出補正（銀の文字が白飛び",
            "getPaymentCardRecognitionIntent FAILED",
        )
        val found = mutableListOf<String>()
        ZipFile(apk).use { zip ->
            zip.entries().asSequence()
                .filter { it.name.endsWith(".dex") }
                .forEach { entry ->
                    // Dex string table is MUTF-8: equal to UTF-8 for these strings.
                    val text = String(zip.getInputStream(entry).readBytes(), Charsets.UTF_8)
                    forbidden.filter { text.contains(it) }.forEach { found += "${entry.name}: $it" }
                }
        }
        if (found.isNotEmpty()) {
            throw GradleException("Debug tooling found in release APK ${apk.name}:\n" + found.joinToString("\n"))
        }
        println("verifyReleaseHasNoDebugTooling: OK (${apk.name}, checked ${forbidden.size} markers)")
    }
}

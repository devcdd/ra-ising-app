plugins {
    alias(libs.plugins.android.application)
    alias(libs.plugins.kotlin.android)
}

fun prop(name: String): String =
    providers.gradleProperty(name).orNull ?: error("gradle.properties에 $name 값이 없습니다")

val releaseStoreFile = providers.gradleProperty("RAISING_RELEASE_STORE_FILE").orNull

android {
    namespace = "com.raisingapp"
    compileSdk = 36
    buildToolsVersion = "36.0.0"

    defaultConfig {
        applicationId = "com.raisingapp"
        minSdk = 24
        targetSdk = 36
        versionName = prop("RAISING_VERSION_NAME")
        versionCode = prop("RAISING_VERSION_CODE").toInt()

        buildConfigField("String", "KAKAO_NATIVE_APP_KEY", "\"${prop("KAKAO_NATIVE_APP_KEY")}\"")
        manifestPlaceholders["kakaoNativeAppKey"] = prop("KAKAO_NATIVE_APP_KEY")
        manifestPlaceholders["naverMapClientId"] = prop("NAVER_MAP_CLIENT_ID")
    }

    signingConfigs {
        getByName("debug") {
            storeFile = file("debug.keystore")
            storePassword = "android"
            keyAlias = "androiddebugkey"
            keyPassword = "android"
        }
        if (releaseStoreFile != null) {
            create("release") {
                storeFile = file(releaseStoreFile)
                storePassword = prop("RAISING_RELEASE_STORE_PASSWORD")
                keyAlias = prop("RAISING_RELEASE_KEY_ALIAS")
                keyPassword = prop("RAISING_RELEASE_KEY_PASSWORD")
            }
        }
    }

    buildTypes {
        debug {
            signingConfig = signingConfigs.getByName("debug")
            buildConfigField("String", "WEB_URL", "\"${prop("RAISING_WEB_URL_DEBUG")}\"")
        }
        release {
            signingConfig = signingConfigs.findByName("release")
            isMinifyEnabled = false
            buildConfigField("String", "WEB_URL", "\"${prop("RAISING_WEB_URL_RELEASE")}\"")
        }
    }

    buildFeatures {
        buildConfig = true
    }

    compileOptions {
        sourceCompatibility = JavaVersion.VERSION_17
        targetCompatibility = JavaVersion.VERSION_17
    }
}

kotlin {
    jvmToolchain(17)
}

// 시작 스크립트와 로딩 Lottie는 iOS 앱과 같이 쓰는 파일이라 복사본을 두지 않고 빌드 때 가져온다.
abstract class CopySharedAssets : DefaultTask() {
    @get:InputFile
    @get:PathSensitive(PathSensitivity.NONE)
    abstract val bootstrap: RegularFileProperty

    @get:InputFile
    @get:PathSensitive(PathSensitivity.NONE)
    abstract val loading: RegularFileProperty

    @get:OutputDirectory
    abstract val outputDir: DirectoryProperty

    @TaskAction
    fun copy() {
        val out = outputDir.get().asFile
        out.deleteRecursively()
        out.mkdirs()
        bootstrap.get().asFile.copyTo(out.resolve("bootstrap.js"))
        loading.get().asFile.copyTo(out.resolve("loading.json"))
    }
}

val repoRoot = rootProject.layout.projectDirectory.dir("../..")

androidComponents {
    onVariants { variant ->
        val copyTask = tasks.register<CopySharedAssets>("copy${variant.name.replaceFirstChar { it.uppercase() }}SharedAssets") {
            bootstrap.set(repoRoot.file("assets/bridge/bootstrap.js"))
            loading.set(repoRoot.file("assets/loading/loading.json"))
        }
        variant.sources.assets?.addGeneratedSourceDirectory(copyTask, CopySharedAssets::outputDir)
    }
}

dependencies {
    implementation(libs.androidx.core.ktx)
    implementation(libs.androidx.appcompat)
    implementation(libs.androidx.activity.ktx)
    implementation(libs.androidx.webkit)
    implementation(libs.androidx.splashscreen)
    implementation(libs.androidx.browser)
    implementation(libs.material)
    implementation(libs.play.services.location)
    implementation(libs.play.review.ktx)
    implementation(libs.lottie)
    implementation(libs.kakao.share)
    implementation(libs.naver.map)
}

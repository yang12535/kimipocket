import java.util.Properties

plugins {
    id("com.android.application")
    id("org.jetbrains.kotlin.android")
}

android {
    namespace = "com.kimbox"
    compileSdk = 35

    defaultConfig {
        applicationId = "com.kimbox"
        minSdk = 26
        // targetSdk 压到 28：规避高版本 Android 对应用私有目录 exec 的限制
        // （与 Termux 同款策略；本应用只走侧载，不受 Play 的 targetSdk 要求约束）
        targetSdk = 28
        versionCode = 18
        versionName = "0.6.0"

        val ciName = providers.gradleProperty("kimipocketCiVersionName").orNull
        val ciCode = providers.gradleProperty("kimipocketCiVersionCode").orNull
        if (ciName != null || ciCode != null) {
            val code = requireNotNull(ciCode?.toIntOrNull()) { "CI versionCode must be an integer" }
            require(code > requireNotNull(versionCode) && code <= 2_100_000_000) {
                "CI versionCode must exceed the base versionCode"
            }
            val prefix = "$versionName-ci-"
            require(ciName != null && ciName.startsWith(prefix) &&
                ciName.removePrefix(prefix).matches(Regex("[0-9a-f]{12}\\+$code"))) {
                "CI versionName must include the base version, commit SHA and versionCode"
            }
            versionName = ciName
            versionCode = code
        }
    }

    aaptOptions {
        noCompress += "pkg"
    }

    // 签名参数放 android/signing.properties（已 gitignore），没有该文件时 release 不签名
    val signProps = Properties()
    val signPropsFile = rootProject.file("signing.properties")
    if (signPropsFile.exists()) signPropsFile.inputStream().use { signProps.load(it) }

    signingConfigs {
        if (signProps.getProperty("storeFile") != null) {
            create("release") {
                storeFile = rootProject.file(signProps.getProperty("storeFile"))
                storePassword = signProps.getProperty("storePassword")
                keyAlias = signProps.getProperty("keyAlias")
                keyPassword = signProps.getProperty("keyPassword")
            }
        }
    }

    buildTypes {
        release {
            isMinifyEnabled = false
            signingConfigs.findByName("release")?.let { signingConfig = it }
        }
    }

    lint {
        // targetSdk 28 是刻意为之（见 defaultConfig 注释），不是疏漏
        disable += "ExpiredTargetSdkVersion"
        // 基线实测 0 errors（warnings 只减不增），开启 error 级阻断配合最小 CI 门禁
        abortOnError = true
    }

    testOptions {
        unitTests.isIncludeAndroidResources = true
    }

    compileOptions {
        sourceCompatibility = JavaVersion.VERSION_17
        targetCompatibility = JavaVersion.VERSION_17
    }

    kotlinOptions {
        jvmTarget = "17"
    }
}

dependencies {
    implementation("org.apache.commons:commons-compress:1.27.1")
    implementation("com.squareup.okhttp3:okhttp:4.12.0")
    testImplementation("junit:junit:4.13.2")
    testImplementation("org.json:json:20240303")
    testImplementation("com.squareup.okhttp3:mockwebserver:4.12.0")
    testImplementation("org.robolectric:robolectric:4.14.1")
}

// Small app-owned fixes are shipped separately; installing them must not erase apt packages.
val runtimePatches by tasks.registering(Sync::class) {
    from(rootProject.file("../runtime/hooks"))
    into(layout.buildDirectory.dir("generated/runtimePatches/runtime-patches"))
}
android.sourceSets["main"].assets.srcDir(layout.buildDirectory.dir("generated/runtimePatches"))
tasks.named("preBuild").configure { dependsOn(runtimePatches) }

// Robolectric 单测统一 JVM 内存与 android-all 仓库；可选夹具/输出路径属性透传到测试 JVM
tasks.withType<org.gradle.api.tasks.testing.Test>().configureEach {
    maxHeapSize = "1g"
    // 与 settings.gradle.kts 一致走 Google 官方 Maven Central 镜像，规避共享 CI IP 直连 repo.maven.apache.org 触发限流
    systemProperty("robolectric.dependency.repo.url", "https://maven-central.storage-download.googleapis.com/maven2")
    for (prop in listOf("kimipocket.wechat12.dir", "kimipocket.wechat12.outDir", "kimipocket.extraSamplesDir", "kimipocket.uiPreviewOutDir")) {
        System.getProperty(prop)?.let { systemProperty(prop, it) }
    }
}

// ── P2-6 运行时资产完整性门禁（仅 release 打包路径）─────────────────
// 干净源码缺 runtime.pkg / kimihome.pkg 或哈希不符时拒绝打出壳 release APK；
// 仅挂 preReleaseBuild，不影响 testDebugUnitTest / lintDebug / assembleDebug。
val allowMissingRuntimeAssets = providers.gradleProperty("allowMissingRuntimeAssets")
    .map(String::toBoolean).getOrElse(false)
val verifyReleaseRuntimeAssets by tasks.registering(Exec::class) {
    val script = rootProject.file("../runtime/verify-assets.sh")
    val manifest = rootProject.file("../runtime/runtime.sha256")
    val assetsDir = file("src/main/assets")
    val cmd = mutableListOf("bash", script.absolutePath, assetsDir.absolutePath, manifest.absolutePath)
    if (allowMissingRuntimeAssets) cmd.add("--allow-missing-only")
    commandLine(cmd)
    doFirst {
        if (allowMissingRuntimeAssets) {
            logger.warn("!! 警告: -PallowMissingRuntimeAssets=true 仅放行缺失的 .pkg（仍严格拒绝存在但哈希错误的包）；缺包产物不可分发给用户！")
        }
    }
}
tasks.matching { it.name == "preReleaseBuild" }.configureEach { dependsOn(verifyReleaseRuntimeAssets) }

// 单测核对 APK 内 runtime.sha256 与仓库 runtime/runtime.sha256 字节一致（显式路径，不依赖工作目录）
tasks.withType<org.gradle.api.tasks.testing.Test>().configureEach {
    systemProperty("kimipocket.repoRuntimeManifest", rootProject.file("../runtime/runtime.sha256").absolutePath)
    systemProperty("kimipocket.baselinePackagesAsset", rootProject.file("app/src/main/assets/baseline-packages.json").absolutePath)
    systemProperty("kimipocket.runtimeBuildSnapshot", rootProject.file("../runtime/build-input-snapshot.json").absolutePath)
    systemProperty("kimipocket.stagingHomeDir", rootProject.file("../runtime/staging-home").absolutePath)
}

// 上游兼容补丁独立放在 upstream-compat/，官方修复后按该目录 README 整目录拆除。
val upstreamCompat = rootProject.file("../upstream-compat")
android.sourceSets.getByName("main").apply {
    java.srcDir(upstreamCompat.resolve("android"))
    assets.srcDir(upstreamCompat.resolve("assets"))
}
android.sourceSets.getByName("test").java.srcDir(upstreamCompat.resolve("tests"))

import java.io.File
import java.net.URI

plugins {
    id("com.android.application")
    id("org.jetbrains.kotlin.plugin.compose")
    id("org.jetbrains.kotlin.plugin.serialization")
}

val fastBuild = providers.gradleProperty("fastBuild").orNull == "true"
val traceLoggingOverride = providers.gradleProperty("traceLogging").orNull?.let { value ->
    require(value == "true" || value == "false") {
        "traceLogging must be true or false"
    }
    value.toBoolean()
}
val diagnosticIntakeUrl = providers.gradleProperty("diagnosticIntakeUrl")
    .orElse("https://reports.eza.dpdns.org/v1/reports")
val diagnosticIntakeUri = URI(diagnosticIntakeUrl.get())
require(
    diagnosticIntakeUri.scheme == "https" &&
        !diagnosticIntakeUri.host.isNullOrBlank() &&
        diagnosticIntakeUri.userInfo == null &&
        diagnosticIntakeUri.query == null &&
        diagnosticIntakeUri.fragment == null
) {
    "diagnosticIntakeUrl must be an HTTPS URL without embedded credentials"
}

val signingKeystoreFile = providers.environmentVariable("SIGNING_KEYSTORE_FILE").orNull
val signingStorePassword = providers.environmentVariable("SIGNING_STORE_PASSWORD").orNull
val signingKeyAlias = providers.environmentVariable("SIGNING_KEY_ALIAS").orNull
val signingKeyPassword = providers.environmentVariable("SIGNING_KEY_PASSWORD").orNull
val releaseSigningConfigured = listOf(
    signingKeystoreFile,
    signingStorePassword,
    signingKeyAlias,
    signingKeyPassword
).all { !it.isNullOrBlank() }

// 签名 guard(Bridge 同款,issue #68 #9):请求 release 产物任务而正式签名未配置时,
// 配置期直接失败——绝不走 buildTypes 的 debug 签名回退,产出"伪正式版"。
// 本地构建 release 请先配置 SIGNING_KEYSTORE_FILE / SIGNING_STORE_PASSWORD /
// SIGNING_KEY_ALIAS / SIGNING_KEY_PASSWORD;仅跑测试或 debug 构建不受影响。
val releaseArtifactRequested = gradle.startParameter.taskNames.any {
    Regex("(?i)(^|:)(assemble|bundle|lint)release$").containsMatchIn(it)
}
if (releaseArtifactRequested && !releaseSigningConfigured) {
    throw GradleException(
        "release artifact task requested but SIGNING_* env is not configured; " +
            "refusing to produce a debug-signed release. Configure signing or use assembleDebug."
    )
}

// 关于页「使用帮助」的文案来源:仓库根 FAQ.md(受私有生成源管理,不在仓库内另存副本),
// 构建期拷贝进 assets,保证 APK 内内容与 docs 侧单一来源一致。
// 注意:AGP 9 的 SourceSet API 拒绝 Provider(任务输出)作为源目录,因此这里注册普通
// 目录并显式声明「assets 合并任务依赖拷贝任务」,顺序由下方 tasks.matching 保证。
val faqAssetOutputDir = layout.buildDirectory.dir("generated/faqAssets")

val copyFaqAsset = tasks.register<Copy>("copyFaqAsset") {
    from(rootProject.file("FAQ.md"))
    into(faqAssetOutputDir)
}

android {
    namespace = "com.eza.hyperglow"
    compileSdk = 37
    // Compose 1.13 要求 API 37.1,Miuix 0.9.5 的 AAR 以 API 37.2 为目标;
    // 只抬编译面,targetSdk 仍保持 37,不改变运行时行为。
    compileSdkMinor = 2

    defaultConfig {
        // LSPosed 模块仓库按 applicationId(应用包名)索引。
        // 原包名 com.eza.hyperglow 已被原作者占用，CN+ 独立版改用此包名发布。
        // 代码包路径/namespace 保留 com.eza.hyperglow，组件相对名与 import 均无需改动。
        applicationId = "com.aodianjun.hyperglow.cnplus"
        minSdk = 33
        targetSdk = 37
        versionCode = 303
        versionName = "0.4.3"
        testInstrumentationRunner = "androidx.test.runner.AndroidJUnitRunner"
        buildConfigField(
            "String",
            "DIAGNOSTIC_INTAKE_URL",
            "\"$diagnosticIntakeUri\""
        )
    }

    signingConfigs {
        if (releaseSigningConfigured) {
            create("release") {
                storeFile = file(requireNotNull(signingKeystoreFile))
                storePassword = requireNotNull(signingStorePassword)
                keyAlias = requireNotNull(signingKeyAlias)
                keyPassword = requireNotNull(signingKeyPassword)
            }
        }
        // 固定调试签名密钥(keystore 已入库):保证多机与 CI 的调试包签名一致,更新时可覆盖安装。
        // 口令不进仓库(安全门禁要求):从环境变量 HYPERGLOW_DEBUG_STORE_PASSWORD 读取
        // (非机密值,与仓库内 keystore 配套,见 docs/CONTRIBUTING.md);未配置时不创建该
        // 签名配置,debug 构建回退 AGP 默认调试签名(仅影响本地调试包之间的覆盖安装)。
        // 注意: 不能命名为 "debug"(AGP 已自动创建同名配置)。
        val debugKeystore = file("keystore/hyperglow-dbg.jks")
        val debugStorePassword = providers.environmentVariable("HYPERGLOW_DEBUG_STORE_PASSWORD").orNull
        if (debugKeystore.exists() && !debugStorePassword.isNullOrBlank()) {
            create("hyperglowDebug") {
                storeFile = debugKeystore
                storePassword = debugStorePassword
                keyAlias = "hyperglow"
                keyPassword = debugStorePassword
            }
        }
    }

    buildTypes {
        debug {
            // 优先使用正式签名:CI release job 中 release 与 debug 使用同一正式密钥,
            // 使 release 版可直接覆盖已安装的 debug 版(签名一致才能覆盖安装)。
            // 其次固定调试签名(设置了 HYPERGLOW_DEBUG_STORE_PASSWORD 时),保证多机签名一致。
            // 两者都没有时不赋值——保留 AGP 默认调试签名(本机可安装),不产出无签名包。
            val preferredSigning = signingConfigs.findByName("release")
                ?: signingConfigs.findByName("hyperglowDebug")
            if (preferredSigning != null) signingConfig = preferredSigning
            buildConfigField(
                "boolean",
                "TRACE_LOGGING_AVAILABLE",
                (traceLoggingOverride ?: true).toString()
            )
        }
        // -PfastBuild=true skips R8 for local iteration; the APK stays release-signed and
        // non-debuggable, and the normal release build keeps full minification.
        release {
            isMinifyEnabled = !fastBuild
            signingConfigs.findByName("release")?.let { signingConfig = it }
            buildConfigField(
                "boolean",
                "TRACE_LOGGING_AVAILABLE",
                (traceLoggingOverride ?: true).toString()
            )
            proguardFiles(
                getDefaultProguardFile("proguard-android-optimize.txt"),
                "proguard-rules.pro"
            )
        }
    }

    lint {
        // Local fast builds skip lintVital: it ran on every source edit and dominated the
        // incremental loop. Full release builds keep the release lint gate.
        checkReleaseBuilds = !fastBuild
    }

    compileOptions {
        // miuix 0.9.5 的产物编译在 JVM target 21:NavDisplay 的 entry/rememberNavBackStack 等
        // inline API 会把库字节码内联进调用方,目标不一致时 Kotlin 报
        // "Cannot inline bytecode built with JVM target 21 into bytecode that is being built
        // with JVM target 17"。应用因此与 miuix 对齐到 21(CI 用 JDK 21,D8/R8 支持 class file 65)。
        sourceCompatibility = JavaVersion.VERSION_21
        targetCompatibility = JavaVersion.VERSION_21
    }

    buildFeatures {
        aidl = true
        buildConfig = true
        compose = true
    }

kotlin {
    compilerOptions {
        jvmTarget.set(org.jetbrains.kotlin.gradle.dsl.JvmTarget.JVM_21)
    }
}

    sourceSets {
        getByName("main") {
            assets.directories.add(faqAssetOutputDir.get().asFile.absolutePath)
        }
    }
}

// assets 合并任务(merge<Variant>Assets)与 lint 任务都必须先看到 copyFaqAsset 的产物:
// lint 的 generate<Variant>Lint*ReportModel 同样把 assets 源目录列为任务输入,漏声明会在
// release job 的 lintVital 阶段触发 Gradle 9 的隐式依赖校验失败(PR #164 合并 run 实证)。
tasks.matching { task ->
    (task.name.startsWith("merge") && task.name.endsWith("Assets")) ||
        task.name.contains("lint", ignoreCase = true)
}.configureEach {
    dependsOn(copyFaqAsset)
}

dependencies {
    // HyperLyric 插件 API(FQCN 兼容):App 直接实现宿主侧接口,同时插件 dex 经
    // parent ClassLoader 按同名类链接。必须 implementation(打进宿主 APK)。
    implementation(project(":plugins:api"))
    implementation("androidx.core:core-ktx:1.17.0")
    implementation("androidx.activity:activity-compose:1.12.4")
    val composeBom = platform("androidx.compose:compose-bom:2026.11.01")
    implementation(composeBom)
    implementation("androidx.compose.animation:animation")
    implementation("androidx.compose.ui:ui")
    implementation("androidx.compose.ui:ui-tooling-preview")
    implementation("top.yukonga.miuix.kmp:miuix-ui-android:0.9.5-rc06")
    // 可变符号图标:AppIcons 从这里取图标并转成静态 ImageVector。
    implementation("top.yukonga.miuix.kmp:miuix-icons-symbol-android:0.9.5-rc06")
    implementation("top.yukonga.miuix.kmp:miuix-preference-android:0.9.5-rc06")
    // 背景生效时顶栏的渐变模糊(backdrop 渐进式纹理模糊,RuntimeShader 路径需 API 33+,与 minSdk 一致)。
    implementation("top.yukonga.miuix.kmp:miuix-blur-android:0.9.5-rc06")
    // 玻璃渲染原语:EdgeStroke / GlassShape / GlassStyle(0.9.5 起从 blur.highlight 迁移过来)。
    implementation("top.yukonga.miuix.kmp:miuix-material-android:0.9.5-rc06")
    // 官方玻璃组件:GlassNavigationBar / GlassSegmentedTabRow 等,材质由本项目的调参映射后传入。
    implementation("top.yukonga.miuix.kmp:miuix-glass-android:0.9.5-rc06")
    // 连续圆角(超椭圆):玻璃胶囊/分段的轮廓与裁剪共用同一 Path,避免圆弧折角。
    implementation("top.yukonga.miuix.kmp:miuix-squircle-android:0.9.5-rc06")
    // miuix-nav:连续栈深度导航运行时,承载 App 内界面返回栈;系统预测性返回手势按 1:1
    // 跟手驱动转场(NavDisplay 内置 PredictiveBackHandler,经 androidx.navigationevent 接入)。
    implementation("top.yukonga.miuix.kmp:miuix-nav-android:0.9.5-rc06")
    implementation("org.jetbrains.kotlinx:kotlinx-coroutines-android:1.9.0")
    implementation("org.jetbrains.kotlinx:kotlinx-serialization-json:1.10.0")
    // HyperMusicCover 的歌词解析器（Apache-2.0）：TTML/LRC/YRC/QRC/KRC/Lyricify 统一进 AutoParser。
    // 纯 Kotlin/JVM，无 Android 依赖，不进入 SystemUI 的 hook 路径。
    implementation("com.mocharealm.accompanist:lyrics-core:0.4.7")
    // DexKit — dynamic symbol resolution for Xiaomi symbols that get renamed across ROM
    // versions. Brought in by the 2885511 sync; used only under the optional DexKit arm of
    // SymbolResolver (bundled reflection stays the fast path).
    implementation("org.luckypray:dexkit:2.3.1")
    // lyricon subscriber SDK — consumes lyrics from lyricon's central service
    // (Xposed-injected into com.android.systemui). Transitively pulls in
    // io.github.proify.lyricon.lyric:model (the Song/RichLyricLine model).
    implementation("io.github.proify.lyricon:subscriber:0.1.85")
    // 内嵌 Lyricon Central（Apache-2.0）：无独立 Lyricon 模块时由 SystemUI 侧承担 Central，
    // 现有 Lyricon Provider 与外部 Central 均兼容（独立 Central 优先，探测不到才启用内置）。
    implementation("io.github.proify.lyricon:central:0.1.85")
    // SuperLyricApi — Binder-based receiver for lyrics published by the SuperLyric
    // Xposed module (com.hchen.superlyricapi: SuperLyricHelper / ISuperLyricReceiver).
    // 3.7 起支持全量歌词包（allLyrics/currentLyricIndex/duration/position/lyricId）与
    // 行级 translation/secondary；旧版模块（≤3.4）的逐行包在新 jar 下仍按旧语义解析。
    implementation("com.github.HChenX:SuperLyricApi:4.0")
    // LyricInfo needs no dependency: it injects lyrics into MediaSession metadata
    // (MediaMetadata.extras.lyricInfo, elrc format), consumed via MediaSessionManager.
    compileOnly("io.github.libxposed:api:102.0.0")
    // LSPosed 服务连接与 Remote Preferences/Files：Provider Pack 由 App 进程写入、目标音乐 App 进程读取。
    implementation("io.github.libxposed:service:102.0.0")
    // Ed25519 Provider Pack 验签（HLE 同款 BouncyCastle，避免依赖各 ROM 的 JCE 实现差异）。
    implementation("org.bouncycastle:bcprov-jdk18on:1.81")
    debugImplementation("androidx.compose.ui:ui-tooling")
    testImplementation("junit:junit:4.13.2")
    // Robolectric: 用于依赖 Android 框架(Binder/PackageManager)的桥接层单测。
    testImplementation("org.robolectric:robolectric:4.16.1")
}

/**
 * 本机构建产物加 p0/p1... 序号:assemble 完成后把默认 app-<variant>.apk 另存到
 * outputs/apk/labeled/,编号只增不减,历史 APK 不会被 AGP 清输出目录时删掉。
 * CI 仍从默认目录按 *.apk 查找,不受影响。
 */
fun registerApkSuffixTask(variant: String) {
    val outputDir = layout.buildDirectory.dir("outputs/apk/$variant")
    val labeledDir = layout.buildDirectory.dir("outputs/apk/labeled")
    val suffixTask = tasks.register("suffix${variant.replaceFirstChar { it.uppercase() }}Apk") {
        doLast {
            val folder = outputDir.get().asFile
            if (!folder.isDirectory) return@doLast
            val source = folder.listFiles { file ->
                file.isFile && file.extension == "apk" && !file.name.contains("-p")
            }?.maxByOrNull { it.lastModified() } ?: return@doLast
            val labeled = labeledDir.get().asFile.apply { mkdirs() }
            val pattern = Regex("""^app-$variant-p(\d+)\.apk$""")
            val next = labeled.listFiles().orEmpty()
                .mapNotNull { pattern.matchEntire(it.name)?.groupValues?.get(1)?.toIntOrNull() }
                .maxOrNull()?.plus(1) ?: 0
            val target = File(labeled, "app-$variant-p$next.apk")
            source.copyTo(target, overwrite = false)
            println("APK -> ${target.absolutePath}")
        }
    }
    tasks.matching { it.name == "assemble${variant.replaceFirstChar { it.uppercase() }}" }
        .configureEach { finalizedBy(suffixTask) }
}

registerApkSuffixTask("debug")
registerApkSuffixTask("release")

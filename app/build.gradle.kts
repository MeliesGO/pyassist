plugins {
    id("com.android.application")
    id("org.jetbrains.kotlin.android")
    id("org.jetbrains.kotlin.plugin.compose")
    id("com.google.devtools.ksp")
    id("com.google.dagger.hilt.android")
    id("com.chaquo.python") version "16.0.0"
    kotlin("plugin.serialization")
}

// MiMo API Key 不再从 local.properties 注入 BuildConfig 烧进 APK（P0 安全热修），
// 仅由用户在设置页配置存 prefs；未配置时 Python 侧 mimo_tts 提示去设置页配置。

android {
    namespace = "com.pyassist"
    compileSdk = 35
    defaultConfig {
        applicationId = "com.pyassist"
        minSdk = 26
        targetSdk = 34
        versionCode = 1
        versionName = "0.1.0"
        ndk { abiFilters += setOf("arm64-v8a", "armeabi-v7a", "x86_64") }
        // zvec 官方预编译库仅 arm64：CMake 目标只编 arm64-v8a，其余 ABI 无 zvec_jni（运行时降级 memdb）
        externalNativeBuild {
            cmake {
                abiFilters += setOf("arm64-v8a")
            }
        }
        vectorDrawables { useSupportLibrary = true }
    }
    packaging {
        jniLibs {
            // OcrLibrary AAR 与 sherpa-onnx AAR 仅在 x86 目录撞 libonnxruntime.so
            // （sherpa 的 arm64/armeabi-v7a/x86_64 为静态链接、无独立 .so），真机只用 arm64，
            // x86 仅模拟器用，pickFirst 取 OcrLibrary 侧即可。
            pickFirsts += "lib/x86/libonnxruntime.so"
        }
    }
    buildFeatures {
        compose = true
        buildConfig = true
    }
    compileOptions {
        sourceCompatibility = JavaVersion.VERSION_17
        targetCompatibility = JavaVersion.VERSION_17
        isCoreLibraryDesugaringEnabled = true
    }
    packaging {
        jniLibs.excludes += setOf("META-INF/**")
    }
    // zvec JNI shim（预编译 libzvec_c_api.so 在 src/main/jniLibs/arm64-v8a/，不入库，见 cpp/CMakeLists.txt 注释）
    externalNativeBuild {
        cmake {
            path = file("src/main/cpp/CMakeLists.txt")
        }
    }
}

chaquopy {
    defaultConfig {
        version = "3.11"
        pip {
            install("requests")
            install("beautifulsoup4")
            install("croniter")
            // ⚠️ 文档外决策（Step 6）：Chaquopy 运行时不自带 pip，施工文档的 pip_manager.py
            // `import pip` 会直接 ModuleNotFoundError。把 pip 本体作为纯 Python 包打进 App，
            // 运行时才能执行 pip install。锁 24.3.1（含 pip._internal.cli.main.main 入口）。
            install("pip==24.3.1")
        }
    }
}

// 本 Step（Step 0）只需 Compose 基础依赖 + desugar；Hilt/KSP 插件先声明。
// ⚠️ 偏离文档：Hilt Gradle 插件 2.51.1 在缺少 hilt-android 依赖时直接配置失败（不是警告），
// 故将锁定表中的 Hilt 依赖从 Step 1 提前到本步加入（版本不变，仍按 Part 1.3）。
dependencies {
    implementation(platform("androidx.compose:compose-bom:2025.10.01"))
    implementation("androidx.compose.ui:ui")
    implementation("androidx.compose.ui:ui-tooling-preview")
    implementation("androidx.compose.material3:material3")
    // BOM 2025.10 起 icons 不再被 material3 传递：显式钉在最后发布版 1.7.8（纯 ImageVector 常量，无版本敏感逻辑）
    implementation("androidx.compose.material:material-icons-core:1.7.8")
    implementation("androidx.activity:activity-compose:1.10.1")
    // 液态玻璃改造：底栏材质引擎（vibrancy + blur + lens 边缘折射），替代 Haze。
    // ⚠️ 新增依赖（用户批准 2026-09）：backdrop 要求 Kotlin≥2.2.21 + Compose≥1.9.4，工具链已对齐
    implementation("io.github.kyant0:backdrop:1.0.0")

    // Step 2：导航 + ViewModel
    implementation("androidx.navigation:navigation-compose:2.8.5")
    implementation("androidx.lifecycle:lifecycle-viewmodel-compose:2.8.7")
    // ⚠️ 文档外决策：@HiltViewModel 需要 hilt-navigation-compose（锁定表未列出），用与 Hilt 2.51.1 配套的 1.2.0
    implementation("androidx.hilt:hilt-navigation-compose:1.2.0")

    implementation("com.google.dagger:hilt-android:2.57.2")
    ksp("com.google.dagger:hilt-android-compiler:2.57.2")

    implementation("androidx.room:room-runtime:2.7.2")
    implementation("androidx.room:room-ktx:2.7.2")
    ksp("androidx.room:room-compiler:2.7.2")

    implementation("org.jetbrains.kotlinx:kotlinx-serialization-json:1.7.3")

    // Web IDE：主进程内嵌 Ktor 服务器托管 Monaco + WS 实时日志（端口 8766）
    // ⚠️ 版本纪律声明（新增依赖）：io.ktor:ktor-server-core/cio/websockets 统一锁 2.3.12
    // （Ktor 2.3.x 最后一个稳定修补版，Kotlin 1.9.23 编译，与项目 Kotlin 2.1 兼容，
    //  不触发 Hilt 2.51.1 的 metadata 上限问题；Ktor 3.x 需 Kotlin 2.x 生态验证，不冒进）
    implementation("io.ktor:ktor-server-core:2.3.12")
    implementation("io.ktor:ktor-server-cio:2.3.12")
    implementation("io.ktor:ktor-server-websockets:2.3.12")
    // Ktor Client：WebSocket 客户端（远程桌面端双向通信）
    implementation("io.ktor:ktor-client-core:2.3.12")
    implementation("io.ktor:ktor-client-cio:2.3.12")
    implementation("io.ktor:ktor-client-websockets:2.3.12")

    // Step 9：定时触发器省电模式（WorkManager 周期任务，版本按 Part 1.3 锁定表）
    implementation("androidx.work:work-runtime-ktx:2.10.0")

    // Step 3：sora-editor
    // ⚠️ 版本纪律声明（Step 8）：io.github.rosemoe:editor/language-textmate:0.24.4（方案 A 新坐标）
    // 于 2026-07-29 被上游同版本号重新发布，新构件用 Kotlin 2.2.21 编译（类 metadata 2.2.0 +
    // kotlin-stdlib {strictly 2.2.21} 约束），Hilt 2.51.1 的注解处理器最高只支持 metadata 2.1.0，
    // hiltJavaCompileDebug 构建失败（与本次代码改动无关，排除 stdlib 也无法绕过类 metadata）。
    // 处置：按 Part 1.3「sora-editor 专项」fallback 方案 B 换旧坐标：
    //   io.github.rosemoe:editor(-bom):0.24.4 → io.github.Rosemoe.sora-editor:editor/language-textmate:0.23.6
    //   原因：旧坐标构件不可变、用旧版 Kotlin 编译，metadata 兼容；所用 API 面两个版本一致。
    implementation("io.github.Rosemoe.sora-editor:editor:0.23.6")
    implementation("io.github.Rosemoe.sora-editor:language-textmate:0.23.6")

    coreLibraryDesugaring("com.android.tools:desugar_jdk_libs:2.1.4")

    // YAML 解析（脚本 UI 面板定义）
    implementation("org.yaml:snakeyaml:2.2")

    // 文件预览：图片加载（Coil）+ 音视频播放（ExoPlayer/Media3）
    implementation("io.coil-kt:coil-compose:2.7.0")
    implementation("androidx.media3:media3-exoplayer:1.5.1")
    implementation("androidx.media3:media3-ui:1.5.1")

    // 本地离线 OCR（pyext.vision.ocr/find_text/click_text，G2 云端视觉的本地补充）
    // ⚠️ 版本纪律声明（新增依赖，能力缺失新增；替换记录）：
    //   原方案 com.google.android.gms:play-services-mlkit-text-recognition-chinese:16.0.1 撤回——
    //   真机实测其"捆绑版"文字模型仍靠 Play 可选模块机制下发（APK 内无模型文件，无 GMS 环境
    //   报 "Waiting for the text optional module to be downloaded" 永不就绪），侧载+国行不可用。
    //   替换为 OcrLiteAndroidOnnx（RapidOCR 系 dbNet+CRNN，Apache-2.0）：GitHub Releases 预编译
    //   OcrLibrary-1.8.0-release.aar（自带 det/cls/rec 模型与 onnxruntime，全离线），放 app/libs
    //   本地引用，锁 v1.8.0。
    implementation(files("libs/OcrLibrary-1.8.0-release.aar"))

    // Step 16：sherpa-ONNX KWS 离线唤醒词引擎（Porcupine 注册需公司邮箱，零账号替代）
    // ⚠️ 版本纪律声明（新增依赖）：sherpa-onnx 不在 Maven Central，用 GitHub Releases 的
    //   sherpa-onnx-static-link-onnxruntime-1.13.4.aar（静态链接 onnxruntime 变体，少 .so 冲突面），
    //   放 app/libs 本地引用，锁 v1.13.4。
    implementation(files("libs/sherpa-onnx-1.13.4.aar"))

    // WebApp 容器 P2（JS 脚本一等公民）：原计划 quickjs-kt 引擎撤回——其稳定线（1.0.3+）
    // 要求 minCompileSdk=36 且用 Kotlin 2.3+ 编译（项目锁 2.1.0，metadata 不可读；alpha13 无中断 API）。
    // 改为零依赖方案：无头 WebView 即 JS 引擎（Chromium V8 全特性，destroy=硬杀，语义更强）。

    // 内置 Ubuntu 环境 P0 spike：Termux proot deb（ar 包）+ Ubuntu rootfs（tar.xz）解包。
    // ⚠️ 版本纪律声明（新增依赖，grep 全库仅有 java.util.zip 系 zip 解包，无 ar/tar/xz 可复用替代）：
    //   org.tukaani:xz:1.12 —— 纯 Java xz 解压（Maven Central 当前 release）
    //   org.apache.commons:commons-compress:1.28.0 —— ar(deb)/tar 解包（Maven Central 当前 release）
    implementation("org.tukaani:xz:1.12")
    implementation("org.apache.commons:commons-compress:1.28.0")

    // Shizuku 集成（改进方向 8，完全可选）：脚本 shell 级（uid 2000）命令执行，未装/未启动/未授权优雅缺席。
    // ⚠️ 版本纪律声明（新增依赖）：
    //   dev.rikka.shizuku:api:13.1.5 + dev.rikka.shizuku:provider:13.1.5 —— Maven Central 当前最新稳定
    //   （2023-09-21 发布，官方仓库 RikkaApps/Shizuku-API changelog 止于 13.1.5，上游已冻结）。
    //   provider 传递依赖 api；api 传递依赖 aidl+shared（IShizukuService/IRemoteProcess AIDL 桩）。
    //   注意：13.1.5 起 Shizuku.newProcess 为私有方法（官方规划移除但仍在），ShizukuBridge 经反射
    //   调用并对反射失败有结构化报错——钉死此版本勿升，升级必须先核对该方法仍存在。
    implementation("dev.rikka.shizuku:api:13.1.5")
    implementation("dev.rikka.shizuku:provider:13.1.5")

    debugImplementation("androidx.compose.ui:ui-tooling")

    // 核心链路加固 P0（docs/核心链路加固方案.md）：单元测试基建
    // ⚠️ 版本纪律声明（新增依赖，仅 testImplementation 不进 APK）：
    //   junit:junit:4.13.2 —— JUnit4 稳定版，AGP 8.7.3 单测标配
    //   kotlinx-coroutines-test:1.10.2 —— 协程测试（runTest/turbine 替代品），与 Kotlin 2.1.0 配套
    //   org.json:json:20231013 —— org.json 的 JVM 实现（android.jar 单测全是 not-mocked 桩；
    //     触发器/vdb 等纯逻辑测试要真 JSON 解析，与主代码 org.json 同 API 不同实现，仅测试用）
    testImplementation("junit:junit:4.13.2")
    testImplementation("org.jetbrains.kotlinx:kotlinx-coroutines-test:1.10.2")
    testImplementation("org.json:json:20231013")
}

import org.jetbrains.compose.desktop.application.dsl.TargetFormat

plugins {
    kotlin("jvm") version "2.5.0"
    id("org.jetbrains.kotlin.plugin.compose") version "2.5.0"
    id("org.jetbrains.compose") version "1.13.0"
}

group = "com.handemu.connect"
version = "0.2.0"

kotlin {
    jvmToolchain(21)
}

// 与 miuix 官方 example 保持同一套版本，避免 Compose 运行时与组件库错配
val miuixVersion = "0.9.5-rc06"

dependencies {
    implementation(compose.desktop.currentOs)
    implementation("top.yukonga.miuix.kmp:miuix-ui:$miuixVersion")
    implementation("top.yukonga.miuix.kmp:miuix-window:$miuixVersion")
    implementation("top.yukonga.miuix.kmp:miuix-icons-symbol:$miuixVersion")
    // 与 Android 端共用同一套 JSON 语义（org.json），端口协议代码时字段名零改动
    implementation("org.json:json:20240303")
    // 纯 Java 的 H.264 解码：手机端推的是 scrcpy 的裸 H.264，
    // 不引 FFmpeg 原生库，安装包不会平白多两百多兆
    // 解码改用 FFmpeg：手机端编码器输出 High Profile（SPS 67 64），
    // jcodec 对这条路径内部状态会直接崩（this.data is null），
    // 换成 FFmpeg 后任意 profile / 分辨率都能出图，且手机端不用改参数、不用重装。
    implementation("org.bytedeco:javacv:1.5.11")
    implementation("org.bytedeco:ffmpeg:7.1-1.5.11")
    implementation("org.bytedeco:javacpp:1.5.11")
    runtimeOnly("org.bytedeco:ffmpeg:7.1-1.5.11:linux-x86_64")
    runtimeOnly("org.bytedeco:javacpp:1.5.11:linux-x86_64")
    runtimeOnly("org.bytedeco:ffmpeg:7.1-1.5.11:windows-x86_64")
    runtimeOnly("org.bytedeco:javacpp:1.5.11:windows-x86_64")
}

// 版本号与构建号编进程序，更新检查靠它比对；CI 用 -PbuildNumber=${{github.run_number}} 注入
val buildInfoDir = layout.buildDirectory.dir("generated/buildinfo")
val generateBuildInfo = tasks.register("generateBuildInfo") {
    val outDir = buildInfoDir
    val ver = version.toString()
    val build = (project.findProperty("buildNumber") as String? ?: "0").toIntOrNull() ?: 0
    outputs.dir(outDir)
    doLast {
        val file = outDir.get().asFile.resolve("BuildInfo.kt")
        file.parentFile.mkdirs()
        file.writeText(
            "package core\n\n" +
                "/** 由构建脚本生成，不要手改。 */\n" +
                "object BuildInfo {\n" +
                "    const val VERSION = \"$ver\"\n" +
                "    const val BUILD = $build\n" +
                "}\n",
        )
    }
}
kotlin.sourceSets["main"].kotlin.srcDir(buildInfoDir)
tasks.named("compileKotlin") { dependsOn(generateBuildInfo) }

compose.desktop {
    application {
        // 关掉 release 的 ProGuard：
        // Compose 插件默认会给 release 分发包跑一遍 ProGuard 再看产物，
        // 它自带的 ProGuard 版本读不了 JDK 21 的 class 文件（major 65），
        // 任务直接 exit 1 且不打印原因，历史上三个版本的安装包都是卡在这一步。
        // 我们不做混淆，去掉它可以少一个必炸的环节。
        buildTypes.release.proguard {
            isEnabled = false
        }
        mainClass = "ui.MainKt"
        jvmArgs += listOf(
            "--enable-native-access=ALL-UNNAMED",
            "-Dskiko.rendering.windows.direct3DSynchronousLiveResize=true",
        )
        nativeDistributions {
            // resources/common/** 会被放进安装包的 app 目录：
            // CI 把编好的 demulink.dll 拷到 resources/common/native/，运行时按该路径加载
            appResourcesRootDir.set(project.layout.projectDirectory.dir("resources"))
            // 只产「免安装目录」(app-image)：真正的安装程序交给 Inno Setup 打，
            // 因为 jpackage 的向导里加不了「开机自启」这种自定义勾选项。
            targetFormats(TargetFormat.AppImage)
            packageName = "DemuConnect"
            packageVersion = "0.2.0"
            windows {
                menu = true
                shortcut = true
                menuGroup = "Demu"
            }
        }
    }
}
// 互通自测：两个引擎在本机真实互连，验证配对码、确认、链路、信息、剪贴板
tasks.register<JavaExec>("selfTest") {
    group = "verification"
    mainClass.set("core.SelfTestKt")
    classpath = sourceSets["main"].runtimeClasspath
    // 本机出口有中间人代理时需要额外信任库；CI/生产环境不设这个变量
    System.getenv("DEMU_TRUSTSTORE")?.let {
        jvmArgs("-Djavax.net.ssl.trustStore=$it", "-Djavax.net.ssl.trustStorePassword=changeit")
    }
}

tasks.register("printCp") {
    doLast { println(sourceSets["main"].runtimeClasspath.asPath) }
}

// 远程诊断：无界面登录账号并真实拨号，把 USB / 局域网 / iroh 三段结果分开打印
tasks.register<JavaExec>("diagnose") {
    group = "verification"
    mainClass.set("tools.DiagnoseKt")
    classpath = sourceSets["main"].runtimeClasspath
    System.getenv("DEMU_TRUSTSTORE")?.let {
        jvmArgs("-Djavax.net.ssl.trustStore=$it", "-Djavax.net.ssl.trustStorePassword=changeit")
    }
}
// 端到端功能验证：连上后真的抓画面、下发控制指令，确认不是只有"在线"两个字
tasks.register<JavaExec>("e2e") {
    group = "verification"
    mainClass.set("tools.E2EKt")
    classpath = sourceSets["main"].runtimeClasspath
    System.getenv("DEMU_TRUSTSTORE")?.let {
        jvmArgs("-Djavax.net.ssl.trustStore=$it", "-Djavax.net.ssl.trustStorePassword=changeit")
    }
}
tasks.register<JavaExec>("selfcheck") {
    group = "verification"
    mainClass.set("tools.SelfCheckRunKt")
    classpath = sourceSets["main"].runtimeClasspath
    jvmArgs("--enable-native-access=ALL-UNNAMED")
    System.getenv("DEMU_TRUSTSTORE")?.let {
        jvmArgs("-Djavax.net.ssl.trustStore=$it", "-Djavax.net.ssl.trustStorePassword=changeit")
    }
}
tasks.register<JavaExec>("irohProbe") {
    group = "verification"
    mainClass.set("core.IrohProbeKt")
    classpath = sourceSets["main"].runtimeClasspath
    args = (project.findProperty("probeArgs") as String? ?: "serve").split(" ")
    jvmArgs("--enable-native-access=ALL-UNNAMED")
}

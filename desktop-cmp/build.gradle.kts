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
}

compose.desktop {
    application {
        mainClass = "ui.MainKt"
        jvmArgs += listOf(
            "--enable-native-access=ALL-UNNAMED",
            "-Dskiko.rendering.windows.direct3DSynchronousLiveResize=true",
        )
        nativeDistributions {
            targetFormats(TargetFormat.Msi, TargetFormat.Exe)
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
}

tasks.register("printCp") {
    doLast { println(sourceSets["main"].runtimeClasspath.asPath) }
}

// 本机/CI 验证原生库：iroh 端点能否起来、通道字节流能否回环
tasks.register<JavaExec>("irohProbe") {
    group = "verification"
    mainClass.set("core.IrohProbeKt")
    classpath = sourceSets["main"].runtimeClasspath
    args = (project.findProperty("probeArgs") as String? ?: "serve").split(" ")
    jvmArgs("--enable-native-access=ALL-UNNAMED")
}

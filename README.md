# DemuConnect（Demu 互联）

> **应用图标（唯一指定）**：蓝色弥散底 + 白色循环双箭头，母版在 [`assets/brand/app-icon-1536.png`](assets/brand/app-icon-1536.png)。
> Android、Windows、macOS、iOS、Web/PWA **全部使用这一张**，各端已按平台规范导出，别再自绘或换别的图标。详见 [`assets/brand/README.md`](assets/brand/README.md)。

跨 Android、桌面端与网页端的个人设备互联工具：文件互传、剪贴板互贴、屏幕与开关控制、短信转发/反向发送、远程拨号、摄像头互看。UI 采用 Xiaomi HyperOS 风格（Miuix / Compose Multiplatform），云端可选接入 Demu 账户体系。

## 文档

- [可行性分析](docs/01-可行性分析.md)
- [项目大纲](docs/02-项目大纲.md)
- [旧版盘点与差距](docs/03-旧版盘点与差距.md)
- [迁移风险评估](docs/04-迁移风险评估.md)
- [功能清单与权限矩阵](docs/05-功能清单与权限矩阵.md)
- [媒体互通设计（A 主设备 / B 被控设备）](docs/06-媒体互通设计.md)
- [系统级媒体注入方案（Root + LSPosed）](docs/07-系统级媒体注入方案.md)
- [参考项目分析：Kitea（云鸢）](docs/08-参考项目-Kitea.md)
- [连接模型与 NAT 穿透设计](docs/09-连接模型与NAT穿透.md)
- [SMSForwarder 转发实现原理](docs/10-SMS转发实现原理.md)
- [UI 方案：底部柔光玻璃与页面](docs/11-UI方案-底部柔光玻璃与页面.md)

## 技术栈

- Kotlin 2.x + Compose Multiplatform
- Miuix（HyperOS 风格组件库）：`miuix-ui` / `miuix-preference` / `miuix-icons` / `miuix-blur` / `miuix-nav`
- Ktor 3、SQLDelight、kotlinx.serialization、Koin
- Android 特权三档：Root（libsu）/ Shizuku / 普通（MediaProjection + Accessibility）
- 桌面：Compose Desktop + JavaCV(FFmpeg)
- Web：Compose Wasm + WebCodecs
- 云：Cloudflare Workers + Durable Objects + D1 + R2 + Pages（可选）

## 目录规划

```
composeApp/   CMP 三端入口
core/         协议、加密、模型、发现、传输、存储
feature/      文件/剪贴板/远程/短信/通话/摄像头/设备
platform/     android(root/shizuku/normal)、desktop、wasm
cloud/        worker、durable、D1 schema、protocol（TS 侧）
design/       MIUIX 规范与设计令牌
assets/       品牌与 PWA 图标
docs/         设计与协议文档
```

## 当前实现（UI v0.1）

Android 端 UI 骨架已完成并可编译：

- 三 Tab：首页 / 设备 / 设置；底部为贴底全宽柔光玻璃（非悬浮胶囊）。
- 首页：连接状态、路径徽标、快捷入口、最近转发。
- 设备：设备列表、配对入口、设备详情、能力授权、短信转发规则页（假数据）。
- 设置：**账户卡置顶**，其后为设备与授权、短信默认设置、权限、外观、关于。
- 全部页面使用 Miuix 组件；`minSdk 24`（Android 7.0+），`compileSdk 37`。
- 底部导航样式：Android 13+ 可选“柔光玻璃”（真实背景模糊）、“悬浮”、“默认”；Android 13 以下自动隐藏“柔光玻璃”，只保留“悬浮 / 默认”，不会加载 blur 相关类。

构建：

```bash
JAVA_HOME=/path/to/jdk21 ANDROID_HOME=/path/to/Android/Sdk \
  gradle :app:assembleDebug
```

产物：`app/build/outputs/apk/debug/app-debug.apk`；压缩后的预览版为 `dist/DemuConnect-0.1.2-ui.apk`（约 1 MB，debug 签名，Android 7.0+ 可直接安装）。

## 状态

v0.3 UI 先行：方案文档 01~11 已完成；Android UI 骨架 v0.1 已跑通编译。下一步接入 Demu 账户登录、真实配对、短信转发规则引擎。

> 旧仓库 `demu-connect` 保留只读，不再新增分支；后续开发以本仓库为准。

## 说明

- 本项目面向个人自有设备互联，短信/通话能力仅用于本人设备，不提供群发或营销用途。
- 短信、通话等敏感权限受应用商店政策限制，发布以 GitHub Release / 酷安等 sideload 渠道为主。
- 内嵌 scrcpy-server（Apache-2.0）时将在“关于”页保留其版权与 NOTICE。

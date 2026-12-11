# DemuConnect 桌面端（Windows）

Compose Multiplatform + **官方 Miuix 组件**实现的 Windows 客户端，与 Android 端用同一套配对/链路协议。

## 为什么是这一套

上一版是 Electron（`../desktop`），协议跑通了但界面是 CSS 复刻 Miuix，不算真组件。这一版换成：

- **UI**：`compose-miuix-ui/miuix` 0.9.5-rc06 —— `miuix-ui` / `miuix-window` / `miuix-icons-symbol`
  - 大标题随滚动收起：`TopAppBar(expandable = true, largeTitle = …)`，组件原生行为
  - 窗口标题栏：`MiuixWindow`（`miuix-window`），Windows 上直接用系统 Mica/Acrylic 材质
  - 开关、卡片、分段控件全部是 Miuix 原生实现，没有自绘
- **协议**：Kotlin 直接复用 Android 端的 `java.security` 实现（ECDH P-256 / HKDF / HMAC / ECDSA），
  字段名与消息类型逐字对齐，所以手机端无需改动

## 玻璃效果的做法

选的是「静态玻璃」：窗口背景用 Windows 系统材质（`MiuixWindowBackgroundType.Acrylic` → `Mica` 回退），
**不做逐帧模糊**。Miuix 的 `miuix-glass` 是每帧重绘模糊，动画时单核能到 5–15%；
静态材质在空载时接近 0，视觉上仍然是系统级的磨砂玻璃。

## 已实现

| 能力 | 状态 |
| --- | --- |
| UDP 47821 局域网发现（2 秒一次广播） | ✅ |
| 配对：ECDH → 6 位码 → 双向 HMAC 确认 | ✅ |
| 链路握手：LINK_HELLO / CHALLENGE / AUTH / OK 双向验签 | ✅ |
| 3 秒 PING、15 秒 INFO_REQ 心跳与设备信息 | ✅ |
| 剪贴板双向同步（800ms 轮询 + CLIPBOARD_SET） | ✅ |
| 拒绝未配对设备冒充（id 与公钥必须同时命中） | ✅ |
| 文件传输（FILE_OFFER / STREAM_REQ / SHA-256 校验） | ⏳ 下一步 |
| 屏幕镜像 / 远程控制 / 短信 | ⏳ 未做 |
| iroh 跨网直连 | ⏳ 需 Rust sidecar |

## 构建

```bash
cd desktop-cmp
./gradlew selfTest                 # 两个引擎真实互连，11 项断言
./gradlew run                      # 本机运行
./gradlew packageReleaseDistributionForCurrentOS   # 当前系统装包
```

Windows 的 MSI/EXE 由 `.github/workflows/desktop-cmp.yml` 在 `windows-latest` 上产出——
jpackage 不支持交叉编译，Linux 上打不出 Windows 安装包。

## 数据位置

- Windows：`%APPDATA%\DemuConnect\identity.json` 与 `peers.json`
- 其它系统：`~/.demuconnect/`

身份私钥只存在本地，配对码由两台设备各自算出，服务器（中继）看不到。

## 传输与账号（0.2.0）

- **局域网优先**：同一 Wi-Fi 下走自建 UDP 发现 + TCP 链路，延迟最低。
- **跨网走 iroh**：不在同一网络时按 node id 拨号，打洞成功是直连，失败回落中继；
  界面在设备行直接标「iroh 直连 / iroh 中继」。
- **一条链路两种传输**：链路层抽象成「一对字节流 + 一个关闭动作」，
  TCP 与 iroh 通道共用同一套 JSON 握手（LINK_HELLO / CHALLENGE / AUTH / OK）。
- **账号同步设备**：登录 account.handemu.com 后，配对成功的设备自动推到账号下，
  换台电脑登录同一账号即可看到设备列表（只同步名字/公钥/最近地址，不同步私钥与内容）。

原生内核在 `native/`（Rust + iroh），桌面端通过同包同名的 `NativeLink` 复用同一份
JNI 实现；Windows 的 `demulink.dll` 由 CI 在 windows-latest 编译后打进安装包的
`app/native/` 目录。

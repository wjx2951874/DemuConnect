# 参考项目分析：Kitea（云鸢）

> 分析日期：2026-11-13
> 官网：http://kitea.suto.top/
> 仓库：https://gitee.com/sutoliu/kitea
> 版本：v0.8.5（module versionCode 89）

## 一、它是什么

Kitea 是运行在 Android 设备上的**单机网页远程控制台**，用 Rust 编写：

- Android 端以 **Magisk 模块**形式安装，`service.sh` 开机 `nohup` 启动 `kitea` 二进制（root 身份）。
- 另有一个 `com.suto.kitea` APK（minSdk 28，targetSdk 37），带 `kitead` 守护进程，支持 **Shizuku**（`moe.shizuku.manager.permission.API_V23`）免 Root 部署。
- 控制端**不用装软件**，浏览器打开 `http://设备IP:8888` 即可。
- 支持公网 IPv4/IPv6 直连、DDNS、内网穿透；v0.8.2 起增加 Windows 支持。

## 二、功能（页面 + 二进制核实）

| 模块 | 能力 |
|---|---|
| 信息 | 型号、系统、CPU、内存、存储、电池、温度、网络速率、趋势图 |
| 屏幕 | 实时画面、远程点击/滑动、键盘输入、息屏控制、保持唤醒、画质/码率选择 |
| 文件 | 浏览 `/sdcard`，上传/下载/移动/复制/删除/多选/属性 |
| 进程 | 列表、按内存/CPU 排序、结束进程 |
| 终端 | 浏览器内执行 shell（PTY） |
| WebDAV | 把设备存储挂成网盘，支持只读、独立密码 |
| 站点 | 改标题、改密码、模块管理、HTTPS/自签证书、端口修改、自动登出、登录失败锁定 |

**没有**：设备剪贴板同步、短信/通知、摄像头、麦克风、多设备配对、账户体系、跨网中继、端到端加密。

## 三、关键技术发现（从二进制字符串推断）

Kitea 的屏幕能力**就是内嵌 scrcpy-server**：

```
/data/local/tmp/kitea-scrcpy-server.jar
/system/bin/app_process ... com.genymobile.scrcpy.Server 4.1
  log_level=error
  audio=false
  control=true
  video_codec_options=i-frame-interval=1
  tunnel_forward=true
  send_device_meta=false
  send_dummy_byte=false
  cleanup=true
  stay_awake=true
```

其余技术点：

- Rust 异步运行时（tokio）+ axum 路由 + WebSocket 控制通道。
- 前端 WebCodecs 解码（需 HTTPS），MSE 兼容模式兜底；支持 H.264、码率/帧率切换。
- 密码哈希用 Argon2，支持登录失败锁定、自动登出。
- 自签证书、TLS 热更新、HTTP/2。
- WebDAV 自己实现（PROPFIND/MKCOL/LOCK/UNLOCK 等）。
- 输入走 `/system/bin/input`（tap/swipe/keyevent/text），屏幕截图走 `/system/bin/screencap`。
- 模块更新走 `/api/modules/toggle` + Gitee 上的 `Kitea.json`。

## 四、和 DemuConnect 的差距

| 能力 | Kitea | DemuConnect 目标 |
|---|---|---|
| 实时屏幕 + 控制 | ✅（scrcpy 引擎） | ✅ |
| 文件传输 | 浏览器上传/下载 + WebDAV | 设备间 P2P 传输、断点续传 |
| 剪贴板互贴 | ❌（只有网页复制） | ✅ |
| 短信转发/反向发送 | ❌ | ✅ |
| 通知镜像/回复 | ❌ | ✅ |
| 摄像头/麦克风互用 | ❌（`audio=false`，无相机模块） | ✅（应用内 + Root 注入） |
| 多设备配对/授权/审计 | ❌（单密码） | ✅ |
| Demu 账户/收费/跨网中继 | ❌ | ✅ |
| 端到端加密 | ❌（密码 + 可选 TLS） | ✅ |
| UI | 自制 Web 前端 | Miuix 三端 |
| 开源许可 | **GPL-3.0** | 闭源收费 |

## 五、许可与可用性（重要）

- 仓库 `LICENSE` 是 **GPL-3.0**。
- 但仓库里**没有源码**，只有 `LICENSE`、`README`、`modules_update/`（APK + Magisk zip + 二进制）。
- 这意味着：
  1. 你**不能**把它的代码/二进制合进闭源收费项目——GPL-3.0 有传染性。
  2. 它实际上也没给你可读的源码，无法“参考实现再改”。
  3. 想学它的架构，只能从二进制字符串和公开文档反推；想用同类能力，应该直接用上游 **scrcpy（Apache-2.0）**，而不是 Kitea。

## 六、能借鉴什么、不能借鉴什么

**可以借鉴的思路（不复制代码）**

1. 单二进制 + 内嵌 Web 服务 + 浏览器客户端，零客户端安装。
2. 直接用 scrcpy-server 做屏幕采集与输入注入，自己不重造 H.264/协议。
3. WebCodecs 优先、MSE 兜底，HTTPS 才能开 WebCodecs。
4. 设备端守护进程用 root/Shizuku 启动，前台 App 只做安装/配置/状态。
5. WebDAV 作为“文件浏览”的轻量补充（但你的主线是设备间传输，不是网盘）。
6. 密码 Argon2 + 失败锁定 + 自签证书 + 自动登出，是最低安全线。

**不能借鉴**

1. GPL-3.0 代码/二进制，不能进闭源项目。
2. 单密码模型——你要的是设备配对 + 分级授权 + 审计。
3. 它的 Web 前端（自制 UI），与 Miuix 规范不兼容。
4. `audio=false` 的取舍——你反而需要音频回传（B 扬声器 → A），应该开 `audio=true` 或自研音频通道。

## 七、对 DemuConnect 的结论

1. **它证明了 scrcpy 路线可行**：在设备上以 root/Shizuku 启动 scrcpy-server，浏览器 WebCodecs 解码，能做到低延迟投屏 + 控制。
2. **它没有证明“A 的摄像头/麦克风给 B 用”可行**：Kitea 连音频都关了，更没有虚拟摄像头/麦克风注入。这块仍然必须走 LSPosed/虚拟 HAL。
3. **它是个单机控制台，不是多设备互联产品**：配对、账户、短信、剪贴板、跨网中继，全是空白。
4. **正确姿势**：用上游 scrcpy（Apache-2.0）做屏幕/输入/音频回传；用自研 `DemuMedia` 做 A→B 的摄像头/麦克风；用 Miuix 做 UI；Kitea 只当“可行性证据 + UX 参考”。

一句话：**Kitea 是一个做得很完整的“单机网页远控”，但它不是 DemuConnect 的竞品，也不是可复用的代码库；它最大的价值是证明 scrcpy 引擎在 Android 上跑得通。**

# Demu 互联 · Windows 桌面端

DemuConnect 的 Windows 客户端。与 Android 端共用同一套配对与链路协议，可以直接和现有的手机 App 配对、传文件、双向同步剪贴板。

## 当前能做什么

- **局域网自动发现**：UDP 47821 广播，打开就能看到同一 Wi-Fi 下的手机
- **配对**：双向 ECDH 协商出 6 位码，两端数字一致才落库保存
- **信任链路**：ECDSA 双向签名握手，断线自动重连
- **文件传输**：拖拽发送，多段校验，SHA-256 完整性验证，支持中文名与重名自动改名
- **剪贴板同步**：电脑复制 → 手机可用；手机复制 → 电脑直接粘贴（可关闭）
- **设备信息**：电量、充电状态、网络类型实时显示
- **跨网中继**：不在同一局域网时可经中继连接（设置里开启）
- **系统托盘**：关闭窗口默认收进托盘，保持在线

## 还没做

| 功能 | 状态 | 说明 |
| --- | --- | --- |
| 屏幕镜像 / 远程控制 | 未实现 | 需要 scrcpy 的 H.264 流解码，属于下一阶段 |
| iroh 直连 | 未实现 | 见下方「关于 iroh」 |
| 短信 / 通话 | 未实现 | 桌面端价值低于手机端，排在屏幕之后 |

## 关于 iroh

参考项目 [nectarlink](https://github.com/thtbee/nectarlink) 用 Rust + iroh 做传输，证明了一件事：iroh 能解决「换网不断线」和「跨网打洞」这两个自建 TCP/UDP 的老大难。

但这个能力**不能从 JS 侧直接拿到**：iroh 是 Rust 库，没有可用的 Node 绑定。要让桌面端也走 iroh，必须额外带一个 Rust sidecar 可执行文件，由它跑 iroh 端点，再通过本地回环把数据转给 Electron。

所以这里是分两步走：

1. **当前版本**：走 Android 端已经在跑的 TCP/UDP 链路。这套链路在 Android 0.1.x 里仍是主路径，桌面端接上去就能用，不需要等手机端改造。
2. **下一阶段**：加 Rust sidecar（`iroh` 1.x），复用手机端 `NativeLink` 的四路通道约定（0 控制 / 1 屏幕 / 2 文件 / 3 短信），把传输换成 iroh。届时不改 UI，只换传输实现。

引擎里的 `link.js` 已经把「一条链路 = 一个 send/onMessage 接口」抽象好了，接 iroh 时新增一个实现即可，不动上层业务。

## 协议要点（改代码前必读）

与 `app/src/main/kotlin/com/handemu/connect/pairing/` 严格对齐：

| 环节 | 内容 |
| --- | --- |
| 发现 | UDP 47821 广播 `{type:"identity", id, name, pub, port, port6, ip6}`，每 2 秒一次 |
| 配对 | `PAIR_REQ{epub,nonce}` → `PAIR_RESP{epub,nonce}` → 两端各自算 6 位码 → `PAIR_CONFIRM{mac}` |
| 配对码 | `HKDF(ECDH共享密钥, salt=nonceA+nonceB, info="demu-pair-code", 4字节) % 1e6` |
| 链路 | `LINK_HELLO{nonceA}` → `LINK_CHALLENGE{nonceB}` → `LINK_AUTH{sign("link:A:B")}` → `LINK_OK{sign("link-ok:A:B")}` |
| 心跳 | 每 3 秒 `PING` / `PONG`，每 15 秒 `INFO_REQ` |
| 剪贴板 | `CLIPBOARD_SET{text,sentAt}`，接收侧校验自己是否授予了 `clipboard` |
| 文件 | `FILE_OFFER` → `FILE_ACCEPT` → `FILE_STREAM_REQ{token}` → 裸 TCP `FILE_DATA_CONNECT{start,end}` → `DATA_OK2` → `FILE_DONE{sha256}` → `FILE_COMPLETE` |

两个容易踩的坑，代码里都有注释：

1. **控制连接必须自己维护行缓冲**。握手应答和后续消息常落在同一个 TCP 段里，一次性读取会把后面的消息吞掉。
2. **数据连接的握手行之后紧跟二进制**，绝不能用带缓冲的行读取器去读，否则首包视频/文件数据会丢。实现是「读到换行，剩余字节 `unshift` 回 socket」。

## 开发与构建

```bash
cd desktop
npm install
npm start          # 开发运行
npm test           # 协议联通测试（两个引擎实例互连，不需要图形界面）
npm run pack:win   # 打 Windows x64 便携版到 dist/
```

协议测试覆盖：配对码一致性、双向确认、链路建立、设备信息、双向剪贴板、2MB 文件传输 + SHA-256 校验。这套测试不依赖 Electron，可以在无桌面的服务器上跑，用来防止改协议时把兼容性改坏。

## 目录

```
src/main/protocol/   协议层（纯 Node，无 Electron 依赖）
  crypto.js          身份、ECDH、HKDF、签名
  store.js           身份 / 已配对设备 / 权限落盘
  lines.js           TCP 行协议（带缓冲的读流）
  discovery.js       UDP 局域网发现
  link.js            信任链路握手与会话
  files.js           文件传输（控制面 + 数据面）
  relay.js           跨网中继
  engine.js          把以上串起来，对 UI 暴露事件
src/main/index.js    窗口、托盘、剪贴板轮询、IPC
src/renderer/        界面（Miuix 风格）
test/                协议联通测试
```
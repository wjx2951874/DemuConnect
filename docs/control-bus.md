# 控制总线（通道 0）

桌面端和手机端之间的控制指令全部走**同一条流**（iroh 通道 0 / 局域网链路 socket），
一条 JSON 一行，靠 `type` 区分。**加功能不改连接层，也不新增流。**

只有三类大流量才单独开流：屏幕画面（1）、文件（2）、短信（3），屏幕输入（4）。

## 控制端 → 被控端

| type | 字段 | 说明 |
|---|---|---|
| `SYS_REQ` | — | 拉一次完整状态，被控端回 `SYS_STATE` |
| `SYS_SET` | `key`, `value` | 下发一项设置，被控端执行后回 `SYS_STATE` |
| `SYS_SCAN` | — | 扫描附近 Wi-Fi，被控端回 `SYS_WIFI` |
| `SYS_APPS` | — | 拉已安装应用，被控端回 `SYS_APPS_RES` |
| `INFO_REQ` | — | 拉设备信息，回 `INFO_RES` |
| `PING` | — | 心跳，回 `PONG` |
| `CLIPBOARD_SET` | `text` | 同步剪贴板 |

### SYS_SET 的 key

| key | value | 说明 |
|---|---|---|
| `brightness` | 0–255 | 屏幕亮度 |
| `brightness_auto` | 0/1 | 自动亮度 |
| `vol_up` / `vol_down` | 1 | 音量加/减一档 |
| `vol_mute` | 1 | 静音开关 |
| `volume` | 0–max | 直接设定音量 |
| `lock` | 1 | 锁屏 |
| `screenshot` | 1 | 截图 |
| `screen_off` / `screen_on` | 1 | 熄屏/亮屏 |
| `dnd` | 0/1 | 勿扰 |
| `rotate` | 0/1 | 自动旋转 |
| `timeout` | 毫秒 | 息屏时间 |
| `wifi` / `data` / `bt` / `airplane` / `location` | 0/1 | 各类开关 |
| `rr` | Hz | 峰值刷新率 |
| `density` | dpi | 显示密度 |
| `text` | 字符串 | 向当前输入框注入文字（仅 ASCII，中文走剪贴板） |
| `media_play` / `media_next` / `media_prev` | 1 | 媒体控制 |

## 被控端 → 控制端

`SYS_STATE` 字段：`dnd` `rotate` `brightness` `brmode` `timeout` `wifi` `data` `bt`
`airplane` `night` `powersave` `location` `volume` `volumeMax` `ssid` `ip` `fg`
`wifien` `dataActive` `roam` `rr` `fgpkg` `sizeW` `sizeH`；
拒绝时 `denied=true`，失败时 `error="…"`。

缺失字段表示该机型读不到，不要当成 false。

## 已接入 / 待接入

- 已接入（桌面端）：音量 ±、亮度 ±、截图、锁屏（控制页工具条）
- 已接入（桌面端「系统控制」面板）：勿扰、自动旋转、Wi-Fi/蓝牙/飞行模式开关、刷新率、文字注入、Wi-Fi 扫描、应用列表
- 协议已就绪、还没挂按钮：显示密度、媒体键、定时执行

手机端实现在 `app/.../system/SystemControlManager.kt`，桌面端在 `desktop-cmp/.../core/SystemRemote.kt`。
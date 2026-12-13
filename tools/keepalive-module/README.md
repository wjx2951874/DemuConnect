# Demu 后台保活模块

给 **常插电的被控端**（例如 Redmi Note 12 Turbo）用的 KernelSU / Magisk 模块。
目标是让 `com.handemu.connect` 在 MIUI/HyperOS 上不被省电策略掐掉，随时能接住对方的屏幕请求。

## 它做了什么

| 动作 | 命令 | 解决什么 |
|---|---|---|
| 加入 Doze 白名单 | `dumpsys deviceidle whitelist +pkg` | 息屏后不再被塞进维护窗口，收包不延迟 |
| 后台运行放行 | `appops RUN_IN_BACKGROUND / RUN_ANY_IN_BACKGROUND` | 后台不被系统限流 |
| 唤醒锁/前台服务放行 | `appops WAKE_LOCK / START_FOREGROUND` | 保活服务能一直挂着 |
| 自启放行 | `appops AUTO_START / BACKGROUND_START` | 开机、被杀后能自己回来 |
| 待机桶钉住 | `am set-standby-bucket ... active` | 不被降级成 rare/restricted 后冻结 |
| OOM 优先级 | `oom_score_adj = -1000` | 内存紧张时也不会被挑走 |

## 安装

1. 把 `DemuKeepalive-v1.0.zip` 放进手机；
2. KernelSU / Magisk → 模块 → 从本地安装 → 选中 zip；
3. 重启。

装完可以看日志：

```sh
su -c cat /data/local/tmp/demu_keepalive.log
```

## 注意

- **会让耗电上升**。这个模块的本质是"让系统别管它"，代价就是 App 想跑多久跑多久。只装常插电的那台。
- 只对 `com.handemu.connect` 生效，不碰其它 App。
- 卸载会自动回滚：撤白名单、appops 恢复 default、待机桶恢复 default。
- 不解决"App 自己心跳太频"的问题——那是代码层面的事，已由 0.1.221 的息屏降频处理。

## 文件

- `module.prop` — 模块信息
- `service.sh` — 开机后应用全部设置（后台运行，不阻塞启动）
- `customize.sh` — 安装时提示
- `uninstall.sh` — 卸载回滚

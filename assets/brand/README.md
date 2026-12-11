# 应用图标

这里放的是**当前正式图标**（王家鑫选定版：亮蓝弥散底 + 白色循环双箭头）。

| 文件 | 用途 |
| --- | --- |
| `app-icon-512.png` | 母版，512×512，各端都从这张导出 |
| `app-icon.ico` | Windows 桌面端 / 安装器，内含 256/128/64/48/32/16 六种尺寸 |
| `logo*.svg` | 更早的线稿版标识，只用于文档配图，**不要**再拿来做应用图标 |

## 各端取图规则

- **Android**：`app/src/main/res/mipmap-*/ic_launcher.png`（48/72/96/144/192）+ `mipmap-anydpi-v26/ic_launcher.xml` 自适应图标。改图标时同时更新这几档。
- **Windows 桌面端**：用 `app-icon.ico`。`desktop/src/assets/icon.ico` 与 `desktop-cmp/installer/app-icon.ico` 目前是旧版，需要替换成这里这份。
- **Web / PWA**：`assets/pwa/icon-192.svg`、`icon-512.svg`（内嵌同一张位图）。

## 注意

Android 的 `R.mipmap.ic_launcher` 在 8.0+ 会解析成自适应图标的 XML，**不能**直接喂给 `painterResource` 或 `setSmallIcon`，会崩。代码里已改成运行时读取 Drawable 转位图，通知栏用单独的 `drawable/ic_stat_demu.xml` 单色剪影。

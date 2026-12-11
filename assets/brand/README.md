# 应用图标（唯一指定）

**这就是 Demu 互联要用的那一个图标。** 设计由王家鑫选定：蓝色弥散渐变底 + 白色 3D 循环双箭头。

所有平台的所有构建 —— **Android、Windows、macOS、iOS、Web/PWA** —— 都必须用这张图导出的版本，不要再自绘、不要用生成式模型另做一版、也不要沿用更早的线稿 logo。

## 母版

| 文件 | 说明 |
| --- | --- |
| `app-icon-1536.png` | **唯一母版**，1536×1536，四角已抠成透明（圆角半径约 18.4%） |
| `app-icon-512.png` / `-256.png` | 从母版缩出的通用尺寸，给文档、商店页用 |

## 各端导出结果

| 平台 | 文件 | 规格 |
| --- | --- | --- |
| Android | `app/src/main/res/mipmap-{mdpi,hdpi,xhdpi,xxhdpi,xxxhdpi}/ic_launcher.png` | 48 / 72 / 96 / 144 / 192 |
| Android 自适应 | `mipmap-*/ic_launcher_foreground.png` + `ic_launcher_background.png` | 前景 72/108 安全区，背景纯色 `#3E85F4` |
| Windows | `app-icon.ico`，以及 `desktop/src/assets/icon.ico`、`desktop-cmp/installer/app-icon.ico` | 256/128/64/48/32/16 |
| macOS | `app-icon.icns` | 16~1024 全尺寸 |
| iOS | `ios/AppIcon-*.png` + `ios/Contents.json` | 20@2x~1024，直接拖进 Assets.xcassets |
| Web / PWA | `assets/pwa/icon-192.svg`、`icon-512.svg` | 内嵌同一位图 |
| 桌面运行期 | `desktop/src/assets/icon.png` / `icon-256.png` / `tray.png` | 512 / 256 / 64 |

## 换图标时怎么改

1. 换掉 `app-icon-1536.png`（保持 1536×1536、圆角透明）；
2. 按上表重新导出，尺寸别自己改；
3. 同步 `assets/pwa/icon-*.svg`（内嵌 base64）；
4. 提交时在 commit message 里写明「图标更新」，避免各端漂移。

## 踩过的坑

Android 的 `R.mipmap.ic_launcher` 在 8.0+ 解析成自适应图标的 XML，**不能**直接喂 `painterResource` 或 `setSmallIcon`，否则运行时崩（`Bad notification for startForeground`）。代码里已改成运行时读 Drawable 转位图；通知栏单独用 `app/src/main/res/drawable/ic_stat_demu.xml` 单色剪影。

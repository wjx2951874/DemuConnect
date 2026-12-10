# Demu scrcpy 服务端扩展

基于官方 scrcpy v5.0.1（Apache-2.0）。官方许可保留在 `app/src/main/assets/screen/SCRCPY-LICENSE.txt`。

`control/` 中的三个文件覆盖官方服务端同名文件，增加 `TYPE_DEMUTOUCH_ACK=100`：服务端在 DOWN/UP 注入后返回 Android `InputManager` 是否接受事件，便于区分网络问题和系统拒绝注入。触摸包格式、pointer id、视频/音频/控制握手均保持官方 v5.0.1 协议。

复现构建：解包官方 v5.0.1 源码，将本目录 `control/*.java` 覆盖到 `server/src/main/java/com/genymobile/scrcpy/control/`，使用 Android SDK 构建 `:server:assembleRelease`，产物为 `server/build/outputs/apk/release/server-release-unsigned.apk`。将其作为应用内 `assets/screen/scrcpy-server-v5.0.1.jar`（scrcpy 服务端本身即为可直接由 app_process 加载的 APK）。

当前内嵌扩展服务端 SHA-256：`e7b407a8e6156f3dd81c59f9c11f3b14e3ca5365498f1acca20f9fce028c5885`。

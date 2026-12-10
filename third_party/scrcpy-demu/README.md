# Demu scrcpy 服务端扩展

基于官方 scrcpy v5.0.1（Apache-2.0）。官方许可保留在 `app/src/main/assets/screen/SCRCPY-LICENSE.txt`。

`control/` 中的三个文件以及 `Server.java` 覆盖官方服务端同名文件，增加 `TYPE_DEMUTOUCH_ACK=100`：服务端在 DOWN/UP 注入后返回 Android `InputManager` 是否接受事件，便于区分网络问题和系统拒绝注入。KernelSU 下先实测并切换 shell SELinux 域，再遵循官方逻辑切换 uid=2000，完整复刻 ADB shell 身份；普通 Shizuku 行为不变。KernelSU 启动前会实际探测 shell SELinux 域；注入失败日志包含 uid、SELinux、display 和坐标。触摸包格式、pointer id、视频/音频/控制握手均保持官方 v5.0.1 协议。`Server.java` 在 root 启动时保留 root，避免 HyperOS 对降为 shell 后的注入返回 false；普通 Shizuku shell 启动不受影响。

复现构建：解包官方 v5.0.1 源码，将本目录 `control/*.java` 覆盖到 `server/src/main/java/com/genymobile/scrcpy/control/`，并将 `Server.java` 覆盖到 `server/src/main/java/com/genymobile/scrcpy/Server.java`，使用 Android SDK 构建 `:server:assembleRelease`，产物为 `server/build/outputs/apk/release/server-release-unsigned.apk`。将其作为应用内 `assets/screen/scrcpy-server-v5.0.1.jar`（scrcpy 服务端本身即为可直接由 app_process 加载的 APK）。

当前内嵌扩展服务端 SHA-256：`05f1e16a5718bb86a744c426840fd123c8cf24286ea20a1c7a35dd3fbbe5e29e`。

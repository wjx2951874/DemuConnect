#!/system/bin/sh
# 卸载模块时把动过的系统状态还原，免得留下一个"永远不被省电"的漏网 App。
PKG=com.handemu.connect
dumpsys deviceidle whitelist -$PKG >/dev/null 2>&1
for op in RUN_IN_BACKGROUND RUN_ANY_IN_BACKGROUND WAKE_LOCK START_FOREGROUND \
          AUTO_START BACKGROUND_START BOOT_COMPLETED; do
  cmd appops set $PKG $op default >/dev/null 2>&1
done
am set-standby-bucket $PKG default >/dev/null 2>&1
echo "demu keepalive removed"

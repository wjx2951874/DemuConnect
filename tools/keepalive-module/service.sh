#!/system/bin/sh
# Demu 后台保活：开机后把 com.handemu.connect 从系统的省电链条里摘出来。
# 只在常插电的设备上装（比如被控端的 Redmi），普通手机装了会更费电。

MODDIR=${0%/*}
PKG=com.handemu.connect
LOG=/data/local/tmp/demu_keepalive.log

# 放到后台跑，别拖住其它模块的 service.sh
(
  : > "$LOG"
  echo "[$(date)] demu keepalive start" >> "$LOG"

  # 等系统服务就绪：cmd / dumpsys / am 这时候才可用
  i=0
  while [ "$(getprop sys.boot_completed)" != "1" ] && [ $i -lt 120 ]; do
    sleep 2
    i=$((i + 1))
  done
  sleep 8

  # 1) Doze 白名单：息屏后不再被塞进维护窗口延迟收包
  dumpsys deviceidle whitelist +$PKG >> "$LOG" 2>&1

  # 2) AppOps：后台运行、唤醒锁、前台服务、自启全部放行
  for op in RUN_IN_BACKGROUND RUN_ANY_IN_BACKGROUND WAKE_LOCK START_FOREGROUND \
            AUTO_START BACKGROUND_START BOOT_COMPLETED; do
    cmd appops set $PKG $op allow >> "$LOG" 2>&1
  done

  # 3) 应用待机桶钉在 active：不会被降级成 rare/restricted 后冻结
  am set-standby-bucket $PKG active >> "$LOG" 2>&1

  # 4) OOM 优先级：进程在就压到 -1000，低内存时也不会被挑走
  #    （只在已经存在的进程上生效，App 没启动时什么都不做）
  (
    while true; do
      for pid in $(pidof $PKG 2>/dev/null); do
        [ -d /proc/$pid ] && echo -1000 > /proc/$pid/oom_score_adj 2>/dev/null
      done
      sleep 60
    done
  ) &

  echo "[$(date)] demu keepalive applied" >> "$LOG"
) &

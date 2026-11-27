#!/system/bin/sh
# L1 开机引导 · 99-rd-boot.sh（安装到 /data/adb/service.d/）
# 职责：开机一次性 —— 等 boot_completed + sleep 30 -> 幂等补 appops -> setsid 拉 L2/L3 -> am 拉 APK
# 禁止写主循环（它是一次性脚本，§2.2）
set -u

DEPLOY_ROOT="/data/adb/rustdesk_watchdog"
CONFIG="$DEPLOY_ROOT/etc/config.env"
LOG="$DEPLOY_ROOT/log/boot.log"
RUN_DIR="$DEPLOY_ROOT/run"
L2_BIN="$DEPLOY_ROOT/bin/rd-watchdog.sh"
L3_BIN="$DEPLOY_ROOT/bin/rd-supervisor.sh"

mkdir -p "$RUN_DIR" "$DEPLOY_ROOT/log" 2>/dev/null
log() {
    local lvl="$1" ev="$2"; shift 2
    echo "$(date '+%Y-%m-%d %H:%M:%S')|$lvl|boot|$ev|$*" >> "$LOG"
    local sz; sz=$(wc -c < "$LOG" 2>/dev/null || echo 0)
    if [ "$sz" -gt 204800 ]; then mv "$LOG" "$LOG.1" 2>/dev/null; : > "$LOG"; fi
}

# 读配置（缺则用默认包名做 appops 幂等补，但不拉守护——配置缺失是部署问题）
RD_PKG="com.carriez.flutter_hbb"
WD_PKG="com.elsesky.rdwatchdog"
if [ -f "$CONFIG" ]; then
    . "$CONFIG"
    : "${RD_PKG:=com.carriez.flutter_hbb}"
fi

log INFO boot_start "rd=$RD_PKG wd=$WD_PKG"

# 1. 等开机完成
i=0
while [ "$(getprop sys.boot_completed 2>/dev/null)" != "1" ] && [ $i -lt 60 ]; do
    sleep 5
    i=$((i+1))
done
# 宽限 30s（避开开机风暴 §4.3-7）
sleep 30
log INFO boot_wait_done "boot_completed=$(getprop sys.boot_completed 2>/dev/null)"

# 2. 幂等补 appops（录屏授权 PROJECT_MEDIA，HR-4 幂等）
cmd appops set "$RD_PKG" PROJECT_MEDIA allow >/dev/null 2>&1
log INFO appops_set "op=PROJECT_MEDIA pkg=$RD_PKG rc=$?"

# 3. setsid 拉 L2（先判重）
if [ -f "$RUN_DIR/l2.pid" ]; then
    old=$(cat "$RUN_DIR/l2.pid" 2>/dev/null)
    if [ -n "$old" ] && kill -0 "$old" 2>/dev/null; then
        log INFO l2_already_running "pid=$old"
    else
        setsid sh "$L2_BIN" >/dev/null 2>&1 &
        log INFO l2_started
    fi
fi

# 4. setsid 拉 L3
if [ -f "$RUN_DIR/l3.pid" ]; then
    old=$(cat "$RUN_DIR/l3.pid" 2>/dev/null)
    if [ -n "$old" ] && kill -0 "$old" 2>/dev/null; then
        log INFO l3_already_running "pid=$old"
    else
        setsid sh "$L3_BIN" >/dev/null 2>&1 &
        log INFO l3_started
    fi
fi

# 5. 拉 APK 前台服务（root 保 APK 链路的开机入口）
am start-foreground-service -n "$WD_PKG/.WatchdogService" >/dev/null 2>&1
log INFO apk_start "rc=$?"

log INFO boot_done
exit 0

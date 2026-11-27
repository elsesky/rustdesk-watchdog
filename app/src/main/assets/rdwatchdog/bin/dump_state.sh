#!/system/bin/sh
# 故障取证 · dump_state.sh（只读，§2.2 取证脚本）
# 输出：RustDesk 进程 / 无障碍 / 前台服务 / appops / 心跳 / 守护 PID / 统计 / 最近日志
# 严禁任何写操作与重启类命令（HC-1/HC-2）
set -u

DEPLOY_ROOT="/data/adb/rustdesk_watchdog"
CONFIG="$DEPLOY_ROOT/etc/config.env"
RD_PKG="com.carriez.flutter_hbb"
WD_PKG="com.elsesky.rdwatchdog"
if [ -f "$CONFIG" ]; then
    . "$CONFIG" 2>/dev/null
    : "${RD_PKG:=com.carriez.flutter_hbb}"
fi

{
echo "===== dump_state $(date '+%Y-%m-%d %H:%M:%S') ====="
echo
echo "-- 设备: $(getprop ro.product.model) / $(getprop ro.build.version.release) sdk=$(getprop ro.build.version.sdk)"
echo "-- uptime: $(uptime)"
echo
echo "== 1. RustDesk 进程 =="
echo "pid=$(pidof "$RD_PKG" 2>/dev/null || echo 无)"
ps -A 2>/dev/null | grep "$RD_PKG" | grep -v grep
echo
echo "== 2. 无障碍服务 =="
echo "settings: $(settings get secure enabled_accessibility_services 2>/dev/null)"
dumpsys accessibility 2>/dev/null | grep -iE "Enabled services|button:" | head -5
echo
echo "== 3. 前台服务 =="
dumpsys activity services "$RD_PKG" 2>/dev/null | grep -E "ServiceRecord|isForeground|foregroundId" | head -10
echo
echo "== 4. appops（关键授权）=="
cmd appops get "$RD_PKG" 2>/dev/null | grep -E "PROJECT_MEDIA|SYSTEM_ALERT_WINDOW|BIND_ACCESSIBILITY|RUN_ANY_IN_BACKGROUND|FOREGROUND" | head -10
echo
echo "== 5. 电池白名单 =="
dumpsys deviceidle whitelist 2>/dev/null | tr ' ' '\n' | grep -iE "$RD_PKG|$WD_PKG" || echo "(未在白名单)"
echo
echo "== 6. 看门狗守护进程 =="
echo "-- L2: pid=$(cat "$DEPLOY_ROOT/run/l2.pid" 2>/dev/null || echo 无文件)"
echo "-- L3: pid=$(cat "$DEPLOY_ROOT/run/l3.pid" 2>/dev/null || echo 无文件)"
echo "-- L2 存活: $(kill -0 "$(cat "$DEPLOY_ROOT/run/l2.pid" 2>/dev/null)" 2>/dev/null && echo yes || echo no)"
echo "-- L3 存活: $(kill -0 "$(cat "$DEPLOY_ROOT/run/l3.pid" 2>/dev/null)" 2>/dev/null && echo yes || echo no)"
echo
echo "== 7. 部署版本 =="
echo "etc/version: $(cat "$DEPLOY_ROOT/etc/version" 2>/dev/null || echo 无)"
echo "module_version_name: $(cat "$DEPLOY_ROOT/etc/module_version_name" 2>/dev/null || echo 无)"
echo "deployed_at: $(cat "$DEPLOY_ROOT/.deployed_at" 2>/dev/null || echo 无)"
echo "MODE: $(grep '^MODE=' "$CONFIG" 2>/dev/null || echo 无)"
echo
echo "== 8. APK 心跳 =="
if [ -f "$DEPLOY_ROOT/run/app.heartbeat" ]; then
    echo "内容: $(cat "$DEPLOY_ROOT/run/app.heartbeat")"
    now=$(date +%s); ts=$(cut -d'|' -f1 "$DEPLOY_ROOT/run/app.heartbeat" 2>/dev/null)
    case "$ts" in ''|*[!0-9]*) echo "格式: 坏" ;; *) echo "秒龄: $((now - ts))s" ;; esac
else
    echo "(无心跳文件)"
fi
echo
echo "== 9. L2 统计 =="
cat "$DEPLOY_ROOT/run/l2.stats" 2>/dev/null || echo "(无)"
echo
echo "== 10. 最近日志（各组件末 15 行）=="
for f in l2 l3 boot provision; do
    if [ -f "$DEPLOY_ROOT/log/$f.log" ]; then
        echo "--- $f.log ---"
        tail -15 "$DEPLOY_ROOT/log/$f.log" 2>/dev/null
    fi
done
echo
echo "-- 日志目录占用 --"
du -sh "$DEPLOY_ROOT/log" 2>/dev/null
ls -la "$DEPLOY_ROOT/log" 2>/dev/null | head -20
echo
echo "== 11. crash 环（本包相关）=="
logcat -d -b crash 2>/dev/null | grep -iE "$RD_PKG|carriez" | tail -20 || echo "(crash 环无本包记录)"
echo
echo "== 12. dropbox 最近 =="
ls -lt /data/system/dropbox/ 2>/dev/null | head -8
echo
echo "===== dump_state done $(date '+%Y-%m-%d %H:%M:%S') ====="
} 2>&1

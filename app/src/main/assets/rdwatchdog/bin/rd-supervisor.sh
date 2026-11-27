#!/system/bin/sh
# L3 互监 · rd-supervisor.sh
# 职责：每 L3_INTERVAL 秒检查 L2 是否存活，缺失则 setsid 重拉。
#       互监是双向的：L3->L2 在本文件，L2->L3 在 rd-watchdog.sh 的 check_l3。
# 规约 §4.3：PID 判重 / mkdir 锁 / 先睡后查 / 日志轮转
set -u

DEPLOY_ROOT="/data/adb/rustdesk_watchdog"
CONFIG="$DEPLOY_ROOT/etc/config.env"
LOG="$DEPLOY_ROOT/log/l3.log"
RUN_DIR="$DEPLOY_ROOT/run"
L2_BIN="$DEPLOY_ROOT/bin/rd-watchdog.sh"
L3_PIDFILE="$RUN_DIR/l3.pid"
L2_PIDFILE="$RUN_DIR/l2.pid"

if [ ! -f "$CONFIG" ]; then
    mkdir -p "$DEPLOY_ROOT/log" 2>/dev/null
    echo "$(date '+%Y-%m-%d %H:%M:%S')|ERROR|l3|config_missing|path=$CONFIG" >> "$LOG" 2>/dev/null
    exit 1
fi
. "$CONFIG"
: "${L3_INTERVAL:=300}" "${LOG_MAX_BYTES:=204800}" "${LOG_KEEP:=5}"
mkdir -p "$RUN_DIR" "$DEPLOY_ROOT/log" 2>/dev/null

log() {
    local lvl="$1" ev="$2"; shift 2
    echo "$(date '+%Y-%m-%d %H:%M:%S')|$lvl|l3|$ev|$*" >> "$LOG"
    local sz i
    sz=$(wc -c < "$LOG" 2>/dev/null || echo 0)
    if [ "$sz" -gt "$LOG_MAX_BYTES" ]; then
        i=$((LOG_KEEP - 1))
        while [ $i -ge 1 ]; do
            if [ -f "$LOG.$i" ]; then mv "$LOG.$i" "$LOG.$((i+1))" 2>/dev/null; fi
            i=$((i - 1))
        done
        mv "$LOG" "$LOG.1" 2>/dev/null
        : > "$LOG" 2>/dev/null
    fi
}

# 启动判重
if [ -f "$L3_PIDFILE" ]; then
    OLD=$(cat "$L3_PIDFILE" 2>/dev/null)
    if [ -n "$OLD" ] && [ "$OLD" != "$$" ] && kill -0 "$OLD" 2>/dev/null; then
        exit 0
    fi
fi
echo $$ > "$L3_PIDFILE"

relaunch_l2() {
    local lock="$RUN_DIR/sup.lock"
    if [ -d "$lock" ]; then
        local lockpid lage lnow
        lockpid=$(cat "$lock/pid" 2>/dev/null)
        lnow=$(date +%s); lage=$(cat "$lock/at" 2>/dev/null)
        case "$lage" in ''|*[!0-9]*) lage=0 ;; esac
        if [ -n "$lockpid" ] && kill -0 "$lockpid" 2>/dev/null && [ $((lnow - lage)) -lt 120 ]; then
            return 1
        fi
        rm -rf "$lock" 2>/dev/null
    fi
    mkdir "$lock" 2>/dev/null
    echo $$ > "$lock/pid" 2>/dev/null
    date +%s > "$lock/at" 2>/dev/null
    log INFO relaunch_l2 "reason=l2_dead"
    setsid sh "$L2_BIN" >/dev/null 2>&1 &
    sleep 2
    rm -rf "$lock" 2>/dev/null
}

log INFO l3_start "pid=$$ interval=${L3_INTERVAL}s"
while :; do
    sleep "$L3_INTERVAL"
    # 检查 L2
    local l2alive=0
    if [ -f "$L2_PIDFILE" ]; then
        local l2pid
        l2pid=$(cat "$L2_PIDFILE" 2>/dev/null)
        if [ -n "$l2pid" ] && kill -0 "$l2pid" 2>/dev/null; then
            l2alive=1
        fi
    fi
    if [ $l2alive -eq 0 ]; then
        # 双重确认：ps 按脚本路径匹配兜底（PID 文件可能丢失但进程还在）
        if ps -ef 2>/dev/null | grep -F "rd-watchdog.sh" | grep -v grep >/dev/null 2>&1; then
            log WARN l2_pidfile_lost "process_alive=1 (PID 文件丢失但进程在)"
        else
            relaunch_l2
        fi
    fi
    log INFO l3_heartbeat "l2=$l2alive pid=$$"
done

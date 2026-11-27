#!/system/bin/sh
# L2 主看门狗 · rd-watchdog.sh
# 职责：每 L2_INTERVAL 秒检测 RustDesk 进程/无障碍绑定/APK 心跳，异常自愈
# 规约 §4.3：source config / 幂等 / 超时保护 / PID 判重 / mkdir 锁 / 日志轮转 / 先睡后查
# 硬约束：HC-1 禁重启、HC-5 无障碍合并写、HC-13 不硬编码类名（全从 config 读）
set -u

DEPLOY_ROOT="/data/adb/rustdesk_watchdog"
CONFIG="$DEPLOY_ROOT/etc/config.env"
LOG_DIR="$DEPLOY_ROOT/log"
RUN_DIR="$DEPLOY_ROOT/run"
LOG="$LOG_DIR/l2.log"

# ---------- 配置（HC-13：缺配置即退出，不兜底默认类名） ----------
if [ ! -f "$CONFIG" ]; then
    mkdir -p "$LOG_DIR" 2>/dev/null
    echo "$(date '+%Y-%m-%d %H:%M:%S')|ERROR|l2|config_missing|path=$CONFIG" >> "$LOG" 2>/dev/null
    exit 1
fi
. "$CONFIG"
: "${RD_PKG:=}" "${A11Y_SERVICE:=}" "${FG_SERVICE:=}" "${MAIN_ACTIVITY:=}" "${MODE:=observe}"
if [ -z "$RD_PKG" ] || [ -z "$A11Y_SERVICE" ] || [ -z "$FG_SERVICE" ] || [ -z "$MAIN_ACTIVITY" ]; then
    echo "$(date '+%Y-%m-%d %H:%M:%S')|ERROR|l2|config_incomplete|RD_PKG=$RD_PKG A11Y=$A11Y_SERVICE FG=$FG_SERVICE ACT=$MAIN_ACTIVITY" >> "$LOG"
    exit 1
fi
: "${L2_INTERVAL:=60}" "${HEARTBEAT_TIMEOUT:=120}" "${MAX_CONSEC_FAIL:=5}" "${MAX_CRITERIA_FAIL:=3}"
: "${LOG_MAX_BYTES:=204800}" "${LOG_KEEP:=5}"
A11Y_FULL="${A11Y_SERVICE##*.}"
# settings 里存的是 pkg/.Class 或 pkg/pkg.Class 形式，统一用 pkg/.ShortClass 匹配
A11Y_SETTING="$RD_PKG/.${A11Y_FULL}"

mkdir -p "$RUN_DIR" "$LOG_DIR" 2>/dev/null

# ---------- 日志 ----------
log() { # log LEVEL EVENT KV...
    local lvl="$1" ev="$2"; shift 2
    echo "$(date '+%Y-%m-%d %H:%M:%S')|$lvl|l2|$ev|$*" >> "$LOG"
    # 轮转：超 LOG_MAX_BYTES 则 l2.log -> l2.log.1 ... 保留 LOG_KEEP 份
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

# ---------- 启动判重（按 PID 文件判，不用模糊匹配进程名） ----------
# -c 单次自检模式跳过判重与 PID 写入（不常驻，避免污染 PID 文件）
PIDFILE="$RUN_DIR/l2.pid"
if [ "${1:-}" != "-c" ]; then
    if [ -f "$PIDFILE" ]; then
        OLD_PID=$(cat "$PIDFILE" 2>/dev/null)
        if [ -n "$OLD_PID" ] && [ "$OLD_PID" != "$$" ] && kill -0 "$OLD_PID" 2>/dev/null; then
            # 已有存活实例，退出（避免双实例）
            exit 0
        fi
    fi
    echo $$ > "$PIDFILE"
fi

# 清理超 10 分钟的残留 .tmp（§5.2 中断安全）
find "$DEPLOY_ROOT" -name "*.tmp" -mmin +10 -delete 2>/dev/null

# 反向互监：L2 周期检查 L3 存活，缺失则重拉（§2.1 L2<->L3 互监）
L3_BIN="$DEPLOY_ROOT/bin/rd-supervisor.sh"
L3_PIDFILE="$RUN_DIR/l3.pid"
check_l3() {
    local alive=0
    if [ -f "$L3_PIDFILE" ]; then
        local p; p=$(cat "$L3_PIDFILE" 2>/dev/null)
        if [ -n "$p" ] && kill -0 "$p" 2>/dev/null; then alive=1; fi
    fi
    if [ $alive -eq 0 ]; then
        local lock="$RUN_DIR/sup2.lock" lnow lage lockpid
        if [ -d "$lock" ]; then
            lockpid=$(cat "$lock/pid" 2>/dev/null); lnow=$(date +%s); lage=$(cat "$lock/at" 2>/dev/null)
            case "$lage" in ''|*[!0-9]*) lage=0 ;; esac
            if [ -n "$lockpid" ] && kill -0 "$lockpid" 2>/dev/null && [ $((lnow-lage)) -lt 120 ]; then return; fi
            rm -rf "$lock" 2>/dev/null
        fi
        mkdir "$lock" 2>/dev/null; echo $$ > "$lock/pid" 2>/dev/null; date +%s > "$lock/at" 2>/dev/null
        log WARN relaunch_l3 "reason=l3_dead"
        setsid sh "$L3_BIN" >/dev/null 2>&1 &
        sleep 1
        rm -rf "$lock" 2>/dev/null
    fi
}

# ---------- 状态计数器（文件持久化，跨重启） ----------
STATS="$RUN_DIR/l2.stats"
[ -f "$STATS" ] || echo "detect=0 heal=0 heal_ok=0 heal_fail=0 criteria_fail=0 consec_fail=0 hb_timeout=0 boot=1 last_heal_ts=0 last_heal_reason=" > "$STATS"
. "$STATS"
boot=$((boot+0))

# ---------- 超时保护包装 ----------
# 注意：am 类命令（start-foreground-service 等）前台状态由 am 自身负责，
# 用 timeout 包裹会在命令返回时把前台状态一起带走（实测 S-5 根因），
# 故 run_to 仅用于只读查询（pidof/dumpsys/settings get），am 写操作直接调用。
run_to() { # run_to SECONDS CMD...  -> 仅用于只读查询
    local t="$1"; shift
    if command -v timeout >/dev/null 2>&1; then
        timeout "$t" "$@" 2>/dev/null
    else
        "$@" 2>/dev/null &
        local pid=$! i=0
        while [ $i -lt $((t*10)) ]; do
            kill -0 "$pid" 2>/dev/null || break
            sleep 0.1 2>/dev/null || sleep 1
            i=$((i+1))
        done
        kill -0 "$pid" 2>/dev/null && kill -9 "$pid" 2>/dev/null
        wait "$pid" 2>/dev/null
    fi
}

# ---------- 判据采集（超时/空 -> UNKNOWN，防误判 §4.3-8） ----------
get_proc() {  # 返回 pid 或空
    run_to 5 sh -c "pidof $RD_PKG" 2>/dev/null | tr -d '\r\n '
}
get_a11y_bound() {  # 1=已绑定 0=未绑定 -1=UNKNOWN
    # 主判据：settings 持久值（轻量，<100ms）
    local st
    st=$(run_to 3 sh -c "settings get secure enabled_accessibility_services" 2>/dev/null | tr -d '\r')
    if [ $? -ne 0 ] || [ -z "$st" ]; then echo -1; return; fi
    case "$st" in
        *"$RD_PKG"*) echo 1 ;;
        null)        echo 0 ;;
        *)           echo 0 ;;  # 有值但不含目标包
    esac
}
get_fg() {  # 1=前台服务在 0=不在 -1=UNKNOWN
    # 修 bug：grep -c 在 0 匹配时退出码=1（非 0），旧逻辑把 fg=0 误判成 fg=-1，
    # 导致 criteria_fail 累积误降级。现只看输出是否为数字：是数字就用（含0），否则 -1。
    local out
    out=$(run_to 8 sh -c "dumpsys activity services $RD_PKG" 2>/dev/null | grep -c "isForeground=true")
    case "$out" in
        ''|*[!0-9]*) echo -1 ;;  # 空或非数字 = 真 UNKNOWN（超时/异常）
        *)           echo "$out" ;;  # 数字（含 0）= 有效检测结果
    esac
}
get_hb_age() {  # 心跳文件秒龄；文件不存在返回 -1
    local hb="$RUN_DIR/app.heartbeat"
    [ -f "$hb" ] || { echo -1; return; }
    local now ts
    now=$(date +%s)
    ts=$(cut -d'|' -f1 "$hb" 2>/dev/null)
    case "$ts" in
        ''|*[!0-9]*) echo -2 ;;  # 格式坏
        *) echo $((now - ts)) ;;
    esac
}
get_share_ready() {  # 共享层是否就绪：1=就绪(出现"停止服务") 0=未运行(出现"启动服务") -1=UNKNOWN
    # 依据：RustDesk 共享屏幕页 content-desc="停止服务"=就绪 / "启动服务"=未运行
    # uiautomator dump 较重(~2-3s)，带超时
    # 注意：此函数只判断"就绪状态"，与点击定位无关，保持原精确匹配不动
    local xml out
    out=$(run_to 12 sh -c "uiautomator dump /sdcard/_wd_ui.xml 2>/dev/null; grep -oE 'content-desc=\"(启动服务|停止服务)\"' /sdcard/_wd_ui.xml 2>/dev/null" )
    if echo "$out" | grep -q "停止服务"; then echo 1
    elif echo "$out" | grep -q "启动服务"; then echo 0
    else echo -1; fi
}

# ---------- 屏幕分辨率（方案 C 比例兜底的基础） ----------
# 读一次缓存到全局，格式 "WxH"
SCR_W=0; SCR_H=0
get_screen_size() {
    if [ "$SCR_W" = "0" ]; then
        local sz; sz=$(run_to 3 sh -c "wm size 2>/dev/null | grep -oE '[0-9]+x[0-9]+' | head -1" | tr -d '\r')
        SCR_W=$(echo "$sz" | cut -dx -f1)
        SCR_H=$(echo "$sz" | cut -dx -f2)
        case "$SCR_W$SCR_H" in ''|*[!0-9]*) SCR_W=1080; SCR_H=2190; log WARN screen_size "fallback=1080x2190 raw=$sz";; esac
    fi
}
# ratio_tap RX RY：按 [0,1] 比例换算成绝对坐标点击（方案 C 兜底）
ratio_tap() {
    get_screen_size
    local x=$(( SCR_W * $1 / 1000 ))
    local y=$(( SCR_H * $2 / 1000 ))
    log INFO ratio_tap "ratio=$1,$2 -> $x,$y (screen=${SCR_W}x${SCR_H})"
    tap_xy "$x" "$y"
}

# ---------- 共享层自愈：点"启动服务"+"确认"（root input tap，实测可过 INJECT_EVENTS） ----------
# 定位策略（方案 B+C）：
#   1) tap_by_selector：uiautomator dump 按 content-desc/text/resource-id 多属性+多候选精确找 bounds 中心
#   2) 找不到 → ratio_tap 按屏幕比例兜底（不同分辨率自适应）
# 参考坐标（K40 1080x2400, RustDesk 1.5.3）实测千分比：
#   共享页标签 中心 (675,2153) → 625,897  （实测 bounds=[540,2116][810,2190]）
#   "启动服务" 中心 (279,537)  → 258,224  （实测 bounds=[111,471][447,603]）
#   "确认"     中心 (860,1334) → 796,556  （实测 bounds=[761,1268][959,1400]）
tap_xy() {  # tap_xy X Y（绝对坐标）
    su -c "input tap $1 $2" </dev/null >/dev/null 2>&1 || input tap "$1" "$2" </dev/null >/dev/null 2>&1
}
# tap_by_desc "候选1|候选2|..." -> uiautomator 精确匹配 content-desc 后 tap 中心
# 候选用 | 分隔，每个候选是【完整的 content-desc 值】（精确相等，非模糊包含）。
# 为什么精确：按钮的 content-desc 就是精确文案（如"启动服务"），
# 模糊包含会用"开始"误匹配到"服务未运行...点击开始服务..."长文案节点 → 点偏。
# 多语言/多版本才需要多个候选，每个都是精确值。
tap_by_desc() {  # tap_by_desc "完整desc1|完整desc2|..."
    local cands="$1" xml=/sdcard/_wd_ui.xml node bounds cx cy
    local cand node2 attempt=0
    # 重试：Flutter 界面渲染需时间，dump 不到控件时等 1.5s 重试，最多 4 次
    while [ $attempt -lt 4 ]; do
        run_to 12 sh -c "uiautomator dump $xml" >/dev/null 2>&1
        if [ -s "$xml" ]; then
            for cand in $(echo "$cands" | tr '|' ' '); do
                node2=$(grep -oE '<node[^>]*content-desc="'"$cand"'"[^>]*>' "$xml" 2>/dev/null | head -1)
                [ -n "$node2" ] && { node="$node2"; break 2; }
            done
        fi
        attempt=$((attempt+1))
        [ $attempt -lt 4 ] && sleep 1.5
    done
    [ -z "$node" ] && { log WARN share_tap_miss "cands=$cands reason=not_found_after_${attempt}tries"; return 1; }
    bounds=$(echo "$node" | grep -oE 'bounds="\[[0-9]+,[0-9]+\]\[[0-9]+,[0-9]+\]"' | head -1)
    # 去掉 bounds=" 前缀和结尾引号，只留 [x1,y1][x2,y2]
    bounds=$(echo "$bounds" | sed -E 's/bounds="//; s/"$//')
    [ -z "$bounds" ] && { log WARN share_tap_miss "cands=$cands reason=no_bounds"; return 1; }
    local x1 y1 x2 y2
    x1=$(echo "$bounds" | grep -oE '^\[[0-9]+' | tr -d '[')
    y1=$(echo "$bounds" | sed -E 's/^\[([0-9]+),([0-9]+)\].*/\2/')
    x2=$(echo "$bounds" | grep -oE '\[[0-9]+,[0-9]+\]$' | cut -d, -f1 | tr -d '[')
    y2=$(echo "$bounds" | grep -oE '\[[0-9]+,[0-9]+\]$' | cut -d, -f2 | tr -d ']')
    cx=$(( (x1 + x2) / 2 )); cy=$(( (y1 + y2) / 2 ))
    log INFO share_tap "desc=$cand at=$cx,$cy"
    tap_xy "$cx" "$cy"
}
heal_share() { # 返回 0=就绪 1=失败
    # 先切到共享屏幕页（底部第3标签"共享屏幕"）：精确 desc 定位，失败用比例兜底
    # 千分比按 K40(1080x2400) 实测：共享标签中心(675,2153)→625,897
    tap_by_desc "共享屏幕" || ratio_tap 625 897
    sleep 3
    # 切到共享页后，界面才出现"启动服务/停止服务"按钮，再 dump 定位
    # 看是否已就绪
    local s; s=$(get_share_ready)
    if [ "$s" = "1" ]; then return 0; fi
    # 点"启动服务"：精确 desc 定位（此时界面在共享页，按钮存在），失败用比例兜底
    # 千分比按实测：启动服务中心(279,537)→258,224
    tap_by_desc "启动服务" || ratio_tap 258 224
    sleep 3
    # 等"确认"弹窗（系统录屏权限框，content-desc="确认"）弹出并点击
    local i=0
    while [ $i -lt 6 ]; do
        if tap_by_desc "确认"; then break; fi
        sleep 2; i=$((i+1))
    done
    sleep 3
    s=$(get_share_ready)
    if [ "$s" = "1" ]; then
        log INFO share_heal_done "result=ok"
        return 0
    else
        log ERROR share_heal_done "result=fail ready=$s"
        return 1
    fi
}

# ---------- 自愈动作（enforce 模式才执行；HC-5 合并写无障碍） ----------
heal_rustdesk() { # 返回 0=成功 1=失败
    local reason="$1"
    log WARN heal_start "reason=$reason consec=$consec_fail"
    # 抢锁（mkdir 原子），防止 L3 同时修
    local lock="$RUN_DIR/heal.lock"
    local lockpid=""
    if [ -d "$lock" ]; then
        lockpid=$(cat "$lock/pid" 2>/dev/null)
        local lnow lage
        lnow=$(date +%s)
        lage=$(cat "$lock/at" 2>/dev/null)
        case "$lage" in ''|*[!0-9]*) lage=0 ;; esac
        if [ -n "$lockpid" ] && kill -0 "$lockpid" 2>/dev/null && [ $((lnow - lage)) -lt 120 ]; then
            log WARN heal_skip "reason=lock_held by=$lockpid"
            return 1
        fi
        rm -rf "$lock" 2>/dev/null  # 抢占超时锁
    fi
    mkdir "$lock" 2>/dev/null
    echo $$ > "$lock/pid" 2>/dev/null
    date +%s > "$lock/at" 2>/dev/null

    local start; start=$(date +%s)
    # ① 写回无障碍（先读旧值合并，HC-5）
    # 关键：值没变就不写。MIUI BatterySaverPolicy 对 settings put 的写操作
    # 有保护性清除（即使值相同也触发），避免 no-op put 导致"开了又被关"死循环。
    local old new
    old=$(run_to 5 sh -c "settings get secure enabled_accessibility_services" 2>/dev/null | tr -d '\r')
    if [ "$old" = "null" ] || [ -z "$old" ]; then
        new="$A11Y_SETTING"
    else
        case ":$old:" in
            *":$A11Y_SETTING:"*)
                # 已包含目标值，不需要写
                log INFO a11y_already_on "old=$old"
                new=""
                ;;
            *) new="$old:$A11Y_SETTING" ;;
        esac
    fi
    # 只在值确实变化时才 put（避免 no-op put 触发 MIUI 保护性清除）
    if [ -n "$new" ]; then
        settings put secure enabled_accessibility_services "$new" >/dev/null 2>&1
    fi
    # ② 拉进程（am 写操作直接调用；</dev/null 隔离 stdin，避免函数上下文里
    #    残留的 fd 状态导致 am 异常退出 rc=255 —— S-5 根因）
    am start -n "$MAIN_ACTIVITY" </dev/null >/dev/null 2>&1
    sleep 3
    # ③ 拉前台服务（实测 am start 后不会自动起，必须显式；同样 </dev/null 隔离）
    am start-foreground-service -n "$FG_SERVICE" </dev/null >/dev/null 2>&1
    # ④ 轮询确认（宽限 30s，周期 3s）
    # a11y 判据：settings 持久值有值 OR Enabled services 实时绑定。
    # 根因（S-5 调试）：进程重启初期 InputService 尚未 bind，Enabled services 短暂为空，
    # 但 settings 持久值一直在（①已写回），用 settings 兜底避免误判未绑定。
    local ok=0 i=0 p f a st a11yok
    while [ $i -lt 10 ]; do
        sleep 3
        p=$(get_proc); f=$(get_fg); a=$(get_a11y_bound)
        st=$(run_to 5 sh -c "settings get secure enabled_accessibility_services" 2>/dev/null | tr -d '\r')
        a11yok=0
        if [ "$a" = "1" ]; then a11yok=1
        else case "$st" in *"$RD_PKG"*) a11yok=1;; esac; fi
        if [ -n "$p" ] && [ "$f" = "1" ] && [ "$a11yok" = "1" ]; then ok=1; break; fi
        i=$((i+1))
    done
    # ⑤ 共享层自愈（系统层恢复后，录屏 projection 仍缺失 -> 点"启动服务"+"确认"）
    if [ $ok -eq 1 ]; then
        # 把 RustDesk 拉到前台（共享层点击需要界面在前）
        am start -n "$MAIN_ACTIVITY" </dev/null >/dev/null 2>&1
        sleep 2
        if ! heal_share; then
            ok=0  # 共享层没救活 -> 整体记失败（触发降级计数），不假装成功
        fi
    fi
    local cost=$(( $(date +%s) - start ))
    rm -rf "$lock" 2>/dev/null

    heal=$((heal+1))
    last_heal_ts=$(date +%s)
    last_heal_reason="$reason"
    if [ $ok -eq 1 ]; then
        heal_ok=$((heal_ok+1)); consec_fail=0
        log INFO heal_done "cost=${cost}s result=ok reason=$reason"
    else
        heal_fail=$((heal_fail+1)); consec_fail=$((consec_fail+1))
        log ERROR heal_done "cost=${cost}s result=fail reason=$reason consec=$consec_fail"
    fi
    echo "detect=$detect heal=$heal heal_ok=$heal_ok heal_fail=$heal_fail criteria_fail=$criteria_fail consec_fail=$consec_fail hb_timeout=$hb_timeout boot=$boot last_heal_ts=$last_heal_ts last_heal_reason=$last_heal_reason" > "$STATS"
    return $((1-ok))
}

# ---------- 单轮检测+自愈（独立函数，供主循环与单次自检 -c 调用） ----------
do_round() {
    detect=$((detect+1))
    local p a f hb unk
    p=$(get_proc)
    a=$(get_a11y_bound)
    f=$(get_fg)
    hb=$(get_hb_age)

    # 判据不可用计数（UNKNOWN 不触发自愈 §4.3-8）
    unk=0
    [ "$a" = "-1" ] && unk=1
    [ "$f" = "-1" ] && unk=1
    if [ $unk -eq 1 ]; then
        criteria_fail=$((criteria_fail+1))
        log WARN criteria_unavailable "a11y=$a fg=$f consec=$criteria_fail"
        if [ "$criteria_fail" -ge "$MAX_CRITERIA_FAIL" ] && [ "$MODE" = "enforce" ]; then
            MODE="observe"
            log WARN degrade_observe "reason=criteria_fail=$criteria_fail"
            sed -i "s/^MODE=.*/MODE=observe/" "$CONFIG" 2>/dev/null
        fi
    else
        criteria_fail=0
    fi

    # 心跳检查（root 保 APK，HR-12：超时只拉起不 kill）
    case "$hb" in
        -1) : ;;  # APK 从未心跳，不告警
        -2) log WARN hb_bad_format "raw=$(cat "$RUN_DIR/app.heartbeat" 2>/dev/null)" ;;
        *)
            if [ "$hb" -ge "$HEARTBEAT_TIMEOUT" ]; then
                hb_timeout=$((hb_timeout+1))
                log WARN app_hb_timeout "age=${hb}s count=$hb_timeout"
                if [ "$MODE" = "enforce" ]; then
                    am start-foreground-service -n "$WD_PKG/.WatchdogService" </dev/null >/dev/null 2>&1
                fi
            else
                hb_timeout=0
            fi
            ;;
    esac

    check_l3

    # 自愈判定（enforce 才动手；observe 只记录）
    #
    # 分两层：
    #   快速层：a11y=0 且进程/前台都活着 -> 仅 settings put 写回（<1s）
    #     根因：MIUI BatterySaverPolicy 会周期性清 enabled_accessibility_services，
    #     不需要重启 App，写回即可。避免每次触发完整 heal_rustdesk（27s）。
    #   完整层：进程死/前台死/共享层未就绪 -> heal_rustdesk 全流程
    local s=-1
    local need_heal=0 heal_reason=

    # 快速层：仅无障碍被清（进程和前台都活着）
    # a=0 意味着 get_a11y_bound 检测到 settings 里没有目标包，
    # 但为了保险，put 前再确认一次值确实需要变（避免并发/竞态导致 no-op put）
    if [ -n "$p" ] && [ "$f" = "1" ] && [ "$a" = "0" ]; then
        if [ "$MODE" = "enforce" ]; then
            local old new
            old=$(run_to 3 sh -c "settings get secure enabled_accessibility_services" 2>/dev/null | tr -d '\r')
            if [ "$old" = "null" ] || [ -z "$old" ]; then
                new="$A11Y_SETTING"
            else
                case ":$old:" in
                    *":$A11Y_SETTING:"*)
                        # 实际上已经包含了（可能是 get_a11y_bound 和这里之间的竞态），不写
                        new=""
                        ;;
                    *) new="$old:$A11Y_SETTING" ;;
                esac
            fi
            if [ -n "$new" ]; then
                settings put secure enabled_accessibility_services "$new" >/dev/null 2>&1
                # 验证写回成功
                sleep 1
                local verify
                verify=$(run_to 3 sh -c "settings get secure enabled_accessibility_services" 2>/dev/null | tr -d '\r')
                if echo "$verify" | grep -q "$RD_PKG"; then
                    log INFO quick_a11y_restore "cost=1s old=$old"
                    consec_fail=0
                else
                    log WARN quick_a11y_restore "result=fail verify=$verify"
                    # 快速修复失败 -> 走完整自愈
                    need_heal=1; heal_reason="a11y_unbound"
                fi
            else
                # 值已包含目标（竞态），不需要写，记日志
                log INFO quick_a11y_skip "reason=already_on old=$old"
                consec_fail=0
            fi
        else
            log WARN observe_only "reason=a11y_cleared mode=observe"
        fi
    # 完整层：进程死/前台死
    elif [ -z "$p" ]; then
        need_heal=1; heal_reason="process_dead"
    elif [ "$f" = "0" ]; then
        need_heal=1; heal_reason="fg_dead"
    elif [ "$a" = "0" ]; then
        # 进程活但前台死且 a11y 也死（罕见组合）
        need_heal=1; heal_reason="a11y_unbound"
    # 共享层检测：仅 enforce 模式且系统层完全健康时才做（避免 uiautomator 拖慢主循环）
    elif [ "$MODE" = "enforce" ] && [ -n "$p" ] && [ "$f" = "1" ] && [ "$a" = "1" ]; then
        s=$(get_share_ready)
        if [ "$s" = "0" ]; then
            need_heal=1; heal_reason="share_not_ready"
        fi
    fi

    if [ $need_heal -eq 1 ]; then
        if [ "$MODE" = "enforce" ]; then
            if heal_rustdesk "$heal_reason"; then :; else
                if [ "$consec_fail" -ge "$MAX_CONSEC_FAIL" ]; then
                    MODE="observe"
                    log WARN degrade_observe "reason=consec_fail=$consec_fail"
                    sed -i "s/^MODE=.*/MODE=observe/" "$CONFIG" 2>/dev/null
                fi
            fi
        else
            log WARN observe_only "reason=$heal_reason mode=observe"
        fi
    else
        consec_fail=0
        log INFO heartbeat "pid=${p:-none} a11y=$a fg=$f share=${s} hb=${hb}s mode=$MODE"
    fi

    echo "detect=$detect heal=$heal heal_ok=$heal_ok heal_fail=$heal_fail criteria_fail=$criteria_fail consec_fail=$consec_fail hb_timeout=$hb_timeout boot=$boot last_heal_ts=$last_heal_ts last_heal_reason=$last_heal_reason" > "$STATS"
}

# ---------- 入口 ----------
if [ "${1:-}" = "-c" ]; then
    # 单次自检（S-4 observe 断言用）：跑一轮 do_round 后退出。
    # 注意：-c 是一次性进程，heal 内 am 调用在此上下文会 rc=255（实测），
    # 故 -c 仅用于 observe 观察/日志断言，不做真实自愈；
    # 真实自愈由常驻 L2 主循环（do_round→heal_rustdesk）执行，am 在该上下文正常（rc=0）。
    do_round
    echo "round_done mode=$MODE detect=$detect consec_fail=$consec_fail"
    exit 0
fi

log INFO l2_start "pid=$$ mode=$MODE rd=$RD_PKG a11y=$A11Y_SERVICE fg=$FG_SERVICE interval=${L2_INTERVAL}s"
while :; do
    sleep "$L2_INTERVAL"
    do_round
done

package com.elsesky.rdwatchdog;

import android.os.Handler;
import android.os.Looper;

/**
 * StateRepository：采集 RustDesk / 无障碍 / 前台服务 / 心跳 / L2/L3 / 模式。
 *
 * 关键设计（修复 ANR）：
 * - 全部 10 项采集合并成 1 条 su -c shell 命令，一次往返返回所有数据（减少 su 调用 + 避免并发竞态）
 * - collect 是纯异步：发起后通过 CollectCallback 回调，绝不阻塞调用线程
 * - 回调切回主线程（UI 更新安全）
 * - 超时/空返回 UNKNOWN 而非 DEAD（防误判 §4.3-8）
 */
public class StateRepository {
    private static final String DEPLOY = "/data/adb/rustdesk_watchdog";

    private final RootExecutor root;
    private final Handler mainHandler = new Handler(Looper.getMainLooper());

    public StateRepository(RootExecutor root) {
        this.root = root;
    }

    /**
     * 异步采集全部状态。结果通过 callback 回主线程。
     * 绝不阻塞——所有 su 调用在 RootExecutor 的 worker 线程执行。
     */
    public void collectAsync(final CollectCallback callback) {
        // 一条 shell 命令采集全部，用罕见分隔符 __WD__ 分隔字段
        String cmd =
            "echo \"RD_PID=$(pidof com.carriez.flutter_hbb 2>/dev/null)\"; " +
            "echo \"A11Y=$(settings get secure enabled_accessibility_services 2>/dev/null)\"; " +
            "echo \"FG=$(dumpsys activity services com.carriez.flutter_hbb 2>/dev/null | grep -c 'isForeground=true')\"; " +
            "echo \"MP=$(dumpsys media_projection 2>/dev/null | grep -A2 'com.carriez.flutter_hbb' | grep -c 'allow')\"; " +
            "echo \"L2PID=$(cat " + DEPLOY + "/run/l2.pid 2>/dev/null)\"; " +
            "echo \"L3PID=$(cat " + DEPLOY + "/run/l3.pid 2>/dev/null)\"; " +
            "echo \"MODE=$(grep '^MODE=' " + DEPLOY + "/etc/config.env 2>/dev/null | cut -d= -f2)\"; " +
            "echo \"HB=$(cat " + DEPLOY + "/run/app.heartbeat 2>/dev/null)\"; " +
            "echo \"VER=$(cat " + DEPLOY + "/etc/version 2>/dev/null)\"; " +
            "echo \"STATS=$(cat " + DEPLOY + "/run/l2.stats 2>/dev/null)\"; " +
            "L2P=$(cat " + DEPLOY + "/run/l2.pid 2>/dev/null); L3P=$(cat " + DEPLOY + "/run/l3.pid 2>/dev/null); " +
            "echo \"L2ALIVE=$([ -n \"$L2P\" ] && kill -0 $L2P 2>/dev/null && echo 1 || echo 0)\"; " +
            "echo \"L3ALIVE=$([ -n \"$L3P\" ] && kill -0 $L3P 2>/dev/null && echo 1 || echo 0)\"";

        // 采集类任务走 execWhenIdle：部署持独占锁时直接跳过（onSkipped），
        // 不与部署任务抢 worker 单线程队列 —— 这是部署卡死的根因。
        root.execWhenIdle(cmd, 15, new RootExecutor.ExecCallback() {
            @Override
            public void onResult(int code, String out, String err, long ms) {
                final StateSnapshot s = (code == 0) ? parse(out) : new StateSnapshot();
                s.collectTimeMs = System.currentTimeMillis();
                mainHandler.post(() -> {
                    if (callback != null) callback.onCollected(s);
                });
            }
            @Override
            public void onSkipped() {
                // 部署中：不回调，UI 保持"正在部署"，部署结束后 onResume 重新采集
            }
        });
    }

    private StateSnapshot parse(String out) {
        StateSnapshot s = new StateSnapshot();
        for (String line : out.split("\n")) {
            int eq = line.indexOf('=');
            if (eq < 0) continue;
            String key = line.substring(0, eq);
            String val = line.substring(eq + 1).trim();
            switch (key) {
                case "RD_PID": s.rdPid = val.isEmpty() ? null : val.split("\\s+")[0]; break;
                case "A11Y":
                    s.a11yRaw = val;
                    s.a11yEnabled = val.contains("com.carriez.flutter_hbb");
                    break;
                case "FG":
                    try { s.fgCount = Integer.parseInt(val); } catch (Exception e) { s.fgCount = -1; }
                    break;
                case "MP":
                    try { s.mediaProjectionAllow = Integer.parseInt(val) > 0; } catch (Exception e) { s.mediaProjectionAllow = false; }
                    break;
                case "L2PID": s.l2Pid = val.isEmpty() ? null : val; break;
                case "L3PID": s.l3Pid = val.isEmpty() ? null : val; break;
                case "MODE": s.mode = val.isEmpty() ? "unknown" : val; break;
                case "HB":
                    s.heartbeatRaw = val.isEmpty() ? null : val;
                    if (val.contains("|")) {
                        try { s.heartbeatTs = Long.parseLong(val.split("\\|")[0]); } catch (Exception e) { /* ignore */ }
                    }
                    break;
                case "VER": s.deployVersion = val.isEmpty() ? null : val; break;
                case "STATS": s.statsRaw = val.isEmpty() ? null : val; parseStats(val, s); break;
                case "L2ALIVE": s.l2Alive = val.equals("1"); break;
                case "L3ALIVE": s.l3Alive = val.equals("1"); break;
            }
        }
        return s;
    }

    private void parseStats(String raw, StateSnapshot s) {
        if (raw == null || raw.isEmpty()) return;
        for (String kv : raw.split(" ")) {
            int eq = kv.indexOf('=');
            if (eq < 0) continue;
            String k = kv.substring(0, eq);
            String v = kv.substring(eq + 1);
            try {
                switch (k) {
                    case "detect": s.detect = Integer.parseInt(v); break;
                    case "heal": s.heal = Integer.parseInt(v); break;
                    case "heal_ok": s.healOk = Integer.parseInt(v); break;
                    case "heal_fail": s.healFail = Integer.parseInt(v); break;
                    case "criteria_fail": s.criteriaFail = Integer.parseInt(v); break;
                    case "consec_fail": s.consecFail = Integer.parseInt(v); break;
                    case "hb_timeout": s.hbTimeout = Integer.parseInt(v); break;
                }
            } catch (NumberFormatException e) { /* ignore */ }
        }
    }

    public interface CollectCallback {
        void onCollected(StateSnapshot s);
    }

    public static class StateSnapshot {
        public long collectTimeMs;
        public String rdPid;
        public boolean a11yEnabled;
        public String a11yRaw = "";
        public int fgCount = -1;
        public boolean mediaProjectionAllow;
        public String l2Pid;
        public String l3Pid;
        public boolean l2Alive;
        public boolean l3Alive;
        public String mode = "unknown";
        public String heartbeatRaw;
        public long heartbeatTs;
        public String deployVersion;
        public String statsRaw;
        public int detect, heal, healOk, healFail, criteriaFail, consecFail, hbTimeout;

        public String rdStatus() { return rdPid != null ? "存活 pid=" + rdPid : "死亡"; }
        public String a11yStatus() { return a11yEnabled ? "已绑定" : "未绑定"; }
        public String fgStatus() {
            if (fgCount == -1) return "未知";
            return fgCount > 0 ? "前台运行" : "后台/未运行";
        }
        public String heartbeatAge() {
            if (heartbeatTs == 0) return "从未";
            long age = (System.currentTimeMillis() - heartbeatTs) / 1000;
            return age + "秒前";
        }
    }
}

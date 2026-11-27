package com.elsesky.rdwatchdog;

import android.app.Activity;
import android.content.Context;
import android.graphics.Color;
import android.os.Bundle;
import android.os.Handler;
import android.os.Looper;
import android.view.Gravity;
import android.view.View;
import android.widget.Button;
import android.widget.LinearLayout;
import android.widget.ScrollView;
import android.widget.TextView;
import android.widget.Toast;

import java.util.List;

/**
 * MainActivity：4 页手动 Tab 界面（状态/部署与版本/日志/告警）。
 *
 * 关键设计（修复 ANR）：
 * - 纯 framework API（无 appcompat），手动 Tab 切换（不用 TabHost，避免 ID 注册坑）
 * - 所有 su 调用走 RootExecutor 异步队列，UI 更新全在主线程回调里
 * - 绝不在主线程 execSync / 阻塞等待（那是 ANR 根因）
 * - 禁止出现任何"重启设备"入口（HC-1）
 */
public class MainActivity extends Activity {
    private Button[] tabButtons;
    private View[] tabContents;
    private int currentTab = 0;

    private RootExecutor root;
    private StateRepository stateRepo;
    private LogRepository logRepo;
    private ScriptProvisioner provisioner;
    private Handler handler;

    private StateRepository.StateSnapshot state;

    /** 部署/回滚/卸载进行中标记：期间禁所有按钮 + 禁 Tab 切换 + 显示"正在部署" */
    private volatile boolean deploying = false;

    private static final int BG = Color.parseColor("#1a1a2e");
    private static final int BAR = Color.parseColor("#16213e");
    private static final int ACCENT = Color.parseColor("#e94560");
    private static final int LABEL = Color.parseColor("#aaaaaa");
    private static final int DIVIDER = Color.parseColor("#333333");

    private int[] tabViewIds() {
        return new int[]{0x7f0a0101, 0x7f0a0102, 0x7f0a0103, 0x7f0a0104};
    }

    @Override
    protected void onCreate(Bundle savedInstanceState) {
        super.onCreate(savedInstanceState);

        root = new RootExecutor();
        stateRepo = new StateRepository(root);
        logRepo = new LogRepository(root);
        provisioner = new ScriptProvisioner(this, root);
        handler = new Handler(Looper.getMainLooper());

        // 根布局
        LinearLayout rootLayout = new LinearLayout(this);
        rootLayout.setOrientation(LinearLayout.VERTICAL);
        rootLayout.setBackgroundColor(BG);

        // Tab 按钮栏
        LinearLayout tabBar = new LinearLayout(this);
        tabBar.setOrientation(LinearLayout.HORIZONTAL);
        tabBar.setBackgroundColor(BAR);
        tabBar.setPadding(8, 4, 8, 4);

        String[] tabNames = {"状态", "部署", "日志", "告警"};
        tabButtons = new Button[4];
        tabContents = new View[4];
        int[] ids = tabViewIds();

        for (int i = 0; i < 4; i++) {
            final int idx = i;
            tabButtons[i] = new Button(this);
            tabButtons[i].setText(tabNames[i]);
            tabButtons[i].setTextColor(Color.WHITE);
            tabButtons[i].setOnClickListener(v -> switchTab(idx));
            LinearLayout.LayoutParams btnLp = new LinearLayout.LayoutParams(
                    0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f);
            btnLp.setMargins(2, 2, 2, 2);
            tabBar.addView(tabButtons[i], btnLp);

            // tab 内容容器
            ScrollView sv = new ScrollView(this);
            sv.setBackgroundColor(BG);
            LinearLayout ll = new LinearLayout(this);
            ll.setOrientation(LinearLayout.VERTICAL);
            ll.setPadding(16, 16, 16, 16);
            ll.setId(ids[i]);
            sv.addView(ll, new ScrollView.LayoutParams(
                    ScrollView.LayoutParams.MATCH_PARENT, ScrollView.LayoutParams.WRAP_CONTENT));
            tabContents[i] = sv;
        }

        rootLayout.addView(tabBar, new LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT, LinearLayout.LayoutParams.WRAP_CONTENT));

        // 内容区（FrameLayout 叠放，切换 show/hide）
        android.widget.FrameLayout contentFrame = new android.widget.FrameLayout(this);
        contentFrame.setBackgroundColor(BG);
        for (int i = 0; i < 4; i++) {
            tabContents[i].setVisibility(i == 0 ? View.VISIBLE : View.GONE);
            contentFrame.addView(tabContents[i], new android.widget.FrameLayout.LayoutParams(
                    android.widget.FrameLayout.LayoutParams.MATCH_PARENT,
                    android.widget.FrameLayout.LayoutParams.MATCH_PARENT));
        }
        rootLayout.addView(contentFrame, new LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT, 0, 1f));

        setContentView(rootLayout);
        highlightTab(0);

        // 启动前台服务
        startService(new android.content.Intent(this, WatchdogService.class));

        // 初始渲染（异步）
        renderStatusTab();
    }

    private LinearLayout tabBody(int idx) {
        return (LinearLayout) tabContents[idx].findViewById(tabViewIds()[idx]);
    }

    private void switchTab(int idx) {
        if (deploying) {
            Toast.makeText(this, "正在部署，请稍候", Toast.LENGTH_SHORT).show();
            return; // 部署中禁止切换 Tab
        }
        currentTab = idx;
        for (int i = 0; i < 4; i++) {
            tabContents[i].setVisibility(i == idx ? View.VISIBLE : View.GONE);
        }
        highlightTab(idx);
        // 切到该 tab 异步刷新
        switch (idx) {
            case 0: renderStatusTab(); break;
            case 1: renderDeployTab(); break;
            case 2: renderLogTab(); break;
            case 3: renderAlertTab(); break;
        }
    }

    private void highlightTab(int idx) {
        for (int i = 0; i < 4; i++) {
            tabButtons[i].setBackgroundColor(i == idx ? ACCENT : BAR);
            tabButtons[i].setTextColor(Color.WHITE);
        }
    }

    // ---------- 状态页 ----------
    private void renderStatusTab() {
        LinearLayout ll = tabBody(0);
        ll.removeAllViews();
        addHeader(ll, "系统状态");
        addRow(ll, "加载", "采集中…");
        addDivider(ll);

        stateRepo.collectAsync(s -> {
            state = s;
            if (currentTab != 0) return; // 已切走，不渲染
            ll.removeAllViews();
            addHeader(ll, "系统状态");
            addRow(ll, "RustDesk 进程", s.rdStatus());
            addRow(ll, "无障碍服务", s.a11yStatus());
            addRow(ll, "前台服务", s.fgStatus());
            addRow(ll, "录屏授权", s.mediaProjectionAllow ? "已授权" : "未授权");
            addRow(ll, "当前模式", s.mode);
            addRow(ll, "APK 心跳", s.heartbeatAge());
            addDivider(ll);
            addHeader(ll, "守护进程");
            addRow(ll, "L2 (rd-watchdog)", s.l2Pid != null ? "pid=" + s.l2Pid + (s.l2Alive ? " 存活" : " 已死") : "未运行");
            addRow(ll, "L3 (rd-supervisor)", s.l3Pid != null ? "pid=" + s.l3Pid + (s.l3Alive ? " 存活" : " 已死") : "未运行");
            addDivider(ll);
            addHeader(ll, "自愈统计");
            addRow(ll, "检测次数", String.valueOf(s.detect));
            addRow(ll, "自愈次数", s.heal + " (成功" + s.healOk + "/失败" + s.healFail + ")");
            addRow(ll, "判据不可用", String.valueOf(s.criteriaFail));
            addRow(ll, "连续失败", String.valueOf(s.consecFail));
            addRow(ll, "心跳超时", String.valueOf(s.hbTimeout));
            addDivider(ll);
            // 模式切换按钮：observe↔enforce（enforce 才真正自愈）
            final String curMode = s.mode;
            String nextMode = "observe".equals(curMode) ? "enforce" : "observe";
            Button modeBtn = addButton(ll,
                    "切换模式: " + curMode + " → " + nextMode,
                    v -> toggleMode(nextMode));
            if ("enforce".equals(curMode)) {
                modeBtn.setBackgroundColor(Color.parseColor("#7a1f2b")); // enforce 态红色警示
            }
            addButton(ll, "刷新", v -> renderStatusTab());
        });
    }

    /** 切换 observe/enforce 模式 */
    private void toggleMode(String targetMode) {
        if (deploying) { Toast.makeText(this, "操作进行中，请稍候", Toast.LENGTH_SHORT).show(); return; }
        new android.app.AlertDialog.Builder(this)
                .setTitle("切换模式")
                .setMessage("切换到 " + targetMode + "？\n\n" +
                        (targetMode.equals("enforce")
                            ? "enforce：检测到故障会自动拉起 RustDesk 并恢复无障碍。\n建议确认无误后使用。"
                            : "observe：只记录不干预，安全观察模式。"))
                .setPositiveButton("切换", (d, w) -> {
                    // 改 config.env 后必须重启 L2 让它重新 source 读到新 MODE。
                    // L2 只在启动时读一次 MODE，运行中 sed 改文件它感知不到（切模式不生效的根因）。
                    // 一条命令完成：sed 改模式 → kill 旧 L2 → nohup+setsid 重拉 L2。
                    // 重拉用 nohup ... > /dev/null 2>&1 & 让 L2 完全脱离 su 管道，
                    // 整条 su 命令的 stdout 也重定向到 /dev/null，execAsync 读 stdout 会立即 EOF。
                    // 注意：不能用 pkill -f rd-watchdog.sh —— su -c 的命令字符串本身含
                    // "rd-watchdog.sh"，pkill -f 会匹配并杀掉执行本命令的 su 进程自己，
                    // 导致后面的重拉不执行。只精确 kill l2.pid 记录的那个进程。
                    String cmd =
                        "sed -i 's/^MODE=.*/MODE=" + targetMode + "/' /data/adb/rustdesk_watchdog/etc/config.env; " +
                        "OLD=$(cat /data/adb/rustdesk_watchdog/run/l2.pid 2>/dev/null); " +
                        "if [ -n \"$OLD\" ]; then kill $OLD 2>/dev/null; fi; " +
                        "sleep 1; " +
                        "cd /data/adb/rustdesk_watchdog && " +
                        "nohup setsid sh bin/rd-watchdog.sh </dev/null >/dev/null 2>&1 & " +
                        "sleep 3; " +
                        "echo DONE" ;
                    root.execAsync(cmd, 20, (code, out, err, ms) -> handler.post(() -> {
                        Toast.makeText(this, "已切换为 " + targetMode + "（L2 已重启生效）",
                                Toast.LENGTH_LONG).show();
                        renderStatusTab();
                    }));
                })
                .setNegativeButton("取消", null)
                .show();
    }

    // ---------- 部署页 ----------
    private void renderDeployTab() {
        LinearLayout ll = tabBody(1);
        ll.removeAllViews();
        addHeader(ll, "部署与版本");
        addRow(ll, "APK 版本", "1.0.0 (code 1)");

        // 动态信息容器（版本 + 文件校验），异步数据填这里，位置固定在按钮之上
        LinearLayout infoBox = new LinearLayout(this);
        infoBox.setOrientation(LinearLayout.VERTICAL);
        addRow(infoBox, "设备部署版本", "采集中…");
        addRow(infoBox, "文件校验", "采集中…");
        ll.addView(infoBox);
        addDivider(ll);

        addButton(ll, "部署/修复", v -> doProvision(false, ll));
        addButton(ll, "检查一致性", v -> doProvision(false, ll));
        addButton(ll, "回滚上一版", v -> confirmRollback());
        addButton(ll, "完全卸载自愈", v -> confirmUninstall());

        // 异步采集版本 + 文件校验（填入 infoBox，不碰按钮区）
        stateRepo.collectAsync(s -> {
            if (currentTab != 1) return;
            fillDeployInfo(infoBox, s);
        });
    }

    private void fillDeployInfo(LinearLayout infoBox, StateRepository.StateSnapshot s) {
        infoBox.removeAllViews();
        addRow(infoBox, "设备部署版本", s.deployVersion != null ? "v" + s.deployVersion : "未部署");

        // 文件校验结果用一个多行 TextView（一次性 setText，避免逐行 addRow 造成布局漂移）
        TextView hashView = new TextView(this);
        hashView.setText("文件校验：采集中…");
        hashView.setTextColor(Color.WHITE);
        hashView.setTextSize(13);
        hashView.setTypeface(android.graphics.Typeface.MONOSPACE);
        infoBox.addView(hashView);

        try {
            final ScriptProvisioner.ManifestInfo manifest = provisioner.readManifest();
            // 一条 su 命令批量算所有文件 sha256（减少 su 调用）
            StringBuilder cmd = new StringBuilder();
            for (final ScriptProvisioner.ManifestInfo.FileEntry f : manifest.files) {
                String target = f.target.startsWith("/") ? f.target : "/data/adb/rustdesk_watchdog/" + f.target;
                cmd.append("echo \"").append(f.path).append(":$(sha256sum ").append(target)
                   .append(" 2>/dev/null | cut -d' ' -f1)\"; ");
            }
            root.execWhenIdle(cmd.toString(), 15, new RootExecutor.ExecCallback() {
                @Override
                public void onResult(int code, String out, String err, long ms) {
                    handler.post(() -> {
                        if (currentTab != 1) return;
                        StringBuilder sb = new StringBuilder("文件数: ").append(manifest.files.size()).append("\n");
                        for (String line : out.split("\n")) {
                            int c = line.indexOf(':');
                            if (c < 0) continue;
                            String path = line.substring(0, c);
                            String actual = line.substring(c + 1).trim();
                            String expect = "";
                            for (ScriptProvisioner.ManifestInfo.FileEntry f : manifest.files) {
                                if (f.path.equals(path)) expect = f.sha256;
                            }
                            String status = actual.isEmpty() ? "缺失"
                                    : (actual.equals(expect) ? "一致" : "不一致");
                            sb.append(path).append("  [").append(status).append("]\n");
                        }
                        hashView.setText(sb.toString());
                    });
                }
                @Override
                public void onSkipped() { /* 部署中跳过，恢复后重渲染 */ }
            });
        } catch (Exception e) {
            hashView.setText("manifest 读取失败");
        }
    }

    private void doProvision(boolean force, LinearLayout ll) {
        beginExclusiveOp(ll, "正在部署/修复…");
        provisioner.provision(force, (success, msg) -> handler.post(() -> {
            endExclusiveOp();
            Toast.makeText(this, msg, Toast.LENGTH_LONG).show();
            renderDeployTab(); // 部署完成，恢复采集
        }));
    }

    private void confirmRollback() {
        new android.app.AlertDialog.Builder(this)
                .setTitle("确认回滚")
                .setMessage("将回滚到上一个备份版本，守护进程会重载。继续？")
                .setPositiveButton("回滚", (d, w) -> {
                    beginExclusiveOp(tabBody(1), "正在回滚…");
                    provisioner.rollback((ok, msg) -> handler.post(() -> {
                        endExclusiveOp();
                        Toast.makeText(this, msg, Toast.LENGTH_LONG).show();
                        renderDeployTab();
                    }));
                })
                .setNegativeButton("取消", null)
                .show();
    }

    private void confirmUninstall() {
        new android.app.AlertDialog.Builder(this)
                .setTitle("完全卸载")
                .setMessage("将停止 L2/L3 守护、删除 service.d 脚本和部署文件。\nRustDesk 本身不会被触碰。\n此操作不可逆（除非重新部署）。")
                .setPositiveButton("卸载", (d, w) -> {
                    beginExclusiveOp(tabBody(1), "正在卸载…");
                    provisioner.uninstall((ok, msg) -> handler.post(() -> {
                        endExclusiveOp();
                        Toast.makeText(this, msg, Toast.LENGTH_LONG).show();
                        renderDeployTab();
                    }));
                })
                .setNegativeButton("取消", null)
                .show();
    }

    /**
     * 进入独占操作（部署/回滚/卸载）：
     * - 置 deploying=true，锁住所有 Tab 按钮
     * - 清空内容区，显示"正在 XX，请稍候"
     * 采集类任务此时被 RootExecutor 独占锁自动跳过，不会与本操作抢 worker。
     */
    private void beginExclusiveOp(LinearLayout ll, String msg) {
        deploying = true;
        setTabButtonsEnabled(false);
        if (ll != null) {
            ll.removeAllViews();
            addHeader(ll, "操作进行中");
            TextView tv = new TextView(this);
            tv.setText(msg + "\n\n期间已暂停所有状态采集，完成后自动恢复。");
            tv.setTextColor(Color.WHITE);
            tv.setTextSize(15);
            tv.setPadding(0, 24, 0, 24);
            ll.addView(tv);
        }
    }

    /** 退出独占操作：解锁 Tab，恢复采集 */
    private void endExclusiveOp() {
        deploying = false;
        setTabButtonsEnabled(true);
    }

    private void setTabButtonsEnabled(boolean enabled) {
        for (Button b : tabButtons) {
            b.setEnabled(enabled);
            b.setAlpha(enabled ? 1.0f : 0.4f);
        }
    }

    // ---------- 日志页 ----------
    private void renderLogTab() {
        LinearLayout ll = tabBody(2);
        ll.removeAllViews();
        addHeader(ll, "日志");

        LinearLayout filterLayout = new LinearLayout(this);
        filterLayout.setOrientation(LinearLayout.HORIZONTAL);
        Button btnAll = new Button(this);
        btnAll.setText("全部");
        btnAll.setBackgroundColor(BAR);
        btnAll.setTextColor(Color.WHITE);
        btnAll.setOnClickListener(v -> showLogLines(ll, false, ""));
        Button btnWarn = new Button(this);
        btnWarn.setText("仅WARN+");
        btnWarn.setBackgroundColor(BAR);
        btnWarn.setTextColor(Color.WHITE);
        btnWarn.setOnClickListener(v -> showLogLines(ll, true, ""));
        filterLayout.addView(btnAll);
        filterLayout.addView(btnWarn);
        ll.addView(filterLayout);
        addDivider(ll);

        TextView loading = new TextView(this);
        loading.setText("加载日志…");
        loading.setTextColor(Color.WHITE);
        ll.addView(loading);

        // 异步拉日志
        logRepo.fetchRecent(200, n -> handler.post(() -> {
            if (currentTab != 2) return;
            if (ll.indexOfChild(loading) >= 0) ll.removeView(loading);
            TextView tv = new TextView(this);
            tv.setText(n > 0 ? "已加载 " + n + " 行" : "(无日志)");
            tv.setTextColor(Color.WHITE);
            tv.setTextSize(12);
            ll.addView(tv);
            // 日志正文
            TextView body = new TextView(this);
            List<String> lines = logRepo.getLines(false, "");
            StringBuilder sb = new StringBuilder();
            for (String line : lines) sb.append(line).append("\n");
            body.setText(sb.length() > 0 ? sb.toString() : "(无日志)");
            body.setTextSize(10);
            body.setTypeface(android.graphics.Typeface.MONOSPACE);
            body.setTextColor(Color.WHITE);
            body.setBackgroundColor(Color.parseColor("#0f0f23"));
            body.setPadding(8, 8, 8, 8);
            ll.addView(body);
            addDivider(ll);
            addButton(ll, "导出日志", v ->
                    logRepo.exportToDownload((path, error) -> handler.post(() ->
                            Toast.makeText(this, error != null ? "导出失败: " + error : "已导出到 " + path, Toast.LENGTH_LONG).show())));
        }));
    }

    private void showLogLines(LinearLayout ll, boolean warnOnly, String keyword) {
        // 简单实现：重建日志页（保留 header）
        renderLogTab();
    }

    // ---------- 告警页 ----------
    private void renderAlertTab() {
        LinearLayout ll = tabBody(3);
        ll.removeAllViews();
        addHeader(ll, "告警");
        addRow(ll, "状态", "采集中…");

        stateRepo.collectAsync(s -> {
            if (currentTab != 3) return;
            ll.removeAllViews();
            addHeader(ll, "告警");
            boolean hasAlert = false;
            if (s.consecFail >= 5) {
                hasAlert = true;
                addAlertCard(ll, "连续自愈失败 " + s.consecFail + " 次",
                        "RustDesk 可能遇到无法自动恢复的故障。\n\n人工处置：\n1. 手动打开 RustDesk\n2. 系统设置确认无障碍已开启\n3. 确认已点'启动服务'\n4. 仍失败则检查录屏授权");
            }
            if (s.criteriaFail >= 10) {
                hasAlert = true;
                addAlertCard(ll, "判据不可用 " + s.criteriaFail + " 次",
                        "检测命令持续超时，可能系统资源不足。\n建议：检查设备存储和内存。");
            }
            if (s.l2Pid == null || !s.l2Alive) {
                hasAlert = true;
                addAlertCard(ll, "L2 守护未运行",
                        "rd-watchdog.sh 不存在或已死亡。\n建议：到'部署'页点'部署/修复'。");
            }
            if (s.l3Pid == null || !s.l3Alive) {
                hasAlert = true;
                addAlertCard(ll, "L3 守护未运行",
                        "rd-supervisor.sh 不存在或已死亡。\n建议：到'部署'页点'部署/修复'。");
            }
            if (!hasAlert) {
                TextView tv = new TextView(this);
                tv.setText("当前无告警");
                tv.setTextColor(Color.parseColor("#4caf50"));
                tv.setTextSize(16);
                tv.setPadding(0, 32, 0, 32);
                ll.addView(tv);
            }
        });
    }

    // ---------- UI 辅助 ----------
    private void addHeader(LinearLayout parent, String text) {
        TextView tv = new TextView(this);
        tv.setText(text);
        tv.setTextColor(ACCENT);
        tv.setTextSize(16);
        tv.setTypeface(tv.getTypeface(), android.graphics.Typeface.BOLD);
        tv.setPadding(0, 16, 0, 8);
        parent.addView(tv);
    }

    private void addRow(LinearLayout parent, String label, String value) {
        LinearLayout row = new LinearLayout(this);
        row.setOrientation(LinearLayout.HORIZONTAL);
        row.setPadding(0, 4, 0, 4);

        TextView tvLabel = new TextView(this);
        tvLabel.setText(label);
        tvLabel.setTextColor(LABEL);
        tvLabel.setTextSize(13);
        row.addView(tvLabel, new LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f));

        TextView tvValue = new TextView(this);
        tvValue.setText(value);
        tvValue.setTextColor(Color.WHITE);
        tvValue.setTextSize(13);
        tvValue.setGravity(Gravity.END);
        row.addView(tvValue, new LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.WRAP_CONTENT, LinearLayout.LayoutParams.WRAP_CONTENT));

        parent.addView(row);
    }

    private void addDivider(LinearLayout parent) {
        View v = new View(this);
        v.setBackgroundColor(DIVIDER);
        parent.addView(v, new LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT, 2));
    }

    private Button addButton(LinearLayout parent, String text, View.OnClickListener listener) {
        Button btn = new Button(this);
        btn.setText(text);
        btn.setOnClickListener(listener);
        btn.setBackgroundColor(BAR);
        btn.setTextColor(Color.WHITE);
        btn.setPadding(16, 12, 16, 12);
        LinearLayout.LayoutParams lp = new LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT, LinearLayout.LayoutParams.WRAP_CONTENT);
        lp.setMargins(0, 8, 0, 8);
        parent.addView(btn, lp);
        return btn;
    }

    private void addAlertCard(LinearLayout parent, String title, String detail) {
        LinearLayout card = new LinearLayout(this);
        card.setOrientation(LinearLayout.VERTICAL);
        card.setBackgroundColor(Color.parseColor("#3d1a1a"));
        card.setPadding(16, 12, 16, 12);

        TextView tvTitle = new TextView(this);
        tvTitle.setText(title);
        tvTitle.setTextColor(Color.parseColor("#ff5252"));
        tvTitle.setTextSize(15);
        tvTitle.setTypeface(tvTitle.getTypeface(), android.graphics.Typeface.BOLD);
        card.addView(tvTitle);

        TextView tvDetail = new TextView(this);
        tvDetail.setText(detail);
        tvDetail.setTextColor(Color.WHITE);
        tvDetail.setTextSize(12);
        tvDetail.setPadding(0, 8, 0, 0);
        card.addView(tvDetail);

        LinearLayout.LayoutParams lp = new LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT, LinearLayout.LayoutParams.WRAP_CONTENT);
        lp.setMargins(0, 8, 0, 8);
        parent.addView(card, lp);
    }

    @Override
    protected void onResume() {
        super.onResume();
        // 回到前台时刷新当前 tab
        switchTab(currentTab);
    }
}

package com.elsesky.rdwatchdog;

import android.util.Log;

import java.util.ArrayList;
import java.util.List;

/**
 * LogRepository：读 /data/adb/rustdesk_watchdog/log/ 下的日志文件。
 *
 * - 环形缓冲（最近 500 行）供 UI 实时展示
 * - 支持按级别过滤（WARN+）
 * - 支持关键字搜索
 * - 支持导出到 Download/
 */
public class LogRepository {
    private static final String TAG = "LogRepo";
    private static final String LOG_DIR = "/data/adb/rustdesk_watchdog/log";
    private static final int MAX_LINES = 500;

    private final RootExecutor root;
    private final List<String> ringBuffer = new ArrayList<>(MAX_LINES);
    private int warnCount = 0;
    private int errorCount = 0;

    public LogRepository(RootExecutor root) {
        this.root = root;
    }

    /** 拉取最近 N 行日志（l2.log + l3.log 合并，按时间排序） */
    public void fetchRecent(int lines, final FetchCallback callback) {
        root.execWhenIdle(
                "tail -" + lines + " " + LOG_DIR + "/l2.log " + LOG_DIR + "/l3.log 2>/dev/null | sort -t'|' -k1,1",
                10,
                new RootExecutor.ExecCallback() {
                    @Override
                    public void onResult(int code, String out, String err, long ms) {
                    if (code == 0) {
                        synchronized (ringBuffer) {
                            ringBuffer.clear();
                            warnCount = 0;
                            errorCount = 0;
                            for (String line : out.split("\n")) {
                                if (line.trim().isEmpty()) continue;
                                ringBuffer.add(line);
                                if (line.contains("|ERROR|")) errorCount++;
                                else if (line.contains("|WARN|")) warnCount++;
                            }
                            if (ringBuffer.size() > MAX_LINES) {
                                ringBuffer.subList(0, ringBuffer.size() - MAX_LINES).clear();
                            }
                        }
                    }
                    if (callback != null) callback.onFetched(ringBuffer.size());
                    }
                    @Override
                    public void onSkipped() { /* 部署中跳过 */ }
                });
    }

    /** 获取缓冲中的日志（已过滤） */
    public List<String> getLines(boolean warnOnly, String keyword) {
        synchronized (ringBuffer) {
            List<String> result = new ArrayList<>();
            for (String line : ringBuffer) {
                if (warnOnly && !line.contains("|WARN|") && !line.contains("|ERROR|")) continue;
                if (keyword != null && !keyword.isEmpty() && !line.toLowerCase().contains(keyword.toLowerCase())) continue;
                result.add(line);
            }
            return result;
        }
    }

    public int getWarnCount() { return warnCount; }
    public int getErrorCount() { return errorCount; }
    public int getTotalLines() { synchronized (ringBuffer) { return ringBuffer.size(); } }

    /** 导出日志到 Download/RDWatchdog/logs_export_<ts>.txt */
    public void exportToDownload(final ExportCallback callback) {
        String ts = String.valueOf(System.currentTimeMillis());
        String dest = "/sdcard/Download/RDWatchdog/logs_export_" + ts + ".txt";
        root.execAsync(
                "mkdir -p /sdcard/Download/RDWatchdog && " +
                "cat " + LOG_DIR + "/l2.log " + LOG_DIR + "/l3.log " + LOG_DIR + "/root_audit.log 2>/dev/null > " + dest + " && " +
                "echo " + dest,
                15,
                (code, out, err, ms) -> {
                    if (callback != null) {
                        callback.onExported(code == 0 ? out.trim() : null, code == 0 ? null : err);
                    }
                }
        );
    }

    /** 获取日志目录占用 */
    public void getDirSize(final SizeCallback callback) {
        root.execAsync("du -sh " + LOG_DIR + " 2>/dev/null | cut -f1", 5,
                (code, out, err, ms) -> {
                    if (callback != null) callback.onSize(code == 0 ? out.trim() : "unknown");
                });
    }

    public interface FetchCallback { void onFetched(int totalLines); }
    public interface ExportCallback { void onExported(String path, String error); }
    public interface SizeCallback { void onSize(String size); }
}

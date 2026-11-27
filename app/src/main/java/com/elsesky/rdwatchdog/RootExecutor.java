package com.elsesky.rdwatchdog;

import android.os.SystemClock;
import android.util.Log;

import java.io.BufferedReader;
import java.io.File;
import java.io.FileReader;
import java.io.FileWriter;
import java.io.IOException;
import java.util.concurrent.BlockingQueue;
import java.util.concurrent.LinkedBlockingQueue;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;

/**
 * RootExecutor：统一 su -c 执行入口。
 *
 * 设计要点：
 * - 单线程串行队列（HC-14）：避免并发 su 导致 Magisk 锁竞争
 * - 超时保护：waitFor(timeout) + destroyForcibly
 * - 审计日志：每条命令 + 退出码 + 耗时写入 /data/adb/rustdesk_watchdog/log/root_audit.log
 * - 防注入：禁止把外部输入直接拼进命令（调用方必须用参数化方式）
 */
public class RootExecutor {
    private static final String TAG = "RootExecutor";
    private static final String AUDIT_LOG = "/data/adb/rustdesk_watchdog/log/root_audit.log";
    private static final int DEFAULT_TIMEOUT_SEC = 10;

    private final BlockingQueue<Runnable> queue = new LinkedBlockingQueue<>();
    private final AtomicBoolean running = new AtomicBoolean(false);
    private final Thread worker;

    /**
     * 全局独占锁：部署/回滚/卸载等"重操作"持锁期间，
     * 所有"采集类"轻量任务（collectAsync / 心跳 / 日志拉取）必须让路——
     * 否则重操作自己提交的 execSync 会和采集任务在同一个单线程队列里互相排队，
     * 导致采集永远卡"采集中"（这是部署卡死的根因）。
     *
     * 用法：
     *   重操作：root.runExclusive(() -> { ... 内部可 execSync ... });
     *   采集  ：root.execWhenIdle(cmd, cb)  —— 锁被持有时直接跳过回调（不阻塞）
     */
    private final java.util.concurrent.Semaphore exclusiveLock = new java.util.concurrent.Semaphore(1);
    private volatile boolean exclusiveHeld = false;

    /** 重操作入口：持独占锁执行（同步，调用方应在后台线程调） */
    public void runExclusive(Runnable action) {
        exclusiveLock.acquireUninterruptibly();
        exclusiveHeld = true;
        try {
            action.run();
        } finally {
            exclusiveHeld = false;
            exclusiveLock.release();
        }
    }

    /** 锁是否正被重操作持有 */
    public boolean isExclusiveHeld() {
        return exclusiveHeld;
    }

    public RootExecutor() {
        worker = new Thread(() -> {
            while (!Thread.interrupted()) {
                try {
                    Runnable task = queue.take();
                    task.run();
                } catch (InterruptedException e) {
                    Thread.currentThread().interrupt();
                    break;
                } catch (Exception e) {
                    Log.e(TAG, "worker error", e);
                }
            }
        }, "RootExecutor-Worker");
        worker.setDaemon(true);
        worker.start();
    }

    /**
     * fire-and-forget：启动 su 命令后立即返回，【不读 stdout/stderr、不等待】。
     * 专用于"启动后台守护进程"这类不需要返回值的场景（reloadDaemons）。
     *
     * 为什么需要：`setsid sh xxx &` 启动的后台进程可能继承 su 的 stdout 管道，
     * 导致 execAsync 的 readStream 永远等不到 EOF —— 部署就卡在 reload 这步。
     * 不读管道、不等进程，直接从 worker 线程 fire 出去即可。
     */
    public void execFireAndForget(String command) {
        queue.add(() -> {
            try {
                ProcessBuilder pb = new ProcessBuilder("su", "-c", command);
                pb.redirectErrorStream(true);
                // 不读取管道，直接启动；子进程自己管 stdout
                Process p = pb.start();
                // 给子进程一点时间真正启动，但不阻塞等待
                p.waitFor(2, TimeUnit.SECONDS);
                // 不 destroy —— 让后台守护继续跑
            } catch (Exception e) {
                Log.w(TAG, "fire-and-forget fail", e);
            }
        });
    }

    /**
     * 采集类任务入口：独占锁被重操作持有时【直接跳过】（回调 onSkipped），
     * 不入队、不阻塞、不堆积。普通采集（状态/心跳/日志）都应走这个而不是 execAsync。
     */
    public void execWhenIdle(String command, int timeoutSec, ExecCallback callback) {
        if (exclusiveHeld) {
            if (callback != null) callback.onSkipped();
            return;
        }
        execAsync(command, timeoutSec, callback);
    }

    /**
     * 异步执行 root 命令，结果通过 callback 回调。
     * @param command 完整命令（调用方负责确保无注入）
     * @param timeoutSec 超时秒数
     * @param callback 回调 (exitCode, stdout, stderr, elapsedMs)
     */
    public void execAsync(String command, int timeoutSec, ExecCallback callback) {
        queue.add(() -> {
            long start = SystemClock.elapsedRealtime();
            int exitCode = -1;
            String stdout = "", stderr = "";
            try {
                ProcessBuilder pb = new ProcessBuilder("su", "-c", command);
                pb.redirectErrorStream(false);
                Process p = pb.start();

                // 关键：stdout 和 stderr 必须【并发】读取。
                // 若串行（先读完 stdout 再读 stderr），当子进程往 stderr 写满管道缓冲
                // （~64KB）时，子进程阻塞在写 stderr，而父进程在等 stdout EOF ——
                // 双方互等，worker 线程永久卡死（这是部署卡"执行中"的根因）。
                // 用独立线程读 stderr，主读线程读 stdout，都读完再 wait。
                final Process proc = p;
                final StringBuilder errBuf = new StringBuilder();
                Thread errThread = new Thread(() -> {
                    try { errBuf.append(readStream(proc.getErrorStream())); }
                    catch (IOException ignore) {}
                }, "RootErrReader");
                errThread.setDaemon(true);
                errThread.start();

                stdout = readStream(p.getInputStream());
                errThread.join(10_000); // 等 stderr 读完（带超时兜底）
                stderr = errBuf.toString();

                boolean finished = p.waitFor(timeoutSec, TimeUnit.SECONDS);
                if (!finished) {
                    p.destroyForcibly();
                    stderr += "\n[timeout after " + timeoutSec + "s]";
                    exitCode = -1;
                } else {
                    exitCode = p.exitValue();
                }
            } catch (IOException e) {
                stderr = e.getMessage();
                exitCode = -1;
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
                stderr = "interrupted";
                exitCode = -1;
            }
            long elapsed = SystemClock.elapsedRealtime() - start;

            // 审计日志
            auditLog(command, exitCode, elapsed);

            if (callback != null) {
                callback.onResult(exitCode, stdout, stderr, elapsed);
            }
        });
    }

    /**
     * 同步执行（仅用于测试/初始化，禁止在 UI 线程调用）。
     */
    public ExecResult execSync(String command, int timeoutSec) {
        final ExecResult[] holder = new ExecResult[1];
        final Object lock = new Object();
        execAsync(command, timeoutSec, (code, out, err, ms) -> {
            holder[0] = new ExecResult(code, out, err, ms);
            synchronized (lock) { lock.notifyAll(); }
        });
        synchronized (lock) {
            try {
                while (holder[0] == null) lock.wait(DEFAULT_TIMEOUT_SEC * 2000L);
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
            }
        }
        return holder[0] != null ? holder[0] : new ExecResult(-1, "", "sync timeout", 0);
    }

    /** 检查 root 是否可用 */
    public boolean checkRoot() {
        ExecResult r = execSync("id", 5);
        return r.code == 0 && r.stdout.contains("uid=0");
    }

    /**
     * 写审计日志。直接同步执行（不走队列）——
     * 若走 execAsync 会递归（execAsync 结束又调 auditLog → 再 execAsync → 雪崩 OOM）。
     * 本方法只在 worker 线程被调用，直接 ProcessBuilder 跑一次 su 写文件，阻塞可接受。
     */
    private void auditLog(String command, int exitCode, long elapsedMs) {
        try {
            long now = System.currentTimeMillis();
            String safeCmd = command
                    .replaceAll("[\\r\\n]+", " ")
                    .replaceAll("'", "");
            String line = now + "|" + safeCmd + "|exit=" + exitCode + "|ms=" + elapsedMs;
            String b64 = android.util.Base64.encodeToString(line.getBytes(), android.util.Base64.NO_WRAP);
            ProcessBuilder pb = new ProcessBuilder("su", "-c",
                    "mkdir -p " + AUDIT_LOG.substring(0, AUDIT_LOG.lastIndexOf('/')) +
                    " && echo " + b64 + " | base64 -d >> " + AUDIT_LOG);
            Process p = pb.start();
            boolean ok = p.waitFor(3, TimeUnit.SECONDS);
            if (!ok) p.destroyForcibly();
        } catch (Exception e) {
            // 审计日志失败不影响主流程
            Log.w(TAG, "audit fail", e);
        }
    }

    private String readStream(java.io.InputStream is) throws IOException {
        StringBuilder sb = new StringBuilder();
        BufferedReader br = new BufferedReader(new java.io.InputStreamReader(is));
        char[] buf = new char[4096];
        int n;
        while ((n = br.read(buf)) != -1) {
            sb.append(buf, 0, n);
            if (sb.length() > 65536) break; // 防 OOM：最多读 64KB
        }
        return sb.toString();
    }

    public interface ExecCallback {
        void onResult(int exitCode, String stdout, String stderr, long elapsedMs);
        // 采集任务被独占锁跳过时回调（默认空实现，普通 execAsync 不会触发）
        default void onSkipped() {}
    }

    public static class ExecResult {
        public final int code;
        public final String stdout;
        public final String stderr;
        public final long elapsedMs;

        public ExecResult(int code, String stdout, String stderr, long elapsedMs) {
            this.code = code;
            this.stdout = stdout;
            this.stderr = stderr;
            this.elapsedMs = elapsedMs;
        }
    }
}

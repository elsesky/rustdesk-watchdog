package com.elsesky.rdwatchdog;

import android.content.Context;
import android.util.Log;

import java.io.BufferedReader;
import java.io.IOException;
import java.io.InputStream;
import java.io.InputStreamReader;
import java.security.MessageDigest;
import java.util.ArrayList;
import java.util.List;

/**
 * ScriptProvisioner：资产解包、版本决策、原子部署、优雅重载、回滚。
 *
 * 决策表（§5.1）：
 *   设备无 version 文件        → FRESH（全量部署）
 *   APK version > 设备 version  → UPGRADE（备份旧版 + 部署新版）
 *   APK version < 设备 version  → DOWNGRADE（拒绝写入，红色告警）
 *   版本相同但哈希不一致        → TAMPERED（默认只告警，可强制覆盖）
 *   版本相同且哈希一致          → OK（无操作）
 *
 * 原子部署（§5.3）：
 *   每个文件先写 .tmp，校验 sha256 后 mv 覆盖（原子操作）
 *   service.d 脚本单独处理（不在 deploy_root 内）
 *
 * 回滚（§5.5）：
 *   升级前备份到 deploy_root/backup/<oldVersion>_<epoch>/
 *   回滚 = 从备份目录恢复 + 重载守护
 */
public class ScriptProvisioner {
    private static final String TAG = "Provisioner";
    private static final String DEPLOY = "/data/adb/rustdesk_watchdog";
    private static final String SERVICE_D = "/data/adb/service.d/99-rd-boot.sh";
    private static final String ASSET_ROOT = "rdwatchdog";

    private final Context context;
    private final RootExecutor root;

    public ScriptProvisioner(Context context, RootExecutor root) {
        this.context = context;
        this.root = root;
    }

    /** 从 APK assets 读取 manifest.json 并解析 */
    public ManifestInfo readManifest() throws IOException {
        StringBuilder sb = new StringBuilder();
        try (InputStream is = context.getAssets().open(ASSET_ROOT + "/manifest.json");
             BufferedReader br = new BufferedReader(new InputStreamReader(is))) {
            char[] buf = new char[4096];
            int n;
            while ((n = br.read(buf)) != -1) sb.append(buf, 0, n);
        }
        return ManifestInfo.parse(sb.toString());
    }

    /**
     * 执行部署/升级/修复。
     * @param forceOverwrite TAMPERED 时是否强制覆盖
     * @param callback 回调 (result, message)
     */
    public void provision(boolean forceOverwrite, final ProvisionCallback callback) {
        new Thread(() -> {
            // 持独占锁执行整个部署流程：期间所有采集类任务（execWhenIdle）自动跳过，
            // 不再与本流程的 execSync 抢 worker 队列 —— 彻底解决部署卡死
            root.runExclusive(() -> doProvisionLocked(forceOverwrite, callback));
        }, "Provisioner-Deploy").start();
    }

    private void doProvisionLocked(boolean forceOverwrite, final ProvisionCallback callback) {
            try {
                ManifestInfo manifest = readManifest();
                int apkVersion = manifest.moduleVersion;

                // 读设备版本
                RootExecutor.ExecResult verResult = root.execSync(
                        "cat " + DEPLOY + "/etc/version 2>/dev/null", 5);
                String deviceVersionStr = verResult.code == 0 ? verResult.stdout.trim() : "";
                int deviceVersion = 0;
                try {
                    deviceVersion = Integer.parseInt(deviceVersionStr);
                } catch (NumberFormatException e) {
                    deviceVersion = 0; // 无版本文件 = FRESH
                }

                String decision;
                if (deviceVersion == 0) {
                    decision = "FRESH";
                } else if (apkVersion > deviceVersion) {
                    decision = "UPGRADE";
                } else if (apkVersion < deviceVersion) {
                    decision = "DOWNGRADE";
                } else {
                    // 版本相同，检查哈希
                    decision = checkHashes(manifest);
                }

                Log.i(TAG, "decision=" + decision + " apk=" + apkVersion + " device=" + deviceVersion);

                switch (decision) {
                    case "FRESH":
                        doDeploy(manifest, false);
                        break;
                    case "UPGRADE":
                        doBackup(deviceVersionStr);
                        doDeploy(manifest, true);
                        break;
                    case "DOWNGRADE":
                        callback.onResult(false, "DOWNGRADE rejected: device v" + deviceVersion + " > apk v" + apkVersion);
                        return;
                    case "TAMPERED":
                        if (forceOverwrite) {
                            doDeploy(manifest, true);
                        } else {
                            callback.onResult(false, "TAMPERED detected (hash mismatch). Use force overwrite to repair.");
                            return;
                        }
                        break;
                    case "OK":
                        callback.onResult(true, "Already up to date (v" + apkVersion + ")");
                        return;
                }

                // 重载守护
                reloadDaemons();
                callback.onResult(true, decision + " v" + deviceVersion + "→v" + apkVersion + " done");

            } catch (Exception e) {
                Log.e(TAG, "provision error", e);
                callback.onResult(false, "Error: " + e.getMessage());
            }
    }

    /** 回滚到上一版 */
    public void rollback(final ProvisionCallback callback) {
        new Thread(() -> {
            root.runExclusive(() -> doRollbackLocked(callback));
        }, "Provisioner-Rollback").start();
    }

    private void doRollbackLocked(final ProvisionCallback callback) {
            try {
                // 找最新的备份目录
                RootExecutor.ExecResult r = root.execSync(
                        "ls -dt " + DEPLOY + "/backup/*/ 2>/dev/null | head -1", 5);
                if (r.code != 0 || r.stdout.trim().isEmpty()) {
                    callback.onResult(false, "No backup found");
                    return;
                }
                String backupDir = r.stdout.trim();
                Log.i(TAG, "rollback from " + backupDir);

                // 停守护
                stopDaemons();

                // 恢复文件
                root.execSync(
                        "cp -r " + backupDir + "/* " + DEPLOY + "/ && " +
                        "echo " + backupDir + "/etc/version | cut -d/ -f1 > /dev/null", 10);

                // 重载
                reloadDaemons();
                callback.onResult(true, "Rolled back from " + backupDir);
            } catch (Exception e) {
                callback.onResult(false, "Rollback error: " + e.getMessage());
            }
    }

    /** 完全卸载自愈（不碰 RustDesk） */
    public void uninstall(final ProvisionCallback callback) {
        new Thread(() -> {
            root.runExclusive(() -> doUninstallLocked(callback));
        }, "Provisioner-Uninstall").start();
    }

    private void doUninstallLocked(final ProvisionCallback callback) {
            try {
                stopDaemons();
                root.execSync("rm -f " + SERVICE_D, 5);
                root.execSync("rm -rf " + DEPLOY + "/bin " + DEPLOY + "/etc " + DEPLOY + "/run", 10);
                // 保留 log/ 供排查
                callback.onResult(true, "Uninstalled (logs kept)");
            } catch (Exception e) {
                callback.onResult(false, "Uninstall error: " + e.getMessage());
            }
    }

    /** 检查哈希一致性 */
    private String checkHashes(ManifestInfo manifest) {
        for (ManifestInfo.FileEntry f : manifest.files) {
            String check = f.target.startsWith("/") ? f.target : DEPLOY + "/" + f.target;
            RootExecutor.ExecResult r = root.execSync(
                    "sha256sum " + check + " 2>/dev/null | cut -d' ' -f1", 5);
            if (r.code != 0) return "TAMPERED"; // 文件缺失
            String actual = r.stdout.trim();
            if (!actual.equals(f.sha256)) return "TAMPERED";
        }
        return "OK";
    }

    private void doDeploy(ManifestInfo manifest, boolean isUpgrade) {
        // 建目录
        root.execSync("mkdir -p " + DEPLOY + "/{bin,etc,log,run}", 5);

        // 部署每个文件（原子：.tmp → sha256 校验 → mv）
        for (ManifestInfo.FileEntry f : manifest.files) {
            deployFile(f, manifest);
        }

        // 部署 service.d
        if (manifest.serviceD != null) {
            deployServiceD(manifest.serviceD);
        }

        // 写版本文件
        root.execSync("echo " + manifest.moduleVersion + " > " + DEPLOY + "/etc/version", 3);

        // 写 manifest（供后续校验）——base64 传递避免 shell 引号注入
        String manifestB64 = android.util.Base64.encodeToString(
                manifest.rawJson.getBytes(), android.util.Base64.NO_WRAP);
        root.execSync("echo " + manifestB64 + " | base64 -d > " + DEPLOY + "/etc/manifest.json", 5);

        // 生成 config.env（从 default）
        root.execSync(
                "if [ ! -f " + DEPLOY + "/etc/config.env ]; then " +
                "cp " + DEPLOY + "/etc/config.default.env " + DEPLOY + "/etc/config.env; " +
                "fi", 5);
    }

    private void deployFile(ManifestInfo.FileEntry f, ManifestInfo manifest) {
        String target = DEPLOY + "/" + f.target;
        String tmp = target + ".tmp";

        // 从 assets 复制到设备（通过 root 写）
        // 方案：APK 读 asset → base64 → root 解码写入
        try {
            InputStream is = context.getAssets().open(ASSET_ROOT + "/" + f.path);
            byte[] data = readAll(is);
            is.close();

            // 校验 APK 内哈希
            String apkHash = sha256(data);
            if (!apkHash.equals(f.sha256)) {
                Log.e(TAG, "APK asset hash mismatch for " + f.path);
                return;
            }

            // base64 编码后通过 root 写入
            String b64 = android.util.Base64.encodeToString(data, android.util.Base64.NO_WRAP);
            root.execSync("echo '" + b64 + "' | base64 -d > " + tmp, 10);

            // 校验设备端哈希
            RootExecutor.ExecResult verify = root.execSync(
                    "sha256sum " + tmp + " | cut -d' ' -f1", 5);
            if (verify.code != 0 || !verify.stdout.trim().equals(f.sha256)) {
                Log.e(TAG, "device hash mismatch for " + f.path);
                root.execSync("rm -f " + tmp, 3);
                return;
            }

            // 设权限 + 原子移动
            root.execSync("chmod " + f.mode + " " + tmp + " && mv " + tmp + " " + target, 5);

        } catch (IOException e) {
            Log.e(TAG, "deploy file error " + f.path, e);
        }
    }

    private void deployServiceD(ManifestInfo.ServiceDEntry sd) {
        String target = sd.target;
        String tmp = target + ".tmp";
        try {
            InputStream is = context.getAssets().open(ASSET_ROOT + "/" + sd.path);
            byte[] data = readAll(is);
            is.close();

            String apkHash = sha256(data);
            if (!apkHash.equals(sd.sha256)) {
                Log.e(TAG, "service.d asset hash mismatch");
                return;
            }

            String b64 = android.util.Base64.encodeToString(data, android.util.Base64.NO_WRAP);
            root.execSync("echo '" + b64 + "' | base64 -d > " + tmp, 10);

            RootExecutor.ExecResult verify = root.execSync(
                    "sha256sum " + tmp + " | cut -d' ' -f1", 5);
            if (verify.code != 0 || !verify.stdout.trim().equals(sd.sha256)) {
                root.execSync("rm -f " + tmp, 3);
                return;
            }

            root.execSync("chmod " + sd.mode + " " + tmp + " && mv " + tmp + " " + target, 5);
        } catch (IOException e) {
            Log.e(TAG, "deploy service.d error", e);
        }
    }

    private void doBackup(String versionStr) {
        String ts = String.valueOf(System.currentTimeMillis() / 1000);
        String backupDir = DEPLOY + "/backup/" + versionStr + "_" + ts;
        root.execSync(
                "mkdir -p " + backupDir + " && " +
                "cp -r " + DEPLOY + "/bin " + DEPLOY + "/etc " + DEPLOY + "/run " + backupDir + "/ 2>/dev/null", 10);
        Log.i(TAG, "backup to " + backupDir);
    }

    private void stopDaemons() {
        root.execSync("pkill -f rd-watchdog.sh 2>/dev/null; pkill -f rd-supervisor.sh 2>/dev/null", 5);
    }

    private void reloadDaemons() {
        // fire-and-forget：启动后台守护不读管道、不等待。
        // 若用 execSync，setsid 后台进程继承 su 的 stdout 管道 → readStream 等不到 EOF → 部署卡死。
        root.execFireAndForget(
                "cd " + DEPLOY + " && " +
                "setsid sh bin/rd-watchdog.sh </dev/null >/dev/null 2>&1 & " +
                "sleep 2 && " +
                "setsid sh bin/rd-supervisor.sh </dev/null >/dev/null 2>&1 &");
        // 给守护一点启动时间
        try { Thread.sleep(3000); } catch (InterruptedException e) { Thread.currentThread().interrupt(); }
    }

    private byte[] readAll(InputStream is) throws IOException {
        java.io.ByteArrayOutputStream bos = new java.io.ByteArrayOutputStream();
        byte[] buf = new byte[4096];
        int n;
        while ((n = is.read(buf)) != -1) bos.write(buf, 0, n);
        return bos.toByteArray();
    }

    private String sha256(byte[] data) {
        try {
            MessageDigest md = MessageDigest.getInstance("SHA-256");
            byte[] hash = md.digest(data);
            StringBuilder sb = new StringBuilder();
            for (byte b : hash) sb.append(String.format("%02x", b));
            return sb.toString();
        } catch (Exception e) {
            return "";
        }
    }

    public interface ProvisionCallback {
        void onResult(boolean success, String message);
    }

    /** manifest.json 解析 */
    public static class ManifestInfo {
        public int schemaVersion;
        public int moduleVersion;
        public String moduleVersionName;
        public String deployRoot;
        public List<FileEntry> files = new ArrayList<>();
        public ServiceDEntry serviceD;
        public String rawJson;

        public static class FileEntry {
            public String path, target, mode, owner, role, sha256;
        }

        public static class ServiceDEntry {
            public String path, target, mode, sha256;
        }

        /** 极简 JSON 解析（不依赖外部库） */
        public static ManifestInfo parse(String json) {
            ManifestInfo m = new ManifestInfo();
            m.rawJson = json;
            m.moduleVersion = extractInt(json, "module_version");
            m.moduleVersionName = extractStr(json, "module_version_name");
            m.deployRoot = extractStr(json, "deploy_root");
            m.schemaVersion = extractInt(json, "schema_version");

            // 解析 files 数组
            int filesStart = json.indexOf("\"files\"");
            if (filesStart > 0) {
                int arrStart = json.indexOf('[', filesStart);
                int arrEnd = findMatchingBracket(json, arrStart);
                String arrJson = json.substring(arrStart, arrEnd + 1);
                // 逐对象解析
                int searchFrom = 0;
                while (true) {
                    int objStart = arrJson.indexOf('{', searchFrom);
                    if (objStart < 0) break;
                    int objEnd = arrJson.indexOf('}', objStart);
                    if (objEnd < 0) break;
                    String obj = arrJson.substring(objStart, objEnd + 1);
                    FileEntry fe = new FileEntry();
                    fe.path = extractStr(obj, "path");
                    fe.target = extractStr(obj, "target");
                    fe.mode = extractStr(obj, "mode");
                    fe.owner = extractStr(obj, "owner");
                    fe.role = extractStr(obj, "role");
                    fe.sha256 = extractStr(obj, "sha256");
                    if (fe.path != null && fe.sha256 != null) m.files.add(fe);
                    searchFrom = objEnd + 1;
                }
            }

            // 解析 service_d
            int sdStart = json.indexOf("\"service_d\"");
            if (sdStart > 0) {
                int objStart = json.indexOf('{', sdStart);
                int objEnd = json.indexOf('}', objStart);
                if (objEnd > 0) {
                    String obj = json.substring(objStart, objEnd + 1);
                    m.serviceD = new ServiceDEntry();
                    m.serviceD.path = extractStr(obj, "path");
                    m.serviceD.target = extractStr(obj, "target");
                    m.serviceD.mode = extractStr(obj, "mode");
                    m.serviceD.sha256 = extractStr(obj, "sha256");
                }
            }
            return m;
        }

        private static int extractInt(String json, String key) {
            int i = json.indexOf("\"" + key + "\"");
            if (i < 0) return 0;
            int colon = json.indexOf(':', i);
            int end = colon + 1;
            while (end < json.length() && (Character.isDigit(json.charAt(end)) || json.charAt(end) == ' ')) end++;
            try { return Integer.parseInt(json.substring(colon + 1, end).trim()); }
            catch (Exception e) { return 0; }
        }

        private static String extractStr(String json, String key) {
            int i = json.indexOf("\"" + key + "\"");
            if (i < 0) return null;
            int colon = json.indexOf(':', i);
            int q1 = json.indexOf('"', colon + 1);
            if (q1 < 0) return null;
            int q2 = json.indexOf('"', q1 + 1);
            if (q2 < 0) return null;
            return json.substring(q1 + 1, q2);
        }

        private static int findMatchingBracket(String s, int start) {
            int depth = 0;
            for (int i = start; i < s.length(); i++) {
                if (s.charAt(i) == '[') depth++;
                else if (s.charAt(i) == ']') { depth--; if (depth == 0) return i; }
            }
            return s.length() - 1;
        }
    }
}

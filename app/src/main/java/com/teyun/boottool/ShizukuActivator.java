package com.teyun.boottool;

import android.util.Base64;

import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.List;

/** 对应 jdwp_shi.py：经 cmdexecutor 以 root 身份把 Shizuku 以 root 模式启动。 */
final class ShizukuActivator {

    interface Exec {
        String run(String command) throws Exception;
    }

    interface Log {
        void log(String msg);
    }

    private static final String PKG = "moe.shizuku.privileged.api";
    private static final String LOG_FILE = "/data/local/tmp/jdwp_shi.log";
    private static final int B64_CHUNK = 428;
    private static final String TMP = "/data/local/tmp";
    private static final String SHIM_DIR = "/data/local/tmp/shizuku_bin";
    private static final String SHIM_PM = SHIM_DIR + "/pm";
    private static final String NEW_STARTER = "/data/local/tmp/shizuku_starter_new";
    private static final String NEW_LOG_FILE = "/data/local/tmp/jdwp_shi_new.log";
    private static final String GREP = "/system/bin/grep";
    private static final String SAFE_PATH = SHIM_DIR + ":/system/bin:/system/xbin:/vendor/bin";
    private static final String[] CANDIDATES = {
            "/storage/emulated/0/Android/data/" + PKG + "/start.sh",
            "/data/media/0/Android/data/" + PKG + "/start.sh",
            "/data/local/tmp/shizuku/start.sh",
    };

    private static final String PS_SCAN = "for p in /proc/[0-9]*;do " + GREP
            + " -qaE 'ShizukuService|shizuku_server' $p/cmdline&&echo ${p#/proc/};done";

    private static final String MAKE_SHIM = """
            export PATH=/system/bin:/system/xbin:/vendor/bin:$PATH
            D=/data/local/tmp/shizuku_bin
            mkdir -p $D
            APK=$(/system/bin/cmd package path moe.shizuku.privileged.api 2>/dev/null | cut -d: -f2- | head -1)
            if [ -z "$APK" ]; then
              APK=$(ls /data/app/*moe.shizuku*/base.apk /data/app/*/*moe.shizuku*/base.apk 2>/dev/null | head -1)
            fi
            if [ -z "$APK" ]; then
              echo "NOAPK"
              exit 1
            fi
            {
              echo '#!/system/bin/sh'
              echo "if [ \\"$1\\" = \\"path\\" ]; then echo \\"package:$APK\\"; exit 0; fi"
              echo 'exec /system/bin/cmd package "$@"'
            } > $D/pm
            chmod 755 $D/pm
            echo "verify: $(PATH=$D:$PATH pm path moe.shizuku.privileged.api 2>&1)"
            echo "SHIM_OK $APK"
            """;

    private static final String DIAG = """
            ORIG=$PATH
            export PATH=/system/bin:/system/xbin:/vendor/bin:$PATH
            echo "===== 0. PATH ====="
            echo "原始: $ORIG"
            echo "补后: $PATH"
            echo "===== 1. 身份 ====="
            id
            echo "scontext=$(cat /proc/self/attr/current 2>&1)"
            echo "===== 2. /system/bin ====="
            ls -l /system/bin/pm /system/bin/cmd /system/bin/sh 2>&1
            ls -Z /system/bin/pm 2>&1
            echo "--- pm 全文（34 字节的脚本）---"
            cat /system/bin/pm 2>&1
            echo "--- /vendor/bin 里有什么 ---"
            ls /vendor/bin 2>&1 | head -30
            echo "===== 3. 真跑一次 ====="
            pm path moe.shizuku.privileged.api 2>&1
            echo "rc_pm=$?"
            /system/bin/cmd package path moe.shizuku.privileged.api 2>&1
            echo "rc_cmd=$?"
            echo "===== 4. manager APK ====="
            ls -d /data/app/*moe.shizuku* /data/app/*/*moe.shizuku* 2>/dev/null
            ls -l /data/app/*moe.shizuku*/base.apk 2>/dev/null
            echo "===== 5. starter 字串 ====="
            ls -l /data/local/tmp/shizuku_starter 2>&1
            grep -ao "pm path[^ ]*" /data/local/tmp/shizuku_starter 2>&1 | head -3
            grep -ao "PATH=[^ ]*" /data/local/tmp/shizuku_starter 2>&1 | head -3
            echo "===== 6. shim 现状 ====="
            ls -l /data/local/tmp/shizuku_bin 2>&1
            cat /data/local/tmp/shizuku_bin/pm 2>&1
            echo "===== 7. start.sh 两个视图 ====="
            ls -l /data/media/0/Android/data/moe.shizuku.privileged.api/ 2>&1
            ls -l /storage/emulated/0/Android/data/moe.shizuku.privileged.api/ 2>&1
            echo "===== 8. 新版启动器 ====="
            dumpsys package moe.shizuku.privileged.api 2>/dev/null | grep -m1 versionName
            APK2=$(/system/bin/cmd package path moe.shizuku.privileged.api 2>/dev/null | cut -d: -f2- | head -1)
            echo "APK2=$APK2"
            ls -l $(dirname "$APK2")/lib/*/libshizuku.so 2>&1
            ls -l /data/local/tmp/shizuku_starter_new 2>&1
            cat /data/local/tmp/jdwp_shi_new.log 2>&1 | tail -20
            echo "===== END ====="
            """;

    private final Exec exec;
    private final Log log;

    ShizukuActivator(Exec exec, Log log) {
        this.exec = exec;
        this.log = log;
    }

    /** 返回是否已让 Shizuku server 跑起来（已是运行状态也返回 true）。 */
    boolean activate() throws Exception {
        log.log("== 0/3 检查 Shizuku server 状态 ==");
        List<String> ps = pids();
        if (!ps.isEmpty()) {
            log.log("Shizuku server 已在运行：pid " + join(ps));
            return true;
        }
        log.log("未运行");

        log.log("== 1/3 安装 pm shim ==");
        String shimOut = runScript(MAKE_SHIM, "jdwp_shim.sh");
        String shimLine = null;
        for (String l : shimOut.split("\n")) {
            String s = l.trim();
            if (s.startsWith("SHIM_OK") || s.equals("NOAPK")) shimLine = s;
        }
        if (shimLine == null || !shimLine.startsWith("SHIM_OK")) {
            log.log("✗ 找不到 manager APK，没法造 pm shim");
            if (!shimOut.trim().isEmpty()) log.log(shimOut.trim());
            return false;
        }
        String apk = shimLine.substring("SHIM_OK".length()).trim();
        log.log("manager APK: " + apk);
        log.log("pm shim 就位: " + SHIM_PM);

        log.log("== 2/3 定位启动器（新版 libshizuku.so / 旧版 start.sh）==");
        List<String> found = probe();
        String newStarter = findNewStarter(apk);
        if (newStarter != null) {
            log.log("新版启动器: " + newStarter + " ✓");
        } else {
            log.log("新版启动器: APK 内无 lib/*/libshizuku.so ✗");
        }
        for (String p : CANDIDATES) {
            log.log("旧版 " + p + " " + (found.contains(p) ? "✓" : "✗"));
        }

        boolean attempted = false;
        if (newStarter != null) {
            attempted = true;
            log.log("尝试新版启动器 " + newStarter);
            String out = runScript(newStartScript(newStarter, apk), "jdwp_shi_new.sh");
            showLog(out);
            List<String> now = pids();
            if (!now.isEmpty()) {
                log.log("✓ Shizuku server 已起来（新版）：pid " + join(now));
                return true;
            }
            log.log("✗ 新版启动器没起来" + (found.isEmpty() ? "" : "，尝试旧版 start.sh"));
        }

        if (!found.isEmpty()) {
            attempted = true;
            for (String path : found) {
                log.log("尝试旧版 " + path);
                String out = exec.run(startCmd(path, 3, true));
                showLog(out);
                List<String> now = pids();
                if (!now.isEmpty()) {
                    log.log("✓ Shizuku server 已起来（旧版）：pid " + join(now));
                    return true;
                }
                log.log("✗ 这个位置没起来，换下一个");
            }
        }

        if (!attempted) {
            log.log("✗ 新版无 lib/*/libshizuku.so，旧版候选 start.sh 也都不存在。旧版请先手动打开 "
                    + "Shizuku 选一次 root 方式启动（可以失败）再重试；新版请确认 Shizuku 已安装（>=13.6.0）");
            return false;
        }

        log.log("✗ 所有候选都试过，server 仍然没起来");
        try {
            String diag = runScript(DIAG, "jdwp_diag.sh");
            log.log("---- 环境体检 ----\n" + diag.trim());
        } catch (Exception ignored) {
        }
        return false;
    }

    private List<String> pids() throws Exception {
        String out = exec.run(PS_SCAN);
        List<String> r = new ArrayList<>();
        for (String l : out.split("\n")) {
            String s = l.trim();
            if (!s.isEmpty() && s.matches("\\d+") && Integer.parseInt(s) > 0) r.add(s);
        }
        return r;
    }

    private String runScript(String text, String name) throws Exception {
        String remote = TMP + "/" + name;
        pushScript(text, remote);
        return exec.run("/system/bin/sh " + remote);
    }

    private void pushScript(String text, String remote) throws Exception {
        if (!text.endsWith("\n")) text += "\n";
        String b64 = Base64.encodeToString(text.getBytes(StandardCharsets.UTF_8), Base64.NO_WRAP);
        for (int i = 0, idx = 0; i < b64.length(); i += B64_CHUNK, idx++) {
            String part = b64.substring(i, Math.min(b64.length(), i + B64_CHUNK));
            String op = idx == 0 ? ">" : ">>";
            exec.run("echo " + part + "|base64 -d" + op + remote);
        }
    }

    private String findNewStarter(String apk) throws Exception {
        int slash = apk.lastIndexOf('/');
        if (slash <= 0) return null;
        String dir = apk.substring(0, slash);
        String out = exec.run("ls '" + dir + "'/lib/*/libshizuku.so 2>/dev/null | head -n 1");
        for (String l : out.split("\n")) {
            String s = l.trim();
            if (s.endsWith("/libshizuku.so")) return s;
        }
        return null;
    }

    private static String newStartScript(String lib, String apk) {
        return "#!/system/bin/sh\n"
                + "export PATH=/system/bin:/system/xbin:/vendor/bin:$PATH\n"
                + "D=" + NEW_STARTER + "\n"
                + "cp '" + lib + "' $D 2>&1 || { echo COPY_FAIL; exit 1; }\n"
                + "chmod 755 $D\n"
                + "(echo RUN; $D --apk='" + apk + "') > " + NEW_LOG_FILE + " 2>&1 &\n"
                + "/system/bin/sleep 3\n"
                + "/system/bin/cat " + NEW_LOG_FILE + "\n";
    }

    private List<String> probe() throws Exception {
        StringBuilder sb = new StringBuilder();
        for (int i = 0; i < CANDIDATES.length; i++) {
            if (i > 0) sb.append(';');
            sb.append("test -f ").append(CANDIDATES[i]).append("&&echo ").append(i + 1);
        }
        String out = exec.run(sb.toString());
        List<String> found = new ArrayList<>();
        for (String l : out.split("\n")) {
            String s = l.trim();
            if (!s.matches("\\d+")) continue;
            int idx = Integer.parseInt(s);
            if (idx >= 1 && idx <= CANDIDATES.length && !found.contains(CANDIDATES[idx - 1])) {
                found.add(CANDIDATES[idx - 1]);
            }
        }
        return found;
    }

    private static String startCmd(String path, int wait, boolean shim) {
        String p = shim ? SAFE_PATH : "/system/bin:/system/xbin:/vendor/bin";
        return "(echo RUN;PATH=" + p + ":$PATH /system/bin/sh " + path + ")>" + LOG_FILE
                + " 2>&1 & /system/bin/sleep " + wait + ";/system/bin/cat " + LOG_FILE;
    }

    private void showLog(String text) {
        List<String> lines = new ArrayList<>();
        for (String l : text.split("\n")) {
            if (!l.trim().isEmpty()) lines.add(l);
        }
        int from = Math.max(0, lines.size() - 16);
        for (int i = from; i < lines.size(); i++) log.log("    " + lines.get(i));
    }

    private static String join(List<String> list) {
        StringBuilder sb = new StringBuilder();
        for (int i = 0; i < list.size(); i++) {
            if (i > 0) sb.append(", ");
            sb.append(list.get(i));
        }
        return sb.toString();
    }
}

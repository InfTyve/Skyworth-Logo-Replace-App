package com.teyun.boottool;

import android.util.Base64;

import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.List;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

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
    private static final String NEW_LOG_FILE_2 = "/data/local/tmp/jdwp_shi_new2.log";
    private static final String GREP = "/system/bin/grep";
    private static final String SAFE_PATH = SHIM_DIR + ":/system/bin:/system/xbin:/vendor/bin";
    private static final String[] CANDIDATES = {
            "/storage/emulated/0/Android/data/" + PKG + "/start.sh",
            "/data/media/0/Android/data/" + PKG + "/start.sh",
            "/data/local/tmp/shizuku/start.sh",
    };

    // cmdexecutor 的回复并不保证是干净的 stdout（旧版日志里出现过 "0 RUN"，开头会拼退出码）。
    // 所以所有解析都改成「自己打标记 + 正则从整段回复里取值」，不做整行 equals / endsWith。
    private static final Pattern APK_PATH = Pattern.compile("(/[^\\s:'\"]+/base\\.apk)");
    private static final Pattern LIB_PATH = Pattern.compile("LIBSHIZUKU=(/[^\\s'\"]+/libshizuku\\.so)");
    private static final Pattern HIT = Pattern.compile("HIT=(\\d+)");
    private static final Pattern SH_PID = Pattern.compile("SHPID=(\\d+)");

    // 不能再用不带锚点的 'ShizukuService|shizuku_server'：正在跑扫描的那个
    // sh 自己的 cmdline 里就带着这两个字（命令串本身），会把自己当成 server
    // （日志里每次 pid 都不一样：3681 / 993 / 3258，全是扫描自己的 shell）。
    // 锚定到 argv[0]：真 server 的 /proc/pid/cmdline 以 shizuku_server 开头
    // （--nice-name=shizuku_server 生效后），扫描 shell 以 /system/bin/sh 开头
    // 永远匹配不上，不需要靠 $$ 排除自身。
    private static final String PS_SCAN = "for p in /proc/[0-9]*;do " + GREP
            + " -qaE '^shizuku_server|--nice-name=shizuku[_]server|^/system/bin/app_process.*Shizuku[S]ervice'"
            + " $p/cmdline&&echo SHPID=${p#/proc/};done";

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
              echo 'if [ "$1" = "path" ]; then'
              echo "  echo package:$APK"
              echo '  exit 0'
              echo 'fi'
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
            echo "sdk=$(getprop ro.build.version.sdk 2>&1)"
            echo "===== 2. /system/bin ====="
            ls -l /system/bin/pm /system/bin/cmd /system/bin/sh 2>&1
            ls -Z /system/bin/pm 2>&1
            echo "--- pm 全文（34 字节的脚本）---"
            cat /system/bin/pm 2>&1
            echo "===== 3. 真跑一次 ====="
            pm path moe.shizuku.privileged.api 2>&1
            echo "rc_pm=$?"
            /system/bin/cmd package path moe.shizuku.privileged.api 2>&1
            echo "rc_cmd=$?"
            echo "===== 4. manager APK ====="
            ls -d /data/app/*moe.shizuku* /data/app/*/*moe.shizuku* 2>/dev/null
            echo "===== 5. starter 字串 ====="
            ls -l /data/local/tmp/shizuku_starter 2>&1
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
            ls -l $(dirname "$APK2")/lib/ 2>&1
            ls -l $(dirname "$APK2")/lib/*/libshizuku.so 2>&1
            echo "===== 9. 新版尝试留下的痕迹 ====="
            ls -l /data/local/tmp/shizuku_starter_new 2>&1
            ls -l /data/local/tmp/jdwp_shi_new*.sh 2>&1
            echo "--- jdwp_shi_new.sh 头两行 ---"
            head -2 /data/local/tmp/jdwp_shi_new.sh 2>&1
            echo "--- jdwp_shi_new.log ---"
            cat /data/local/tmp/jdwp_shi_new.log 2>&1 | tail -20
            echo "--- jdwp_shi_new2.log ---"
            cat /data/local/tmp/jdwp_shi_new2.log 2>&1 | tail -20
            echo "===== END ====="
            """;

    // 在 APK 目录下找新版 starter；$1 = APK 所在目录（长路径走参数，不走命令串）。
    private static final String FIND_NEW = """
            export PATH=/system/bin:/system/xbin:/vendor/bin:$PATH
            D="$1"
            for f in "$D"/lib/*/libshizuku.so; do
              [ -f "$f" ] && echo "LIBSHIZUKU=$f"
            done
            exit 0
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
        String apk = firstGroup(APK_PATH, shimOut);
        if (apk == null) {
            log.log("✗ 找不到 manager APK，没法造 pm shim");
            if (!shimOut.trim().isEmpty()) log.log(shimOut.trim());
            return false;
        }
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

            log.log("尝试新版启动器（--apk）" + newStarter);
            String out = runScript(newStartScript(newStarter, apk, true), "jdwp_shi_new.sh");
            showLog(out);
            List<String> now = waitForServer();
            if (!now.isEmpty()) {
                log.log("✓ Shizuku server 已起来（新版）：pid " + join(now));
                return true;
            }

            log.log("✗ --apk 方式没起来，改走 pm path 再试一次");
            out = runScript(newStartScript(newStarter, apk, false), "jdwp_shi_new2.sh");
            showLog(out);
            now = waitForServer();
            if (!now.isEmpty()) {
                log.log("✓ Shizuku server 已起来（新版/pm path）：pid " + join(now));
                return true;
            }
            log.log("✗ 新版启动器两种方式都没起来" + (found.isEmpty() ? "" : "，尝试旧版 start.sh"));
        }

        if (!found.isEmpty()) {
            attempted = true;
            for (String path : found) {
                log.log("尝试旧版 " + path);
                String out = exec.run(startCmd(path, 3, true));
                showLog(out);
                // 别只查一次：电视盒子 app_process 冷启动慢，server 经常在
                // 3~10 秒后才出现在 /proc 里（之前就是这里查早了，第一次报失败，
                // 紧接着体检期间 server 自己起来了，第二次点才显示已在运行）。
                List<String> now = waitForServer();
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

        // 放弃前最后再等一轮：上面最后一次尝试可能只是起得慢。
        List<String> late = waitForServer();
        if (!late.isEmpty()) {
            log.log("✓ Shizuku server 已起来（晚到）：pid " + join(late));
            return true;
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
        Matcher m = SH_PID.matcher(out);
        while (m.find()) {
            String pid = m.group(1);
            if (!r.contains(pid) && Integer.parseInt(pid) > 1) r.add(pid);
        }
        return r;
    }

    /**
     * starter fork 出 app_process 就退出了，真正 server 进程出现要等几秒
     * （电视盒子冷启动 JVM 慢，实测 3~10 秒）。轮询最多 ~12 秒。
     */
    private List<String> waitForServer() throws Exception {
        for (int i = 0; i < 6; i++) {
            if (i > 0) {
                try {
                    exec.run("/system/bin/sleep 2");
                } catch (Exception ignored) {
                }
            }
            List<String> now = pids();
            if (!now.isEmpty()) return now;
        }
        return new ArrayList<>();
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
        // 注意：不要在一条命令里把 4 个 ABI 的 test -f 拼起来 —— 路径含
        // 长包名+随机后缀时整条会到 800+ 字节，直接触发 cmdexecutor 的
        // "请求超长: 816 字节 > 511" 异常，连旧版 start.sh 都来不及试。
        // 改成推一份小脚本、把 APK 目录当参数传进去，长度固定 ~130 字节。
        String remote = TMP + "/jdwp_find_new.sh";
        pushScript(FIND_NEW, remote);
        String out = exec.run("/system/bin/sh " + remote + " '" + dir + "'");
        return firstGroup(LIB_PATH, out);
    }

    /**
     * 新版 Shizuku（>=13.6.0）的启动器就是 APK 里的 libshizuku.so（ELF 可执行）。
     * useApk=true 时传 --apk=；false 时不传，让 starter 自己 popen("pm path ...")（走 shim）。
     */
    private static String newStartScript(String lib, String apk, boolean useApk) {
        String logFile = useApk ? NEW_LOG_FILE : NEW_LOG_FILE_2;
        String args = useApk ? (" --apk='" + apk + "'") : "";
        return "#!/system/bin/sh\n"
                + "export PATH=" + SAFE_PATH + ":$PATH\n"
                + "D=" + NEW_STARTER + "\n"
                + "rm -f $D\n"
                + "cp '" + lib + "' $D 2>&1 || { echo COPY_FAIL; exit 1; }\n"
                + "chmod 755 $D\n"
                + "(echo RUN; $D" + args + ") > " + logFile + " 2>&1 &\n"
                + "/system/bin/sleep 3\n"
                + "/system/bin/cat " + logFile + "\n";
    }

    private List<String> probe() throws Exception {
        StringBuilder sb = new StringBuilder();
        for (int i = 0; i < CANDIDATES.length; i++) {
            if (i > 0) sb.append(';');
            sb.append("test -f '").append(CANDIDATES[i]).append("'&&echo HIT=").append(i + 1);
        }
        String out = exec.run(sb.toString());
        List<String> found = new ArrayList<>();
        Matcher m = HIT.matcher(out);
        while (m.find()) {
            int idx = Integer.parseInt(m.group(1));
            if (idx >= 1 && idx <= CANDIDATES.length) {
                String p = CANDIDATES[idx - 1];
                if (!found.contains(p)) found.add(p);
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

    private static String firstGroup(Pattern p, String text) {
        if (text == null) return null;
        Matcher m = p.matcher(text);
        return m.find() ? m.group(1) : null;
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
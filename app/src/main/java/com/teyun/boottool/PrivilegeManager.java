package com.teyun.boottool;

import android.content.Context;

import com.topjohnwu.superuser.Shell;

import java.io.BufferedReader;
import java.io.ByteArrayInputStream;
import java.io.File;
import java.io.FileOutputStream;
import java.io.InputStreamReader;
import java.nio.charset.StandardCharsets;

import rikka.shizuku.Shizuku;
import rikka.shizuku.ShizukuRemoteProcess;

/**
 * 统一特权层：屏蔽 Shizuku(root 模式) 与 Magisk(root) 两种授权的 shell 执行差异。
 *
 * 约定：
 *  - Shizuku 需 root 模式启动（UID 0），否则无权写 /data/local 与 provider。
 *  - Magisk 通过 libsu 拿 root。
 *  - 多行脚本通过写成临时文件 + sh 执行，避免 heredoc 在单行参数里失效。
 */
public class PrivilegeManager {

    public static final String TAG = "BootTool.Priv";

    public enum Mode { NONE, SHIZUKU, MAGISK }

    private final Context ctx;
    // 静态共享：MainActivity 检测一次，FilePickerActivity 等其他 Activity 直接复用
    private static volatile Mode sMode = Mode.NONE;
    private static volatile String sDetail = "";
    private volatile Mode mode = Mode.NONE;
    private volatile String detail = "";

    public PrivilegeManager(Context ctx) {
        this(ctx, true);
    }

    /** sharedState=true 时沿用全局授权状态（避免每个 Activity 重复探测）。 */
    public PrivilegeManager(Context ctx, boolean sharedState) {
        this.ctx = ctx.getApplicationContext();
        if (sharedState) {
            this.mode = sMode;
            this.detail = sDetail;
        }
        try {
            Shell.enableVerboseLogging = BuildConfig.DEBUG_LOG;
            Shell.setDefaultBuilder(Shell.Builder.create()
                    .setFlags(Shell.FLAG_MOUNT_MASTER | Shell.FLAG_REDIRECT_STDERR)
                    .setTimeout(30));
        } catch (Throwable ignored) {
            // libsu 已初始化过时重复 setDefaultBuilder 会抛异常，忽略即可
        }
    }

    /** 异步探测可用通道（优先 Shizuku root，其次 Magisk）。 */
    public void detect(DetectCallback cb) {
        new Thread(() -> {
            Mode found = Mode.NONE;
            StringBuilder sb = new StringBuilder();

            // 1) Shizuku
            try {
                if (Shizuku.pingBinder()) {
                    int uid = Shizuku.getUid();
                    sb.append("Shizuku binder OK, uid=").append(uid).append("\n");
                    if (uid == 0) {
                        // 进一步确认拿到的是否真是 root shell
                        ExecResult t = execViaShizuku("id -u");
                        if (t.success && "0".equals(t.output.trim())) {
                            found = Mode.SHIZUKU;
                            sb.append("Shizuku 以 root 模式运行，可用\n");
                        } else {
                            sb.append("Shizuku uid=0 但 shell 非 root: ").append(t.output).append("\n");
                        }
                    } else {
                        sb.append("Shizuku 为 shell 模式(uid ").append(uid)
                          .append(")，无权修改系统，请用 root 模式启动\n");
                    }
                } else {
                    sb.append("Shizuku 未运行\n");
                }
            } catch (Throwable t) {
                sb.append("Shizuku 探测异常: ").append(t.getMessage()).append("\n");
            }

            // 2) Magisk / root
            if (found == Mode.NONE) {
                try {
                    Shell.Result r = Shell.cmd("id -u").exec();
                    String out = r.getOut().isEmpty() ? "" : r.getOut().get(0);
                    sb.append("libsu id -u = ").append(out).append("\n");
                    if (r.isSuccess() && "0".equals(out.trim())) {
                        found = Mode.MAGISK;
                        sb.append("Magisk/root 可用\n");
                    } else {
                        sb.append("未获得 root\n");
                    }
                } catch (Throwable t) {
                    sb.append("libsu 探测异常: ").append(t.getMessage()).append("\n");
                }
            }

            mode = found;
            detail = sb.toString();
            sMode = found;      // 同步到全局，供其他 Activity 复用
            sDetail = detail;
            if (cb != null) cb.onDetected(found, detail);
        }, "priv-detect").start();
    }

    public Mode getMode() { return mode; }
    public String getDetail() { return detail; }
    public boolean isRoot() { return mode == Mode.SHIZUKU || mode == Mode.MAGISK; }

    /** 统一执行入口：多行脚本自动写成临时文件用 sh 执行。 */
    public ExecResult exec(String cmd) {
        if (cmd.contains("\n")) {
            String scriptPath = writeScript(cmd);
            if (scriptPath == null) return new ExecResult(false, "写脚本文件失败");
            return execRaw("sh " + scriptPath);
        }
        return execRaw(cmd);
    }

    private ExecResult execRaw(String cmd) {
        switch (mode) {
            case SHIZUKU: return execViaShizuku(cmd);
            case MAGISK: return execViaMagisk(cmd);
            default: return new ExecResult(false, "无可用特权通道");
        }
    }

    private String writeScript(String script) {
        try {
            File dir = new File(ctx.getFilesDir(), "staging");
            if (!dir.exists() && !dir.mkdirs()) return null;
            File f = new File(dir, "cmd_" + System.currentTimeMillis() + ".sh");
            try (FileOutputStream fos = new FileOutputStream(f)) {
                fos.write(script.getBytes(StandardCharsets.UTF_8));
                fos.flush();
            }
            f.setReadable(true, false);
            return f.getAbsolutePath();
        } catch (Throwable t) {
            return null;
        }
    }

    private ExecResult execViaMagisk(String cmd) {
        try {
            Shell.Result r = Shell.cmd(cmd).exec();
            StringBuilder sb = new StringBuilder();
            for (String s : r.getOut()) sb.append(s).append('\n');
            for (String s : r.getErr()) sb.append(s).append('\n');
            return new ExecResult(r.isSuccess(), sb.toString().trim());
        } catch (Throwable t) {
            return new ExecResult(false, "libsu 执行失败: " + t.getMessage());
        }
    }

    private ExecResult execViaShizuku(String cmd) {
        try {
            ShizukuRemoteProcess p = Shizuku.newProcess(new String[]{"sh", "-c", cmd}, null, null);
            StringBuilder sb = new StringBuilder();
            try (BufferedReader br = new BufferedReader(new InputStreamReader(p.getInputStream()))) {
                String line;
                while ((line = br.readLine()) != null) sb.append(line).append('\n');
            }
            try (BufferedReader br = new BufferedReader(new InputStreamReader(p.getErrorStream()))) {
                String line;
                while ((line = br.readLine()) != null) sb.append(line).append('\n');
            }
            int code = p.waitFor();
            return new ExecResult(code == 0, sb.toString().trim());
        } catch (Throwable t) {
            return new ExecResult(false, "Shizuku 执行失败: " + t.getMessage());
        }
    }

    public interface DetectCallback {
        void onDetected(Mode mode, String detail);
    }

    public static class ExecResult {
        public final boolean success;
        public final String output;
        public ExecResult(boolean success, String output) {
            this.success = success;
            this.output = output == null ? "" : output;
        }
        @Override public String toString() {
            return (success ? "[OK] " : "[FAIL] ") + output;
        }
    }
}

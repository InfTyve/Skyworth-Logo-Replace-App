package com.teyun.boottool;

import android.content.Context;

import java.io.BufferedReader;
import java.io.IOException;
import java.io.InputStreamReader;
import java.text.SimpleDateFormat;
import java.util.ArrayList;
import java.util.Date;
import java.util.List;
import java.util.Locale;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;

/** 提权工具的后台执行器：串行调度操作、维护通道状态与日志。 */
public final class PocRootManager {

    public interface Listener {
        void onLog(String line);

        default void onChannelChanged(Channel ch) {
        }
    }

    public enum Channel { NONE, CMDEXECUTOR, SKYRM }

    private static final int MAX_HISTORY = 400;
    private static final PocRootManager INSTANCE = new PocRootManager();

    public static PocRootManager get() {
        return INSTANCE;
    }

    private final CopyOnWriteArrayList<Listener> listeners = new CopyOnWriteArrayList<>();
    private final List<String> history = new ArrayList<>();
    private final ExecutorService worker = Executors.newSingleThreadExecutor(r -> {
        Thread t = new Thread(r, "poc-root");
        t.setDaemon(false);
        return t;
    });
    private final SimpleDateFormat sdf = new SimpleDateFormat("HH:mm:ss", Locale.getDefault());

    private Context appCtx;
    private AdbClient adb;
    private volatile Channel activeChannel = Channel.NONE;

    private interface Action {
        void run() throws Exception;
    }

    private PocRootManager() {
    }

    public synchronized void init(Context ctx) {
        if (appCtx == null) appCtx = ctx.getApplicationContext();
    }

    public void addListener(Listener l) {
        if (l == null) return;
        listeners.addIfAbsent(l);
        List<String> snapshot;
        synchronized (history) {
            snapshot = new ArrayList<>(history);
        }
        for (String line : snapshot) l.onLog(line);
        l.onChannelChanged(activeChannel);
    }

    public void removeListener(Listener l) {
        listeners.remove(l);
    }

    public synchronized void log(String msg) {
        final String line = "[" + sdf.format(new Date()) + "] " + msg;
        synchronized (history) {
            history.add(line);
            if (history.size() > MAX_HISTORY) history.remove(0);
        }
        for (Listener l : listeners) l.onLog(line);
    }

    public Channel getActiveChannel() {
        return activeChannel;
    }

    /** 切换终端命令与 Shizuku 激活所使用的执行通道。 */
    public void selectChannel(Channel ch) {
        if (ch != Channel.CMDEXECUTOR && ch != Channel.SKYRM) return;
        if (ch == activeChannel) return;
        activeChannel = ch;
        log("执行通道切换为: " + channelName(ch));
        for (Listener l : listeners) l.onChannelChanged(ch);
    }

    static String channelName(Channel ch) {
        if (ch == Channel.CMDEXECUTOR) return "cmdexecutor";
        if (ch == Channel.SKYRM) return "skyrmserver";
        return "未选择";
    }

    public void startCmdexecutorPoc() {
        submit(() -> {
            log("=== cmdexecutor 提权 ===");
            ensureAdb();
            CmdexecutorChannel ch = new CmdexecutorChannel(adb, CmdexecutorChannel.DEFAULT_PKG, this::log);
            String out = ch.exec("id").trim();
            log("cmdexecutor 回复: " + (out.isEmpty() ? "(空)" : out));
            if (out.contains("uid=0")) {
                selectChannel(Channel.CMDEXECUTOR);
                log("✓ cmdexecutor 提权成功（uid=0）");
            } else {
                log("✗ 未取得 root 权限");
            }
        });
    }

    public void startSkyrmPoc() {
        submit(() -> {
            log("=== skyrmserver 提权 ===");
            ensureAdb();
            SkyRmExecutor sr = new SkyRmExecutor(appCtx, adb, this::log);
            String out = sr.exec("id").trim();
            log("skyrmserver 回复: " + (out.isEmpty() ? "(空)" : out.trim()));
            if (out.contains("uid=0")) {
                selectChannel(Channel.SKYRM);
                log("✓ skyrmserver 提权成功（uid=0）");
            } else {
                log("✗ 未取得 root 权限");
            }
        });
    }

    public void activateShizuku() {
        activateShizuku(activeChannel == Channel.SKYRM ? Channel.SKYRM : Channel.CMDEXECUTOR);
    }

    public void activateShizuku(final Channel via) {
        final Channel ch = via == Channel.SKYRM ? Channel.SKYRM : Channel.CMDEXECUTOR;
        submit(() -> {
            log("=== 激活 Shizuku（root 模式，通道: " + channelName(ch) + "）===");
            ensureAdb();
            ShizukuActivator.Exec exec = ch == Channel.SKYRM
                    ? new SkyRmExecutor(appCtx, adb, this::log)::exec
                    : new CmdexecutorChannel(adb, CmdexecutorChannel.DEFAULT_PKG, this::log)::exec;
            ShizukuActivator sa = new ShizukuActivator(exec, this::log);
            if (sa.activate()) {
                selectChannel(ch);
                log("✓ Shizuku root 模式已激活");
            } else {
                log("✗ 激活失败");
            }
        });
    }

    public void sendShellCommand(final String command) {
        if (command == null || command.trim().isEmpty()) {
            log("命令为空");
            return;
        }
        final String cmd = command.trim();
        submit(() -> {
            log("$ " + cmd);
            if (activeChannel == Channel.NONE) {
                log("✗ 请先执行 cmdexecutor 提权 或 skyrmserver 提权");
                return;
            }
            ensureAdb();
            String out;
            if (activeChannel == Channel.CMDEXECUTOR) {
                CmdexecutorChannel ch = new CmdexecutorChannel(adb, CmdexecutorChannel.DEFAULT_PKG, this::log);
                out = ch.exec(cmd);
            } else {
                SkyRmExecutor sr = new SkyRmExecutor(appCtx, adb, this::log);
                out = sr.exec(cmd);
            }
            String text = out == null ? "" : out.trim();
            log(text.isEmpty() ? "(无输出)" : text);
        });
    }

    private void submit(Action action) {
        worker.execute(() -> {
            try {
                action.run();
            } catch (Throwable t) {
                String msg = t.getMessage();
                log("✗ " + (msg == null || msg.isEmpty() ? t.toString() : msg));
            }
        });
    }

    private AdbClient ensureAdb() throws Exception {
        if (adb != null && adb.isConnected()) return adb;
        adb = null;
        int port = adbTcpPort();
        log("连接本机 adbd 127.0.0.1:" + port + " ...");
        try {
            adb = AdbClient.connect(appCtx, "127.0.0.1", port, 6000, this::log);
        } catch (Exception e) {
            throw new IOException("连接 adbd 失败(" + e.getMessage()
                    + ")，请确认电视已开启网络调试（端口 " + port + "）");
        }
        log("adbd 已连接");
        return adb;
    }

    private int adbTcpPort() {
        try {
            Process p = new ProcessBuilder("/system/bin/getprop", "service.adb.tcp.port")
                    .redirectErrorStream(true).start();
            BufferedReader br = new BufferedReader(new InputStreamReader(p.getInputStream()));
            String line = br.readLine();
            br.close();
            p.waitFor();
            if (line != null && line.trim().matches("\\d+")) {
                int port = Integer.parseInt(line.trim());
                if (port > 0) return port;
            }
        } catch (Exception ignored) {
        }
        return 5555;
    }
}

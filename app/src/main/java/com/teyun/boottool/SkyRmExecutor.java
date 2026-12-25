package com.teyun.boottool;

import android.content.Context;
import android.util.Base64;

import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.nio.charset.StandardCharsets;

/** 对应 SKYRoot-shell：经 adb shell 用 root_shell.dex 调 SkyRMService 执行命令。 */
final class SkyRmExecutor {

    private static final String DEX_REMOTE = "/data/local/tmp/root_shell.dex";
    private static final String OUT_FILE = "/data/local/tmp/skyrm_shell_out.txt";
    private static final int DEX_PUSH_CHUNK = 512;

    private final AdbClient adb;
    private final Context ctx;
    private final AdbClient.LogSink sink;
    private boolean dexReady;

    SkyRmExecutor(Context ctx, AdbClient adb, AdbClient.LogSink sink) {
        this.ctx = ctx.getApplicationContext();
        this.adb = adb;
        this.sink = sink;
    }

    /** 执行一条命令并返回 SkyRMService 输出。 */
    String exec(String command) throws Exception {
        ensureDexPushed();
        String b64 = Base64.encodeToString(command.getBytes(StandardCharsets.UTF_8),
                Base64.NO_WRAP);
        String out = adb.shell("CLASSPATH=" + DEX_REMOTE + " app_process32 /system/bin RootShell "
                + b64, 60000);
        if (out.contains("app_process32") && (out.contains("not found") || out.contains("inaccessible"))) {
            out = adb.shell("CLASSPATH=" + DEX_REMOTE + " app_process /system/bin RootShell "
                    + b64, 60000);
        }
        if (out.contains("no SkyRMService binder")) {
            throw new IOException("没有 SkyRMService binder（设备不支持 SkyRM 提权）");
        }
        String result = adb.shell("cat " + OUT_FILE + " 2>/dev/null", 10000);
        if (result.isEmpty() && !out.trim().isEmpty() && sink != null) {
            sink.log("skyrm 执行输出: " + out.trim());
        }
        return result;
    }

    private void ensureDexPushed() throws Exception {
        if (dexReady) return;
        byte[] dex = readAsset("root_shell.dex");
        String stat = adb.shell("stat -c %s " + DEX_REMOTE + " 2>/dev/null", 10000).trim();
        if (!String.valueOf(dex.length).equals(stat)) {
            if (sink != null) sink.log("推送 root_shell.dex 到 " + DEX_REMOTE + " ...");
            String b64 = Base64.encodeToString(dex, Base64.NO_WRAP);
            for (int i = 0, idx = 0; i < b64.length(); i += DEX_PUSH_CHUNK, idx++) {
                String part = b64.substring(i, Math.min(b64.length(), i + DEX_PUSH_CHUNK));
                String op = idx == 0 ? ">" : ">>";
                adb.shell("echo " + part + " | base64 -d " + op + " " + DEX_REMOTE, 15000);
            }
            adb.shell("chmod 644 " + DEX_REMOTE, 10000);
        }
        dexReady = true;
    }

    private byte[] readAsset(String name) throws IOException {
        try (InputStream is = ctx.getAssets().open(name)) {
            ByteArrayOutputStream bos = new ByteArrayOutputStream();
            byte[] buf = new byte[4096];
            int n;
            while ((n = is.read(buf)) > 0) bos.write(buf, 0, n);
            return bos.toByteArray();
        }
    }
}

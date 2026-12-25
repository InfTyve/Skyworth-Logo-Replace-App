package com.teyun.boottool;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.List;

/**
 * 对应 jdwp_socket.py：连上本机 adbd 的 `jdwp:<pid>` 通道，在 uid=1000 的
 * debuggable 进程里经 android.net.LocalSocket 调用 /dev/socket/cmdexecutor。
 */
final class CmdexecutorChannel {

    static final String SOCK_PATH = "/dev/socket/cmdexecutor";
    static final int MAX_PAYLOAD = 511;
    static final String DEFAULT_PKG = "me.phh.treble.app";
    private static final String BREAK_CLASS_SIG = "Landroid/app/ActivityThread;";
    private static final String BREAK_METHOD = "handleReceiver";
    private static final int BREAK_TIMEOUT_MS = 20000;

    private final AdbClient adb;
    private final String pkg;
    private final AdbClient.LogSink sink;

    CmdexecutorChannel(AdbClient adb, String pkg, AdbClient.LogSink sink) {
        this.adb = adb;
        this.pkg = pkg;
        this.sink = sink;
    }

    static byte[] buildFrame(int pid, String command) throws IOException {
        byte[] payload = (pid + "|" + command).getBytes(StandardCharsets.UTF_8);
        if (payload.length > MAX_PAYLOAD) {
            throw new IOException("请求超长：" + payload.length + " 字节 > " + MAX_PAYLOAD);
        }
        byte[] out = new byte[2 + payload.length];
        out[0] = (byte) (payload.length & 0xff);
        out[1] = (byte) ((payload.length >> 8) & 0xff);
        System.arraycopy(payload, 0, out, 2, payload.length);
        return out;
    }

    static byte[] parseReply(byte[] data) {
        if (data == null || data.length < 2) return new byte[0];
        int n = (data[0] & 0xff) | ((data[1] & 0xff) << 8);
        n = Math.max(0, Math.min(n, data.length - 2));
        byte[] out = new byte[n];
        System.arraycopy(data, 2, out, 0, n);
        return out;
    }

    /** 执行一条命令并返回 cmdexecutor 的文本回复。 */
    String exec(String command) throws Exception {
        String pid = findBridgePid();
        byte[] frame = buildFrame(Integer.parseInt(pid), command);
        AdbClient.AdbStream stream = adb.open("jdwp:" + pid, 8000);
        JdwpClient j = null;
        int reqId = -1;
        long evTid = -1;
        try {
            j = JdwpClient.open(stream);
            j.setReadTimeoutMs(15000);
            long rt = j.classBySig(BREAK_CLASS_SIG);
            JdwpClient.MethodInfo mi = j.findMethodLoose(rt, BREAK_METHOD);
            reqId = j.setBreakpoint(rt, mi.mid);
            triggerBreakpoint();
            JdwpClient.Packet pkt = j.waitPacket(BREAK_TIMEOUT_MS);
            if (pkt == null || pkt.isReply) {
                throw new IOException("断点没命中（触发 broadcast 没生效）");
            }
            JdwpClient.Event ev = JdwpClient.parseComposite(pkt.body);
            if (ev == null) throw new IOException("收到事件，但不是断点事件");
            evTid = ev.threadId;
            long tid = j.pickInvokeThread(evTid);
            byte[] raw = localSocketExec(j, tid, frame);
            return new String(parseReply(raw), StandardCharsets.UTF_8);
        } finally {
            if (j != null) {
                if (reqId >= 0) j.clearBreakpoint(reqId);
                if (evTid != -1) {
                    try {
                        j.threadResume(evTid);
                    } catch (Exception ignored) {
                    }
                }
                try {
                    j.resume();
                } catch (Exception ignored) {
                }
            }
            try {
                Thread.sleep(150);
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
            }
            stream.close();
        }
    }

    /** 找到 uid=1000 的桥接进程；没有就先把它拉起来。 */
    String findBridgePid() throws Exception {
        List<String> pids = pidList();
        if (pids.isEmpty()) {
            if (sink != null) sink.log("未找到 " + pkg + " 进程，尝试拉起...");
            adb.shell("am start -n " + pkg + "/.SettingsActivity >/dev/null 2>&1", 20000);
            Thread.sleep(1500);
            pids = pidList();
        }
        for (String p : pids) {
            if ("1000".equals(uidOf(p))) return p;
        }
        throw new IOException("找不到 uid=1000 的 debuggable 进程（" + pkg + "），请确认该应用已安装且为 debug 版本");
    }

    private List<String> pidList() throws IOException {
        List<String> out = new ArrayList<>();
        String raw = adb.shell("pidof " + pkg, 10000).trim();
        if (!raw.isEmpty()) {
            for (String p : raw.split("\\s+")) {
                if (p.matches("\\d+")) out.add(p);
            }
        }
        return out;
    }

    private String uidOf(String pid) throws IOException {
        String out = adb.shell("cat /proc/" + pid + "/status 2>/dev/null | grep -m1 Uid", 10000);
        String[] f = out.trim().split("\\s+");
        return f.length > 1 ? f[1] : null;
    }

    private void triggerBreakpoint() {
        final String cmd = "am broadcast -a me.phh.update -n " + pkg + "/.Starter";
        Thread t = new Thread(() -> {
            try {
                adb.shell(cmd, 60000);
            } catch (Exception ignored) {
            }
        }, "jdwp-trigger");
        t.setDaemon(true);
        t.start();
    }

    private byte[] localSocketExec(JdwpClient j, long tid, byte[] frame) throws Exception {
        long rtNs = j.classBySig("Landroid/net/LocalSocketAddress$Namespace;");
        long fid = j.findField(rtNs, "FILESYSTEM");
        JdwpClient.Tagged fsVal = j.getStaticField(rtNs, fid);
        long filesystem = fsVal.oid();

        long rtLsa = j.classBySig("Landroid/net/LocalSocketAddress;");
        long mInit = j.findMethod(rtLsa, "<init>",
                "(Ljava/lang/String;Landroid/net/LocalSocketAddress$Namespace;)V");
        long sid = j.createString(SOCK_PATH);
        List<JdwpClient.TaggedArg> lsaArgs = new ArrayList<>();
        lsaArgs.add(new JdwpClient.TaggedArg(0x73, oidBytes(sid, j.objSize)));
        lsaArgs.add(new JdwpClient.TaggedArg(0x4C, oidBytes(filesystem, j.objSize)));
        long lsa = j.newInstance(rtLsa, tid, mInit, lsaArgs);
        j.disableCollection(lsa);

        long rtLs = j.classBySig("Landroid/net/LocalSocket;");
        long mInit2 = j.findMethod(rtLs, "<init>", "()V");
        long ls = j.newInstance(rtLs, tid, mInit2, new ArrayList<JdwpClient.TaggedArg>());
        j.disableCollection(ls);

        long mConnect = j.findMethod(rtLs, "connect", "(Landroid/net/LocalSocketAddress;)V");
        List<JdwpClient.TaggedArg> connectArgs = new ArrayList<>();
        connectArgs.add(new JdwpClient.TaggedArg(0x4C, oidBytes(lsa, j.objSize)));
        j.invoke(ls, false, tid, mConnect, connectArgs, rtLs, false);

        long mGetos = j.findMethod(rtLs, "getOutputStream", "()Ljava/io/OutputStream;");
        JdwpClient.Tagged osT = j.invoke(ls, false, tid, mGetos,
                new ArrayList<JdwpClient.TaggedArg>(), rtLs, false);
        long os = osT.oid();
        j.disableCollection(os);

        long frameArr = j.newByteArray(frame);
        long rtOs = j.classBySig("Ljava/io/OutputStream;");
        long mWrite = j.findMethod(rtOs, "write", "([B)V");
        List<JdwpClient.TaggedArg> writeArgs = new ArrayList<>();
        writeArgs.add(new JdwpClient.TaggedArg(0x5B, oidBytes(frameArr, j.objSize)));
        j.invoke(os, false, tid, mWrite, writeArgs, rtOs, false);
        long mFlush = j.findMethod(rtOs, "flush", "()V");
        j.invoke(os, false, tid, mFlush, new ArrayList<JdwpClient.TaggedArg>(), rtOs, false);

        long mGetis = j.findMethod(rtLs, "getInputStream", "()Ljava/io/InputStream;");
        JdwpClient.Tagged isT = j.invoke(ls, false, tid, mGetis,
                new ArrayList<JdwpClient.TaggedArg>(), rtLs, false);
        long is = isT.oid();
        j.disableCollection(is);

        long replyArr = j.newByteArray(new byte[4096]);
        long rtIs = j.classBySig("Ljava/io/InputStream;");
        long mRead = j.findMethod(rtIs, "read", "([B)I");
        List<JdwpClient.TaggedArg> readArgs = new ArrayList<>();
        readArgs.add(new JdwpClient.TaggedArg(0x5B, oidBytes(replyArr, j.objSize)));
        JdwpClient.Tagged nT = j.invoke(is, false, tid, mRead, readArgs, rtIs, false);
        int n = (int) nT.oid();
        if (n <= 0 || n > 4096) return new byte[0];
        return j.readByteArray(replyArr, n);
    }

    private static byte[] oidBytes(long v, int size) {
        byte[] out = new byte[size];
        for (int i = size - 1; i >= 0; i--) {
            out[i] = (byte) (v & 0xff);
            v >>>= 8;
        }
        return out;
    }
}

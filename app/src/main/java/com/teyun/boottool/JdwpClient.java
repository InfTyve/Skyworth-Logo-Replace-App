package com.teyun.boottool;

import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.Collections;
import java.util.Comparator;
import java.util.List;

/** JDWP 调试协议最小客户端（对应 root_via_jdwp.py 的 Jdwp 类与 jdwp_socket.py 的扩展）。 */
final class JdwpClient {

    interface Transport {
        void write(byte[] data) throws IOException;

        void readFully(byte[] buf, int off, int len, int timeoutMs) throws IOException;
    }

    static final class ReadTimeoutException extends IOException {
        ReadTimeoutException() {
            super("读取超时");
        }
    }

    static final class JdwpException extends Exception {
        final int code;

        JdwpException(int code) {
            super("JDWP 错误码 " + code + " (" + nameOf(code) + ")");
            this.code = code;
        }

        private static String nameOf(int code) {
            switch (code) {
                case 10: return "INVALID_THREAD";
                case 13: return "THREAD_NOT_SUSPENDED";
                case 20: return "INVALID_OBJECT";
                case 21: return "INVALID_CLASS";
                case 22: return "CLASS_NOT_PREPARED";
                case 23: return "INVALID_METHODID";
                case 26: return "INVALID_FIELDID";
                case 99: return "NOT_IMPLEMENTED";
                case 112: return "VM_DEAD";
                case 113: return "INTERNAL";
                case 502: return "ALREADY_INVOKING";
                default: return "UNKNOWN";
            }
        }
    }

    static final class Tagged {
        final int tag;
        final byte[] value;

        Tagged(int tag, byte[] value) {
            this.tag = tag;
            this.value = value;
        }

        long oid() {
            return toOid(value);
        }
    }

    static final class TaggedArg {
        final int tag;
        final byte[] value;

        TaggedArg(int tag, byte[] value) {
            this.tag = tag;
            this.value = value;
        }
    }

    static final class MethodInfo {
        final long mid;
        final String sig;

        MethodInfo(long mid, String sig) {
            this.mid = mid;
            this.sig = sig;
        }
    }

    static final class ThreadInfo {
        final long id;
        final String name;
        final int status;

        ThreadInfo(long id, String name, int status) {
            this.id = id;
            this.name = name;
            this.status = status;
        }
    }

    static final class Event {
        final int policy;
        final int kind;
        final int reqId;
        final long threadId;

        Event(int policy, int kind, int reqId, long threadId) {
            this.policy = policy;
            this.kind = kind;
            this.reqId = reqId;
            this.threadId = threadId;
        }
    }

    static final class Packet {
        boolean isReply;
        int error;
        byte[] body;
    }

    static final class Reader {
        final byte[] d;
        int i;
        final int objSize;

        Reader(byte[] d, int objSize) {
            this.d = d;
            this.objSize = objSize;
        }

        int u1() {
            return d[i++] & 0xff;
        }

        int u2() {
            int v = ((d[i] & 0xff) << 8) | (d[i + 1] & 0xff);
            i += 2;
            return v;
        }

        int u4() {
            int v = ((d[i] & 0xff) << 24) | ((d[i + 1] & 0xff) << 16)
                    | ((d[i + 2] & 0xff) << 8) | (d[i + 3] & 0xff);
            i += 4;
            return v;
        }

        byte[] raw(int n) {
            byte[] v = new byte[n];
            System.arraycopy(d, i, v, 0, n);
            i += n;
            return v;
        }

        long oid(int size) {
            long v = 0;
            for (int k = 0; k < size; k++) v = (v << 8) | (d[i++] & 0xffL);
            return v;
        }

        long oid() {
            return oid(objSize);
        }

        String string() {
            int n = u4();
            return new String(raw(n), StandardCharsets.UTF_8);
        }

        int remaining() {
            return d.length - i;
        }

        Tagged tagged() {
            if (remaining() <= 0) return new Tagged(0, new byte[0]);
            int tag = u1();
            if (tag == 0 || tag == 0x56) return new Tagged(tag, new byte[0]);
            switch (tag) {
                case 0x4C: case 0x5B: case 0x74: case 0x67:
                case 0x6C: case 0x63: case 0x73:
                    return new Tagged(tag, raw(objSize));
                case 0x5A: case 0x42: return new Tagged(tag, raw(1));
                case 0x43: case 0x53: return new Tagged(tag, raw(2));
                case 0x49: case 0x46: return new Tagged(tag, raw(4));
                case 0x4A: case 0x44: return new Tagged(tag, raw(8));
                default: return new Tagged(tag, new byte[0]);
            }
        }
    }

    private final Transport t;
    private int rid;
    int fieldSize = 8;
    int methodSize = 8;
    int objSize = 8;
    int rtIdSize = 8;
    private int readTimeoutMs = 15000;

    private JdwpClient(Transport t) {
        this.t = t;
    }

    static JdwpClient open(Transport t) throws IOException, JdwpException {
        byte[] hs = "JDWP-Handshake".getBytes(StandardCharsets.US_ASCII);
        t.write(hs);
        byte[] got = new byte[hs.length];
        t.readFully(got, 0, got.length, 8000);
        if (!"JDWP-Handshake".equals(new String(got, StandardCharsets.US_ASCII))) {
            throw new IOException("JDWP 握手失败");
        }
        JdwpClient j = new JdwpClient(t);
        j.idsizes();
        return j;
    }

    void setReadTimeoutMs(int ms) {
        this.readTimeoutMs = ms;
    }

    private void idsizes() throws IOException, JdwpException {
        Reader r = new Reader(command(1, 7, new byte[0]), 8);
        fieldSize = r.u4();
        methodSize = r.u4();
        objSize = r.u4();
        rtIdSize = r.u4();
        r.u4();
    }

    private byte[] command(int cs, int cmd, byte[] data) throws IOException, JdwpException {
        return command(cs, cmd, data, readTimeoutMs);
    }

    private byte[] command(int cs, int cmd, byte[] data, int timeoutMs)
            throws IOException, JdwpException {
        rid++;
        int total = 11 + data.length;
        byte[] packet = new byte[total];
        putIntBE(packet, 0, total);
        putIntBE(packet, 4, rid);
        packet[8] = 0;
        packet[9] = (byte) cs;
        packet[10] = (byte) cmd;
        System.arraycopy(data, 0, packet, 11, data.length);
        t.write(packet);
        while (true) {
            byte[] h = new byte[11];
            t.readFully(h, 0, 11, timeoutMs);
            int ln = readIntBE(h, 0);
            int flags = h[8] & 0xff;
            byte[] body = new byte[Math.max(0, ln - 11)];
            if (body.length > 0) t.readFully(body, 0, body.length, timeoutMs);
            if ((flags & 0x80) != 0) {
                int err = ((h[9] & 0xff) << 8) | (h[10] & 0xff);
                if (err != 0) throw new JdwpException(err);
                return body;
            }
        }
    }

    /** 等待 VM 主动发来的事件包；超时返回 null。 */
    Packet waitPacket(int timeoutMs) throws IOException {
        byte[] h = new byte[11];
        try {
            t.readFully(h, 0, 11, timeoutMs);
        } catch (ReadTimeoutException e) {
            return null;
        }
        int ln = readIntBE(h, 0);
        int flags = h[8] & 0xff;
        byte[] body = new byte[Math.max(0, ln - 11)];
        if (body.length > 0) t.readFully(body, 0, body.length, readTimeoutMs);
        Packet p = new Packet();
        if ((flags & 0x80) != 0) {
            p.isReply = true;
            p.error = ((h[9] & 0xff) << 8) | (h[10] & 0xff);
        }
        p.body = body;
        return p;
    }

    static Event parseComposite(byte[] body) {
        Reader r = new Reader(body, 8);
        int policy = r.u1();
        int n = r.u4();
        if (n == 0) return null;
        int kind = r.u1();
        int reqId = r.u4();
        long tid = r.oid(8);
        return new Event(policy, kind, reqId, tid);
    }

    long classBySig(String sig) throws IOException, JdwpException {
        byte[] sb = sig.getBytes(StandardCharsets.UTF_8);
        ByteArrayOutputStream b = new ByteArrayOutputStream();
        putInt(b, sb.length);
        b.write(sb, 0, sb.length);
        Reader r = new Reader(command(1, 2, b.toByteArray()), objSize);
        int n = r.u4();
        if (n == 0) throw new IOException("类未加载: " + sig);
        r.u1();
        return r.oid(rtIdSize);
    }

    long findMethod(long rtid, String name, String sig) throws IOException, JdwpException {
        byte[] body = idBytes(rtid, rtIdSize);
        Reader r = new Reader(command(2, 5, body), objSize);
        int n = r.u4();
        for (int k = 0; k < n; k++) {
            long mid = r.oid(methodSize);
            String mn = r.string();
            String ms = r.string();
            r.u4();
            if (mn.equals(name) && ms.equals(sig)) return mid;
        }
        throw new IOException("找不到方法 " + name + sig);
    }

    MethodInfo findMethodLoose(long rtid, String name) throws IOException, JdwpException {
        Reader r = new Reader(command(2, 5, idBytes(rtid, rtIdSize)), objSize);
        int n = r.u4();
        for (int k = 0; k < n; k++) {
            long mid = r.oid(methodSize);
            String mn = r.string();
            String ms = r.string();
            r.u4();
            if (mn.equals(name)) return new MethodInfo(mid, ms);
        }
        throw new IOException("类里没有方法 " + name);
    }

    long findField(long rtid, String name) throws IOException, JdwpException {
        Reader r = new Reader(command(2, 4, idBytes(rtid, rtIdSize)), objSize);
        int n = r.u4();
        for (int k = 0; k < n; k++) {
            long fid = r.oid(fieldSize);
            String fn = r.string();
            r.string();
            r.u4();
            if (fn.equals(name)) return fid;
        }
        throw new IOException("找不到字段 " + name);
    }

    Tagged getStaticField(long rtid, long fid) throws IOException, JdwpException {
        ByteArrayOutputStream b = new ByteArrayOutputStream();
        b.write(idBytes(rtid, rtIdSize), 0, rtIdSize);
        putInt(b, 1);
        b.write(idBytes(fid, fieldSize), 0, fieldSize);
        Reader r = new Reader(command(2, 6, b.toByteArray()), objSize);
        r.u4();
        return r.tagged();
    }

    long[] threads() throws IOException, JdwpException {
        Reader r = new Reader(command(1, 4, new byte[0]), objSize);
        int n = r.u4();
        long[] out = new long[n];
        for (int i = 0; i < n; i++) out[i] = r.oid(objSize);
        return out;
    }

    String threadName(long tid) throws IOException, JdwpException {
        return new Reader(command(11, 1, idBytes(tid, objSize)), objSize).string();
    }

    int[] threadStatus(long tid) throws IOException, JdwpException {
        Reader r = new Reader(command(11, 4, idBytes(tid, objSize)), objSize);
        return new int[]{r.u4(), r.u4()};
    }

    void threadSuspend(long tid) throws IOException, JdwpException {
        command(11, 2, idBytes(tid, objSize));
    }

    void threadResume(long tid) throws IOException, JdwpException {
        command(11, 3, idBytes(tid, objSize));
    }

    void suspend() throws IOException, JdwpException {
        command(1, 8, new byte[0]);
    }

    void resume() throws IOException, JdwpException {
        command(1, 9, new byte[0]);
    }

    void dispose() {
        try {
            command(1, 6, new byte[0]);
        } catch (Exception ignored) {
        }
    }

    long createString(String s) throws IOException, JdwpException {
        byte[] sb = s.getBytes(StandardCharsets.UTF_8);
        ByteArrayOutputStream b = new ByteArrayOutputStream();
        putInt(b, sb.length);
        b.write(sb, 0, sb.length);
        return new Reader(command(1, 11, b.toByteArray()), objSize).oid(objSize);
    }

    String stringValue(long sid) throws IOException, JdwpException {
        return new Reader(command(10, 1, idBytes(sid, objSize)), objSize).string();
    }

    private String exceptionText(byte[] excValue, long thread) {
        long eid = toOid(excValue);
        if (eid == 0) return "";
        try {
            long th = classBySig("Ljava/lang/Throwable;");
            long m = findMethod(th, "toString", "()Ljava/lang/String;");
            Tagged s = invoke(eid, false, thread, m, Collections.<TaggedArg>emptyList(), th, false);
            long sid = s.oid();
            if (sid == 0) return "";
            return stringValue(sid);
        } catch (Exception e) {
            return "";
        }
    }

    Tagged invoke(long target, boolean isStatic, long thread, long mid, List<TaggedArg> args,
                  long cls, boolean diag) throws IOException, JdwpException {
        ByteArrayOutputStream b = new ByteArrayOutputStream();
        if (isStatic) {
            b.write(idBytes(target, rtIdSize), 0, rtIdSize);
            b.write(idBytes(thread, objSize), 0, objSize);
        } else {
            b.write(idBytes(target, objSize), 0, objSize);
            b.write(idBytes(thread, objSize), 0, objSize);
            b.write(idBytes(cls, rtIdSize), 0, rtIdSize);
        }
        b.write(idBytes(mid, methodSize), 0, methodSize);
        putInt(b, args.size());
        for (TaggedArg a : args) {
            b.write(a.tag);
            b.write(a.value, 0, a.value.length);
        }
        putInt(b, 0);
        byte[] reply = command(isStatic ? 3 : 9, isStatic ? 3 : 6, b.toByteArray());
        Reader r = new Reader(reply, objSize);
        Tagged ret = r.tagged();
        Tagged exc = r.tagged();
        long eid = exc.oid();
        if (exc.tag != 0 && eid != 0) {
            String detail = "目标方法抛异常(tag=" + exc.tag + ", obj=0x" + Long.toHexString(eid) + ")";
            if (diag) {
                try {
                    detail += "\n    异常类型: " + objectClassSig(eid);
                } catch (Exception ignored) {
                }
                String text = exceptionText(exc.value, thread);
                if (!text.isEmpty()) detail += "\n    异常: " + text;
            }
            throw new IOException(detail);
        }
        return ret;
    }

    long newInstance(long cls, long thread, long mid, List<TaggedArg> args)
            throws IOException, JdwpException {
        ByteArrayOutputStream b = new ByteArrayOutputStream();
        b.write(idBytes(cls, rtIdSize), 0, rtIdSize);
        b.write(idBytes(thread, objSize), 0, objSize);
        b.write(idBytes(mid, methodSize), 0, methodSize);
        putInt(b, args.size());
        for (TaggedArg a : args) {
            b.write(a.tag);
            b.write(a.value, 0, a.value.length);
        }
        putInt(b, 0);
        Reader r = new Reader(command(3, 4, b.toByteArray()), objSize);
        Tagged val = r.tagged();
        Tagged exc = r.tagged();
        long eid = exc.oid();
        if (exc.tag != 0 && eid != 0) {
            String detail = "构造器抛异常(tag=" + exc.tag + ", obj=0x" + Long.toHexString(eid) + ")";
            String text = exceptionText(exc.value, thread);
            if (!text.isEmpty()) detail += "\n    异常: " + text;
            throw new IOException(detail);
        }
        return val.oid();
    }

    long newByteArray(byte[] data) throws IOException, JdwpException {
        long rt = classBySig("[B");
        ByteArrayOutputStream b = new ByteArrayOutputStream();
        b.write(idBytes(rt, rtIdSize), 0, rtIdSize);
        putInt(b, data.length);
        Tagged t = new Reader(command(4, 1, b.toByteArray()), objSize).tagged();
        long arrId = t.oid();
        if (arrId == 0) throw new IOException("ArrayType.NewInstance 没返回 byte[]");
        disableCollection(arrId);
        ByteArrayOutputStream v = new ByteArrayOutputStream();
        v.write(idBytes(arrId, objSize), 0, objSize);
        putInt(v, 0);
        putInt(v, data.length);
        v.write(data, 0, data.length);
        command(13, 3, v.toByteArray());
        return arrId;
    }

    byte[] readByteArray(long arrId, int n) throws IOException, JdwpException {
        ByteArrayOutputStream b = new ByteArrayOutputStream();
        b.write(idBytes(arrId, objSize), 0, objSize);
        putInt(b, 0);
        putInt(b, n);
        Reader r = new Reader(command(13, 2, b.toByteArray()), objSize);
        r.u1();
        int count = r.u4();
        return r.raw(count);
    }

    long newStringArray(String[] items) throws IOException, JdwpException {
        long at = classBySig("[Ljava/lang/String;");
        ByteArrayOutputStream b = new ByteArrayOutputStream();
        b.write(idBytes(at, rtIdSize), 0, rtIdSize);
        putInt(b, items.length);
        Tagged t = new Reader(command(4, 1, b.toByteArray()), objSize).tagged();
        long arrId = t.oid();
        if (arrId == 0) throw new IOException("ArrayType.NewInstance 没返回数组对象");
        disableCollection(arrId);
        ByteArrayOutputStream vals = new ByteArrayOutputStream();
        for (String s : items) {
            long sid = createString(s);
            disableCollection(sid);
            vals.write(0x73);
            vals.write(idBytes(sid, objSize), 0, objSize);
        }
        ByteArrayOutputStream body = new ByteArrayOutputStream();
        body.write(idBytes(arrId, objSize), 0, objSize);
        putInt(body, 0);
        putInt(body, items.length);
        byte[] vb = vals.toByteArray();
        body.write(vb, 0, vb.length);
        command(13, 3, body.toByteArray());
        return arrId;
    }

    void disableCollection(long oid) {
        try {
            command(9, 7, idBytes(oid, objSize));
        } catch (Exception ignored) {
        }
    }

    String objectClassSig(long oid) throws IOException, JdwpException {
        Reader r = new Reader(command(9, 1, idBytes(oid, objSize)), objSize);
        r.u1();
        long rtid = r.oid(rtIdSize);
        return new Reader(command(2, 1, idBytes(rtid, rtIdSize)), objSize).string();
    }

    int setBreakpoint(long rtid, long mid) throws IOException, JdwpException {
        ByteArrayOutputStream b = new ByteArrayOutputStream();
        b.write(2); // eventKind: BREAKPOINT
        b.write(1); // suspendPolicy: EVENT_THREAD
        putInt(b, 1); // modifier count
        b.write(7); // modKind: LocationOnly
        b.write(1); // typeTag: CLASS
        b.write(idBytes(rtid, rtIdSize), 0, rtIdSize);
        b.write(idBytes(mid, methodSize), 0, methodSize);
        writeLong(b, 0L); // codeIndex
        byte[] reply = command(15, 1, b.toByteArray());
        return readIntBE(reply, 0);
    }

    void clearBreakpoint(int reqId) {
        ByteArrayOutputStream b = new ByteArrayOutputStream();
        b.write(2);
        putInt(b, reqId);
        try {
            command(15, 2, b.toByteArray());
        } catch (Exception ignored) {
        }
    }

    List<ThreadInfo> threadsInfo() throws IOException, JdwpException {
        String[] skip = {"JDWP", "Signal Catcher", "perfetto", "HeapTaskDaemon",
                "FinalizerWatchdogDaemon", "Jit thread pool", "Profile Saver"};
        List<ThreadInfo> out = new ArrayList<>();
        for (long tid : threads()) {
            String name;
            try {
                name = threadName(tid);
            } catch (JdwpException e) {
                name = "";
            }
            boolean skipIt = false;
            for (String k : skip) {
                if (name.contains(k)) {
                    skipIt = true;
                    break;
                }
            }
            if (skipIt) continue;
            int st;
            try {
                st = threadStatus(tid)[0];
            } catch (JdwpException e) {
                if (e.code == 10 || e.code == 20) continue;
                if (e.code == 99) {
                    st = -1;
                } else {
                    throw e;
                }
            }
            if (st == 0) continue;
            out.add(new ThreadInfo(tid, name, st));
        }
        return out;
    }

    List<ThreadInfo> threadCandidates(String prefer) throws IOException, JdwpException {
        List<ThreadInfo> all = threadsInfo();
        if (prefer != null) {
            List<ThreadInfo> out = new ArrayList<>();
            for (ThreadInfo ti : all) if (prefer.equals(ti.name)) out.add(ti);
            for (ThreadInfo ti : all) if (!prefer.equals(ti.name)) out.add(ti);
            return out;
        }
        Collections.sort(all, new Comparator<ThreadInfo>() {
            @Override
            public int compare(ThreadInfo a, ThreadInfo b) {
                int ka = (a.name.equals("main") ? 0 : 1) * 2 + (a.status == 1 ? 0 : 1);
                int kb = (b.name.equals("main") ? 0 : 1) * 2 + (b.status == 1 ? 0 : 1);
                return Integer.compare(ka, kb);
            }
        });
        return all;
    }

    long pickInvokeThread(long evTid) {
        long[] ids;
        try {
            ids = threads();
        } catch (Exception e) {
            return evTid;
        }
        for (long t : ids) {
            if (t == evTid) return evTid;
        }
        List<Long> sus = new ArrayList<>();
        for (long t : ids) {
            try {
                int[] st = threadStatus(t);
                if (st[1] == 1) sus.add(t);
            } catch (JdwpException ignored) {
            }
        }
        if (sus.isEmpty()) return evTid;
        for (long t : sus) {
            try {
                if ("main".equals(threadName(t))) return t;
            } catch (JdwpException ignored) {
            }
        }
        return sus.get(0);
    }

    private static byte[] idBytes(long v, int size) {
        byte[] out = new byte[size];
        for (int i = size - 1; i >= 0; i--) {
            out[i] = (byte) (v & 0xff);
            v >>>= 8;
        }
        return out;
    }

    private static void putInt(ByteArrayOutputStream b, int v) {
        b.write((v >>> 24) & 0xff);
        b.write((v >>> 16) & 0xff);
        b.write((v >>> 8) & 0xff);
        b.write(v & 0xff);
    }

    private static void writeLong(ByteArrayOutputStream b, long v) {
        for (int i = 7; i >= 0; i--) b.write((int) ((v >>> (i * 8)) & 0xff));
    }

    private static void putIntBE(byte[] arr, int off, int v) {
        arr[off] = (byte) (v >>> 24);
        arr[off + 1] = (byte) (v >>> 16);
        arr[off + 2] = (byte) (v >>> 8);
        arr[off + 3] = (byte) v;
    }

    private static int readIntBE(byte[] arr, int off) {
        return ((arr[off] & 0xff) << 24) | ((arr[off + 1] & 0xff) << 16)
                | ((arr[off + 2] & 0xff) << 8) | (arr[off + 3] & 0xff);
    }

    private static long toOid(byte[] v) {
        long r = 0;
        for (byte b : v) r = (r << 8) | (b & 0xffL);
        return r;
    }
}

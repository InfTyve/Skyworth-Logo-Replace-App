package com.teyun.boottool;

import android.content.Context;
import android.util.Base64;

import java.io.ByteArrayOutputStream;
import java.io.DataInputStream;
import java.io.File;
import java.io.FileInputStream;
import java.io.FileOutputStream;
import java.io.IOException;
import java.io.OutputStream;
import java.math.BigInteger;
import java.net.InetSocketAddress;
import java.net.Socket;
import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.nio.charset.StandardCharsets;
import java.security.KeyFactory;
import java.security.KeyPairGenerator;
import java.security.PrivateKey;
import java.security.Signature;
import java.security.interfaces.RSAPrivateCrtKey;
import java.security.spec.PKCS8EncodedKeySpec;
import java.util.ArrayDeque;
import java.util.Arrays;
import java.util.HashMap;
import java.util.Map;
import java.util.zip.CRC32;

/**
 * 设备内最小 ADB 客户端：连接本机 adbd 的 TCP 端口（默认 127.0.0.1:5555），
 * 提供与 PC 上 `adb shell`、`adb forward tcp:X jdwp:<pid>` 等价的能力。
 */
final class AdbClient {

    interface LogSink {
        void log(String msg);
    }

    private static final int A_CNXN = 0x4e584e43;
    private static final int A_AUTH = 0x48545541;
    private static final int A_OPEN = 0x4e45504f;
    private static final int A_OKAY = 0x59414b4f;
    private static final int A_CLSE = 0x45534c43;
    private static final int A_WRTE = 0x45545257;
    private static final int A_STLS = 0x534c5453;

    private static final int AUTH_TOKEN = 1;
    private static final int AUTH_SIGNATURE = 2;
    private static final int AUTH_RSAPUBLICKEY = 3;
    private static final int VERSION = 0x01000000;
    private static final byte[] EMPTY = new byte[0];

    private final Socket socket;
    private final DataInputStream in;
    private final OutputStream out;
    private final Object writeLock = new Object();
    private final Map<Integer, AdbStream> streams = new HashMap<>();
    private int nextId = 1;
    private final int maxData;
    private final LogSink sink;
    private volatile boolean closed;
    private final Thread readerThread;

    private AdbClient(Socket socket, DataInputStream in, OutputStream out, int maxData, LogSink sink) {
        this.socket = socket;
        this.in = in;
        this.out = out;
        this.maxData = maxData > 0 ? maxData : 256 * 1024;
        this.sink = sink;
        this.readerThread = new Thread(this::readLoop, "adb-reader");
        this.readerThread.setDaemon(true);
        this.readerThread.start();
    }

    /** 连接本机 adbd 并完成 CNXN / AUTH 握手。 */
    static AdbClient connect(Context ctx, String host, int port, int timeoutMs, LogSink sink)
            throws Exception {
        Socket sock = new Socket();
        sock.connect(new InetSocketAddress(host, port), timeoutMs);
        sock.setTcpNoDelay(true);
        DataInputStream in = new DataInputStream(sock.getInputStream());
        OutputStream out = sock.getOutputStream();

        AdbKey key = AdbKey.loadOrCreate(ctx.getFilesDir());
        boolean sentSig = false;
        boolean sentPub = false;
        int maxData = 256 * 1024;

        sendRawPacket(out, A_CNXN, VERSION, 1024 * 1024,
                "host::\0".getBytes(StandardCharsets.US_ASCII));

        while (true) {
            sock.setSoTimeout(sentPub ? 180000 : 8000);
            RawPacket p = readRaw(in);
            if (p.cmd == A_CNXN) {
                if (p.arg1 > 0) maxData = p.arg1;
                break;
            }
            if (p.cmd == A_AUTH) {
                if (p.arg0 == AUTH_TOKEN) {
                    if (!sentSig) {
                        sendRawPacket(out, A_AUTH, AUTH_SIGNATURE, 0, key.sign(p.data));
                        sentSig = true;
                    } else if (!sentPub) {
                        if (sink != null) {
                            sink.log("需要 ADB 授权：已发送调试公钥，请在电视上确认「允许 USB 调试」");
                        }
                        sendRawPacket(out, A_AUTH, AUTH_RSAPUBLICKEY, 0, key.pubkeyPayload());
                        sentPub = true;
                    } else {
                        throw new IOException("设备拒绝 ADB 调试授权");
                    }
                } else {
                    throw new IOException("adbd 返回未知 AUTH 类型 " + p.arg0);
                }
            } else if (p.cmd == A_STLS) {
                throw new IOException("adbd 要求 TLS 连接（无线调试配对模式），不支持");
            }
        }
        sock.setSoTimeout(0);
        return new AdbClient(sock, in, out, maxData, sink);
    }

    boolean isConnected() {
        return !closed;
    }

    /** 执行一条 shell 命令并返回输出（等价 `adb shell <cmd>`）。 */
    String shell(String cmd, int timeoutMs) throws IOException {
        AdbStream s = open("shell:" + cmd, 10000);
        try {
            return new String(s.readAll(timeoutMs), StandardCharsets.UTF_8);
        } finally {
            s.close();
        }
    }

    /** 打开一个 adb 服务流，例如 "jdwp:1234"。 */
    AdbStream open(String destination, int timeoutMs) throws IOException {
        if (closed) throw new IOException("adb 连接已关闭");
        int id;
        AdbStream s;
        synchronized (streams) {
            id = nextId++;
            s = new AdbStream(this, id);
            streams.put(id, s);
        }
        try {
            sendPacket(A_OPEN, id, 0, (destination + "\0").getBytes(StandardCharsets.UTF_8));
            s.awaitReady(timeoutMs);
        } catch (IOException e) {
            removeStream(id);
            s.onClosed();
            throw e;
        }
        return s;
    }

    void close() {
        closed = true;
        try {
            socket.close();
        } catch (IOException ignored) {
        }
        AdbStream[] list;
        synchronized (streams) {
            list = streams.values().toArray(new AdbStream[0]);
            streams.clear();
        }
        for (AdbStream s : list) s.onClosed();
    }

    private AdbStream stream(int id) {
        synchronized (streams) {
            return streams.get(id);
        }
    }

    private void removeStream(int id) {
        synchronized (streams) {
            streams.remove(id);
        }
    }

    private void sendPacket(int cmd, int arg0, int arg1, byte[] data) throws IOException {
        synchronized (writeLock) {
            if (closed) throw new IOException("adb 连接已关闭");
            out.write(buildPacket(cmd, arg0, arg1, data));
            out.flush();
        }
    }

    private static void sendRawPacket(OutputStream out, int cmd, int arg0, int arg1, byte[] data)
            throws IOException {
        out.write(buildPacket(cmd, arg0, arg1, data));
        out.flush();
    }

    private static byte[] buildPacket(int cmd, int arg0, int arg1, byte[] data) {
        byte[] p = new byte[24 + data.length];
        ByteBuffer b = ByteBuffer.wrap(p).order(ByteOrder.LITTLE_ENDIAN);
        CRC32 crc = new CRC32();
        crc.update(data, 0, data.length);
        b.putInt(cmd);
        b.putInt(arg0);
        b.putInt(arg1);
        b.putInt(data.length);
        b.putInt((int) crc.getValue());
        b.putInt(cmd ^ 0xffffffff);
        System.arraycopy(data, 0, p, 24, data.length);
        return p;
    }

    private static final class RawPacket {
        final int cmd;
        final int arg0;
        final int arg1;
        final byte[] data;

        RawPacket(int cmd, int arg0, int arg1, byte[] data) {
            this.cmd = cmd;
            this.arg0 = arg0;
            this.arg1 = arg1;
            this.data = data;
        }
    }

    private static RawPacket readRaw(DataInputStream in) throws IOException {
        byte[] h = new byte[24];
        in.readFully(h);
        ByteBuffer b = ByteBuffer.wrap(h).order(ByteOrder.LITTLE_ENDIAN);
        int cmd = b.getInt();
        int a0 = b.getInt();
        int a1 = b.getInt();
        int len = b.getInt();
        b.getInt(); // crc
        int magic = b.getInt();
        if (magic != (cmd ^ 0xffffffff)) throw new IOException("非法 adb 报文头");
        if (len < 0 || len > 1024 * 1024) throw new IOException("非法 adb 报文长度 " + len);
        byte[] data = new byte[len];
        if (len > 0) in.readFully(data);
        return new RawPacket(cmd, a0, a1, data);
    }

    private void readLoop() {
        try {
            while (!closed) {
                RawPacket p = readRaw(in);
                if (p.cmd == A_OKAY) {
                    AdbStream s = stream(p.arg1);
                    if (s != null) s.onOkay(p.arg0);
                } else if (p.cmd == A_WRTE) {
                    AdbStream s = stream(p.arg1);
                    if (s != null) {
                        s.onData(p.data);
                        try {
                            sendPacket(A_OKAY, p.arg1, p.arg0, EMPTY);
                        } catch (IOException e) {
                            break;
                        }
                    } else {
                        try {
                            sendPacket(A_CLSE, 0, p.arg0, EMPTY);
                        } catch (IOException e) {
                            break;
                        }
                    }
                } else if (p.cmd == A_CLSE) {
                    AdbStream s = stream(p.arg1);
                    if (s != null) s.onClosed();
                }
            }
        } catch (IOException e) {
            if (!closed && sink != null) sink.log("adb 连接中断: " + e.getMessage());
        } finally {
            closed = true;
            AdbStream[] list;
            synchronized (streams) {
                list = streams.values().toArray(new AdbStream[0]);
                streams.clear();
            }
            for (AdbStream s : list) s.onClosed();
            try {
                socket.close();
            } catch (IOException ignored) {
            }
        }
    }

    /** 一条 adb 服务流；也实现 JDWP 的读写传输接口。 */
    static final class AdbStream implements JdwpClient.Transport {
        private final AdbClient client;
        private final int localId;
        private final Object lock = new Object();
        private final ArrayDeque<byte[]> queue = new ArrayDeque<>();
        private int remoteId;
        private boolean ready;
        private boolean closed;
        private int pendingAcks;

        AdbStream(AdbClient client, int localId) {
            this.client = client;
            this.localId = localId;
        }

        void awaitReady(int timeoutMs) throws IOException {
            long deadline = System.currentTimeMillis() + timeoutMs;
            boolean timedOut = false;
            synchronized (lock) {
                while (!ready && !closed) {
                    long wait = deadline - System.currentTimeMillis();
                    if (wait <= 0) {
                        timedOut = true;
                        break;
                    }
                    try {
                        lock.wait(wait);
                    } catch (InterruptedException e) {
                        Thread.currentThread().interrupt();
                        throw new IOException("被中断");
                    }
                }
                if (timedOut) closed = true;
                if (!ready && !timedOut) {
                    throw new IOException("adbd 拒绝打开服务（目标进程不可调试或已被调试器占用）");
                }
            }
            if (timedOut) {
                client.removeStream(localId);
                throw new IOException("打开 adb 服务超时");
            }
        }

        void onOkay(int remote) {
            synchronized (lock) {
                if (!ready) {
                    remoteId = remote;
                    ready = true;
                } else if (pendingAcks > 0) {
                    pendingAcks--;
                }
                lock.notifyAll();
            }
        }

        void onData(byte[] data) {
            if (data == null || data.length == 0) return;
            synchronized (lock) {
                queue.add(data);
                lock.notifyAll();
            }
        }

        void onClosed() {
            synchronized (lock) {
                closed = true;
                lock.notifyAll();
            }
        }

        @Override
        public void write(byte[] data) throws IOException {
            int off = 0;
            while (off < data.length) {
                int n = Math.min(data.length - off, client.maxData);
                byte[] chunk = Arrays.copyOfRange(data, off, off + n);
                synchronized (lock) {
                    if (closed) throw new IOException("adb 流已关闭");
                    if (!ready) throw new IOException("adb 流未就绪");
                    pendingAcks++;
                }
                client.sendPacket(A_WRTE, localId, remoteId, chunk);
                waitAck();
                off += n;
            }
        }

        private void waitAck() throws IOException {
            long deadline = System.currentTimeMillis() + 15000;
            synchronized (lock) {
                while (pendingAcks > 0 && !closed) {
                    long wait = deadline - System.currentTimeMillis();
                    if (wait <= 0) throw new IOException("等待 adb 写入确认超时");
                    try {
                        lock.wait(wait);
                    } catch (InterruptedException e) {
                        Thread.currentThread().interrupt();
                        throw new IOException("被中断");
                    }
                }
                if (pendingAcks > 0) throw new IOException("adb 流已关闭");
            }
        }

        @Override
        public void readFully(byte[] buf, int off, int len, int timeoutMs) throws IOException {
            long deadline = timeoutMs > 0 ? System.currentTimeMillis() + timeoutMs : Long.MAX_VALUE;
            int need = len;
            int pos = off;
            synchronized (lock) {
                while (need > 0) {
                    while (queue.isEmpty() && !closed) {
                        long wait = deadline == Long.MAX_VALUE ? 0 : deadline - System.currentTimeMillis();
                        if (deadline != Long.MAX_VALUE && wait <= 0) {
                            throw new JdwpClient.ReadTimeoutException();
                        }
                        try {
                            lock.wait(wait);
                        } catch (InterruptedException e) {
                            Thread.currentThread().interrupt();
                            throw new IOException("被中断");
                        }
                    }
                    if (queue.isEmpty()) throw new IOException("adb 流已关闭");
                    byte[] head = queue.peek();
                    int take = Math.min(need, head.length);
                    System.arraycopy(head, 0, buf, pos, take);
                    if (take == head.length) {
                        queue.poll();
                    } else {
                        queue.poll();
                        queue.addFirst(Arrays.copyOfRange(head, take, head.length));
                    }
                    need -= take;
                    pos += take;
                }
            }
        }

        /** 读到流关闭或超时，返回已收到的全部数据。 */
        byte[] readAll(int timeoutMs) throws IOException {
            ByteArrayOutputStream bos = new ByteArrayOutputStream();
            long deadline = timeoutMs > 0 ? System.currentTimeMillis() + timeoutMs : Long.MAX_VALUE;
            synchronized (lock) {
                while (true) {
                    while (queue.isEmpty() && !closed) {
                        long wait = deadline == Long.MAX_VALUE ? 0 : deadline - System.currentTimeMillis();
                        if (deadline != Long.MAX_VALUE && wait <= 0) return bos.toByteArray();
                        try {
                            lock.wait(wait);
                        } catch (InterruptedException e) {
                            Thread.currentThread().interrupt();
                            throw new IOException("被中断");
                        }
                    }
                    for (byte[] c : queue) bos.write(c, 0, c.length);
                    queue.clear();
                    if (closed) return bos.toByteArray();
                    if (deadline != Long.MAX_VALUE && System.currentTimeMillis() >= deadline) {
                        return bos.toByteArray();
                    }
                }
            }
        }

        public void close() {
            boolean sendClose;
            synchronized (lock) {
                closed = true;
                sendClose = ready && client.isConnected();
                lock.notifyAll();
            }
            client.removeStream(localId);
            if (sendClose) {
                try {
                    client.sendPacket(A_CLSE, localId, remoteId, EMPTY);
                } catch (IOException ignored) {
                }
            }
        }
    }

    /** adb 调试授权用的 RSA 密钥：首次生成并持久化到私有目录。 */
    private static final class AdbKey {
        private final PrivateKey priv;
        private final BigInteger n;
        private final BigInteger e;

        private AdbKey(PrivateKey priv, BigInteger n, BigInteger e) {
            this.priv = priv;
            this.n = n;
            this.e = e;
        }

        static AdbKey loadOrCreate(File dir) throws Exception {
            File privFile = new File(dir, "adb_key");
            File pubFile = new File(dir, "adb_key.pub");
            if (privFile.exists() && pubFile.exists()) {
                try {
                    PrivateKey priv = KeyFactory.getInstance("RSA")
                            .generatePrivate(new PKCS8EncodedKeySpec(readFile(privFile)));
                    String[] parts = new String(readFile(pubFile), StandardCharsets.US_ASCII)
                            .trim().split("\n");
                    return new AdbKey(priv, new BigInteger(parts[0].trim(), 16),
                            new BigInteger(parts[1].trim(), 16));
                } catch (Exception ignored) {
                }
            }
            KeyPairGenerator g = KeyPairGenerator.getInstance("RSA");
            g.initialize(2048);
            java.security.KeyPair kp = g.generateKeyPair();
            RSAPrivateCrtKey crt = (RSAPrivateCrtKey) kp.getPrivate();
            writeFile(privFile, kp.getPrivate().getEncoded());
            String pubTxt = crt.getModulus().toString(16) + "\n"
                    + crt.getPublicExponent().toString(16) + "\n";
            writeFile(pubFile, pubTxt.getBytes(StandardCharsets.US_ASCII));
            return new AdbKey(kp.getPrivate(), crt.getModulus(), crt.getPublicExponent());
        }

        byte[] sign(byte[] token) throws Exception {
            Signature sg = Signature.getInstance("SHA1withRSA");
            sg.initSign(priv);
            sg.update(token);
            return sg.sign();
        }

        /** Android 专用的 RSAPublicKey 524 字节结构，base64 后附 null 结尾。 */
        byte[] pubkeyPayload() {
            byte[] encoded = encodePubkey();
            String b64 = Base64.encodeToString(encoded, Base64.NO_WRAP);
            byte[] line = (b64 + " aicode@android").getBytes(StandardCharsets.US_ASCII);
            return Arrays.copyOf(line, line.length + 1);
        }

        private byte[] encodePubkey() {
            BigInteger r32 = BigInteger.ONE.shiftLeft(32);
            BigInteger n0inv = n.mod(r32).modInverse(r32);
            n0inv = r32.subtract(n0inv);
            BigInteger r = BigInteger.ONE.shiftLeft(2048);
            BigInteger rr = r.multiply(r).mod(n);
            ByteBuffer b = ByteBuffer.allocate(524).order(ByteOrder.LITTLE_ENDIAN);
            b.putInt(64);
            b.putInt(n0inv.intValue());
            b.put(toFixedLE(n, 256));
            b.put(toFixedLE(rr, 256));
            b.putInt(e.intValue());
            return b.array();
        }

        private static byte[] toFixedLE(BigInteger v, int len) {
            byte[] be = v.toByteArray();
            byte[] out = new byte[len];
            int i = be.length - 1;
            int j = 0;
            while (i >= 0 && j < len) out[j++] = be[i--];
            return out;
        }

        private static byte[] readFile(File f) throws IOException {
            ByteArrayOutputStream bos = new ByteArrayOutputStream();
            try (FileInputStream fis = new FileInputStream(f)) {
                byte[] buf = new byte[4096];
                int n;
                while ((n = fis.read(buf)) > 0) bos.write(buf, 0, n);
            }
            return bos.toByteArray();
        }

        private static void writeFile(File f, byte[] data) throws IOException {
            try (FileOutputStream fos = new FileOutputStream(f)) {
                fos.write(data);
                fos.flush();
            }
            f.setReadable(true, true);
            f.setWritable(true, true);
        }
    }
}

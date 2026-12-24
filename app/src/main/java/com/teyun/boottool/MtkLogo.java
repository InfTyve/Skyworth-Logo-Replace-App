package com.teyun.boottool;

import android.graphics.Bitmap;

import java.io.ByteArrayOutputStream;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.zip.DataFormatException;
import java.util.zip.Deflater;
import java.util.zip.Inflater;

/**
 * MTK logo 镜像：512 字节头（magic 0x58881688）+ 块表 + 每块 zlib 数据。
 * 负责解析、像素解码/编码、尺寸候选与重新打包。
 */
final class MtkLogo {

    static final int HEADER_SIZE = 512;
    static final int MAGIC = 0x58881688;

    private static final String SIZE_TABLE =
            "2560x800x2\n1080x1920x2\n800x1280x2\n720x1280x2\n600x1024x2\n540x960x2\n"
            + "480x853x2\n480x854x2\n480x856x2\n480x800x2\n320x480x2\n240x320x2\n240x320x4\n"
            + "304x52x2\n304x1x2\n218x51x2\n169x28x2\n169x1x2\n163x29x2\n163x1x2\n138x20x2\n"
            + "138x2x2\n135x24x2\n135x1x2\n108x121x2\n102x1x2\n84x121x2\n63x105x2\n57x64x2\n"
            + "48x54x2\n45x139x2\n45x64x2\n38x54x2\n36x51x2\n32x105x2\n32x36x2\n30x27x2\n"
            + "27x36x2\n15x27x2\n480x854x4\n38x54x4\n48x54x4\n135x24x4\n135x1x4\n720x1280x4\n"
            + "45x64x4\n57x64x4\n163x29x4\n163x1x4\n540x960x4\n";

    private static final int[] W_HINT = {15, 27, 30, 32, 36, 38, 45, 48, 57, 63, 84, 102, 108, 135, 138, 163, 169, 218, 304};
    private static final int[] H_HINT = {1, 2, 20, 24, 27, 28, 29, 36, 51, 52, 54, 64, 105, 121, 139, 480};

    static final class Block {
        final int index;
        int width, height, depth;   // width=0 表示尺寸未知或非图像
        byte[] raw;                 // 解压后的像素/数据（解压失败为 null）
        final byte[] compressed;    // 镜像中的原始压缩块（raw 容器为 null）
        boolean modified;
        boolean pending;            // 尺寸靠反推得到，待用户确认

        Block(int index, int width, int height, int depth, byte[] raw, byte[] compressed) {
            this.index = index;
            this.width = width;
            this.height = height;
            this.depth = depth;
            this.raw = raw;
            this.compressed = compressed;
        }

        boolean isImage() {
            return width > 0;
        }

        boolean isPending() {
            return pending || (width == 0 && raw != null && raw.length > 0);
        }

        byte[] binaryBytes() {
            return raw != null ? raw : (compressed != null ? compressed : new byte[0]);
        }

        Bitmap toBitmap() {
            int n = width * height;
            int[] px = new int[n];
            if (depth == 2) {
                for (int i = 0; i < n; i++) {
                    int v = (raw[i * 2] & 0xFF) | ((raw[i * 2 + 1] & 0xFF) << 8);
                    px[i] = 0xFF000000 | (((v >> 11) & 31) << 19) | (((v >> 5) & 63) << 10) | ((v & 31) << 3);
                }
            } else {
                for (int i = 0; i < n; i++) {
                    int o = i * 4;
                    px[i] = ((raw[o + 3] & 0xFF) << 24) | ((raw[o + 2] & 0xFF) << 16)
                            | ((raw[o + 1] & 0xFF) << 8) | (raw[o] & 0xFF);
                }
            }
            Bitmap bmp = Bitmap.createBitmap(width, height, Bitmap.Config.ARGB_8888);
            bmp.setPixels(px, 0, width, 0, 0, width, height);
            return bmp;
        }

        void replacePixels(int[] argb) {
            if (!isImage()) throw new IllegalStateException("该块不是图像");
            if (argb.length != width * height) throw new IllegalArgumentException("像素数量不匹配");
            byte[] out = new byte[raw.length];
            int n = width * height;
            if (depth == 2) {
                for (int i = 0; i < n; i++) {
                    int p = argb[i];
                    int v = ((((p >> 16) & 0xFF) >> 3) << 11) | ((((p >> 8) & 0xFF) >> 2) << 5) | ((p & 0xFF) >> 3);
                    out[i * 2] = (byte) v;
                    out[i * 2 + 1] = (byte) (v >> 8);
                }
            } else {
                for (int i = 0; i < n; i++) {
                    int p = argb[i];
                    int o = i * 4;
                    out[o] = (byte) (p & 0xFF);
                    out[o + 1] = (byte) ((p >> 8) & 0xFF);
                    out[o + 2] = (byte) ((p >> 16) & 0xFF);
                    out[o + 3] = (byte) ((p >>> 24) & 0xFF);
                }
            }
            raw = out;
            modified = true;
        }

        void assignSize(int w, int h, int d) throws Exception {
            if (w <= 0 || h <= 0 || (d != 2 && d != 4)) throw new Exception("尺寸或色深非法");
            long need = (long) w * h * d;
            if (raw == null || need != raw.length) {
                throw new Exception("尺寸 " + w + "x" + h + "x" + d + " 需要 " + need
                        + " 字节，但该块为 " + (raw == null ? 0 : raw.length) + " 字节");
            }
            width = w;
            height = h;
            depth = d;
            pending = false;
        }
    }

    private static final class Size {
        final int w, h, depth;

        Size(int w, int h, int depth) {
            this.w = w;
            this.h = h;
            this.depth = depth;
        }

        int key() {
            return w * h * depth;
        }

        float aspect() {
            return (float) w / h;
        }
    }

    private static final Map<Integer, List<Size>> SIZES = new HashMap<>();

    static {
        for (String line : SIZE_TABLE.split("\n")) {
            String[] p = line.split("x");
            Size s = new Size(Integer.parseInt(p[0]), Integer.parseInt(p[1]), Integer.parseInt(p[2]));
            List<Size> list = SIZES.get(s.key());
            if (list == null) {
                list = new ArrayList<>();
                SIZES.put(s.key(), list);
            }
            list.add(s);
        }
    }

    final String tag;
    final boolean rawMode;
    final int fileSize;
    final byte[] header;
    final List<Block> blocks = new ArrayList<>();
    final List<String> warnings = new ArrayList<>();

    private MtkLogo(String tag, boolean rawMode, int fileSize, byte[] header) {
        this.tag = tag;
        this.rawMode = rawMode;
        this.fileSize = fileSize;
        this.header = header;
    }

    static MtkLogo parse(byte[] data) throws Exception {
        if (data.length < HEADER_SIZE) {
            throw new Exception("不是 MTK LOGO 镜像：文件只有 " + data.length + " 字节");
        }
        int magic = u32(data, 0);
        if (magic != MAGIC) {
            throw new Exception(String.format("不是 MTK LOGO 镜像：magic=0x%08X，期望 0x58881688", magic));
        }
        String tag = new String(data, 8, 8, StandardCharsets.ISO_8859_1).replace("\0", "");
        byte[] header = Arrays.copyOf(data, HEADER_SIZE);
        int payloadLen = data.length - HEADER_SIZE;
        int dataLen = u32(data, 4);
        if (dataLen > payloadLen) {
            throw new Exception("dataLen=" + dataLen + " 超出文件可用数据 " + payloadLen + " 字节，文件可能被截断");
        }

        if (!looksLikeBlockTable(data)) {
            if (tag.equalsIgnoreCase("LOGO")) {
                throw new Exception("LOGO 容器的块表损坏或偏移非法");
            }
            MtkLogo logo = new MtkLogo(tag, true, data.length, header);
            logo.warnings.add("payload 不是 LOGO 块表，已按 raw 模式原样保留（tag=" + (tag.isEmpty() ? "<空>" : tag) + "）");
            logo.blocks.add(new Block(0, 0, 0, 0, Arrays.copyOfRange(data, HEADER_SIZE, HEADER_SIZE + dataLen), null));
            return logo;
        }

        MtkLogo logo = new MtkLogo(tag, false, data.length, header);
        int count = u32(data, HEADER_SIZE);
        int tableLen = u32(data, HEADER_SIZE + 4);
        int limit = dataLen;
        if (tableLen != dataLen) {
            if (tableLen >= 8 && tableLen <= payloadLen) {
                limit = tableLen;
                logo.warnings.add("dataLen 不一致：头部声明 " + dataLen + " 字节，块表声明 " + tableLen + " 字节；已按块表继续解析");
            } else {
                logo.warnings.add("dataLen 不一致：块表声明 " + tableLen + " 字节，头部声明 " + dataLen + " 字节；已按头部长度继续解析");
            }
        }
        if (count > 65536) {
            throw new Exception("块数量异常：" + count);
        }
        int tableBytes = 8 + 4 * count;
        if (tableBytes > limit) {
            throw new Exception("块表需要 " + tableBytes + " 字节，但 payload 仅 " + limit + " 字节");
        }
        int[] offsets = new int[count];
        for (int i = 0; i < count; i++) {
            offsets[i] = u32(data, HEADER_SIZE + 8 + i * 4);
        }
        if (count > 0) {
            if (offsets[0] != tableBytes) {
                throw new Exception("首个块偏移应为 " + tableBytes + "，实际为 " + offsets[0]);
            }
            for (int i = 1; i < count; i++) {
                if (offsets[i] <= offsets[i - 1]) {
                    throw new Exception("块偏移未严格递增：offsets[" + i + "]");
                }
                if (offsets[i] >= limit) {
                    throw new Exception("块偏移越界：offsets[" + i + "]");
                }
            }
        }

        List<Size> neighbors = new ArrayList<>();
        for (int i = 0; i < count; i++) {
            int start = HEADER_SIZE + offsets[i];
            int end = HEADER_SIZE + (i + 1 < count ? offsets[i + 1] : limit);
            byte[] compressed = Arrays.copyOfRange(data, start, end);
            byte[] raw = inflate(compressed);
            if (raw == null) {
                if (compressed.length > 0) {
                    logo.warnings.add("第 " + i + " 块不是有效的 zlib 数据，已按二进制块原样保留");
                }
                logo.blocks.add(new Block(i, 0, 0, 0, null, compressed));
                continue;
            }
            if (raw.length == 0) {
                logo.blocks.add(new Block(i, 0, 0, 0, raw, compressed));
                continue;
            }
            Size size = resolve(raw.length, raw, neighbors);
            boolean inferred = false;
            if (size == null) {
                size = infer(raw.length, neighbors);
                inferred = true;
            }
            if (size != null) {
                Block blk = new Block(i, size.w, size.h, size.depth, raw, compressed);
                blk.pending = inferred;
                logo.blocks.add(blk);
                neighbors.add(size);
            } else {
                logo.blocks.add(new Block(i, 0, 0, 0, raw, compressed));
                logo.warnings.add("第 " + i + " 块解压后 " + raw.length + " 字节无法自动匹配，请手动设置尺寸");
            }
        }
        return logo;
    }

    /** 按长度反推候选尺寸，返回 {width, height, depth, scorePercent} 列表。 */
    List<int[]> sizeCandidates(Block block) {
        int len = block.raw == null ? 0 : block.raw.length;
        if (len <= 0) return new ArrayList<>();
        List<Size> neighbors = new ArrayList<>();
        for (Block b : blocks) {
            if (b != block && b.isImage()) neighbors.add(new Size(b.width, b.height, b.depth));
        }
        List<Float> aspects = new ArrayList<>();
        for (Size s : neighbors) aspects.add(s.aspect());
        java.util.Collections.sort(aspects);
        float hint = aspects.isEmpty() ? 0f : aspects.get(aspects.size() / 2);

        Map<String, float[]> map = new LinkedHashMap<>();
        List<Size> exact = SIZES.get(len);
        if (exact != null) {
            for (Size s : exact) {
                float sc = 1f;
                if (exact.size() > 1) {
                    sc = (hint > 0f && Math.abs(s.aspect() - hint) < 0.2f) ? 0.98f : 0.4f;
                }
                put(map, s.w, s.h, s.depth, sc);
            }
        }
        for (Size n : neighbors) {
            if (n.key() == len) put(map, n.w, n.h, n.depth, 0.9f);
            for (int d : new int[]{2, 4}) {
                if (n.w * n.h * d == len) put(map, n.w, n.h, d, 0.85f);
            }
        }
        for (int d : new int[]{2, 4}) {
            if (len % d != 0) continue;
            int px = len / d;
            for (int w = 2; (long) w * w <= px; w++) {
                if (px % w != 0) continue;
                int h = px / w;
                int[][] whs = {{w, h}, {h, w}};
                for (int[] wh : whs) {
                    if (wh[0] < 2 || wh[1] < 2) continue;
                    float sc;
                    if (hint > 0f) {
                        float ratio = ((float) wh[0] / wh[1]) / hint;
                        if (ratio < 1f / 1.5f || ratio > 1.5f) continue;
                        sc = Math.max(0.6f, 0.85f - 0.25f * Math.min(Math.abs(log2(ratio)), 1f));
                    } else {
                        sc = score(wh[0], wh[1], d);
                    }
                    put(map, wh[0], wh[1], d, sc);
                }
            }
        }
        List<float[]> list = new ArrayList<>(map.values());
        list.sort((a, b) -> {
            if (a[3] != b[3]) return Float.compare(b[3], a[3]);
            if (a[2] != b[2]) return Float.compare(b[2], a[2]);
            return Float.compare(b[0], a[0]);
        });
        List<int[]> out = new ArrayList<>();
        for (int i = 0; i < list.size() && i < 16; i++) {
            float[] c = list.get(i);
            out.add(new int[]{(int) c[0], (int) c[1], (int) c[2], Math.round(c[3] * 100)});
        }
        return out;
    }

    /** 重新打包为镜像；未修改的块沿用原压缩数据，变小的镜像补零到原文件大小。 */
    byte[] serialize() {
        byte[] payload;
        if (rawMode) {
            payload = blocks.isEmpty() ? new byte[0] : blocks.get(0).binaryBytes();
        } else {
            int count = blocks.size();
            byte[][] datas = new byte[count][];
            int total = 8 + 4 * count;
            for (int i = 0; i < count; i++) {
                datas[i] = blockData(blocks.get(i));
                total += datas[i].length;
            }
            payload = new byte[total];
            putU32(payload, 0, count);
            putU32(payload, 4, total);
            int off = 8 + 4 * count;
            for (int i = 0; i < count; i++) {
                putU32(payload, 8 + i * 4, off);
                System.arraycopy(datas[i], 0, payload, off, datas[i].length);
                off += datas[i].length;
            }
        }
        byte[] out = new byte[HEADER_SIZE + payload.length];
        System.arraycopy(header, 0, out, 0, HEADER_SIZE);
        putU32(out, 0, MAGIC);
        putU32(out, 4, payload.length);
        System.arraycopy(payload, 0, out, HEADER_SIZE, payload.length);
        if (out.length < fileSize) {
            byte[] padded = new byte[fileSize];
            System.arraycopy(out, 0, padded, 0, out.length);
            out = padded;
        }
        return out;
    }

    private static byte[] blockData(Block b) {
        if (!b.modified && b.compressed != null) return b.compressed;
        if (b.isImage() || b.isPending()) return deflate(b.raw);
        return b.raw != null ? b.raw : (b.compressed != null ? b.compressed : new byte[0]);
    }

    private static void put(Map<String, float[]> map, int w, int h, int d, float sc) {
        String key = w + "x" + h + "x" + d;
        float[] old = map.get(key);
        if (old == null || sc > old[3]) map.put(key, new float[]{w, h, d, sc});
    }

    private static boolean looksLikeBlockTable(byte[] data) {
        int n = data.length - HEADER_SIZE;
        if (n < 8) return false;
        int count = u32(data, HEADER_SIZE);
        int tableLen = u32(data, HEADER_SIZE + 4);
        int dataLen = u32(data, 4);
        if (dataLen > n) return false;
        if (count == 0) return dataLen == 8 && tableLen == 8;
        if (count > 65536 || count > (n - 8) / 4) return false;
        int first = 8 + 4 * count;
        int limit = (tableLen >= 8 && tableLen <= n) ? tableLen : dataLen;
        if (first > limit) return false;
        int prev = u32(data, HEADER_SIZE + 8);
        if (prev != first) return false;
        for (int c = 1; c < count; c++) {
            int off = u32(data, HEADER_SIZE + 8 + c * 4);
            if (off <= prev || off >= limit) return false;
            prev = off;
        }
        return true;
    }

    private static Size resolve(int len, byte[] raw, List<Size> neighbors) {
        List<Size> cands = SIZES.get(len);
        if (cands == null) return null;
        if (cands.size() == 1) return cands.get(0);
        List<Size> d4 = new ArrayList<>();
        List<Size> d2 = new ArrayList<>();
        for (Size s : cands) {
            if (s.depth == 4) d4.add(s);
            else d2.add(s);
        }
        boolean alphaOk = len % 4 == 0 && alphaValidity(raw, len) >= 0.9f;
        if (alphaOk && !d4.isEmpty()) return pick(d4, neighbors);
        if (!d2.isEmpty()) return pick(d2, neighbors);
        return pick(d4, neighbors);
    }

    private static Size pick(List<Size> cands, List<Size> neighbors) {
        for (Size s : cands) {
            for (Size n : neighbors) {
                if (n.w == s.w && n.h == s.h && n.depth == s.depth) return s;
            }
        }
        for (Size s : cands) {
            for (Size n : neighbors) {
                if (Math.abs(n.aspect() - s.aspect()) < 0.01f) return s;
            }
        }
        Size best = cands.get(0);
        for (Size s : cands) {
            if (score(s.w, s.h, s.depth) > score(best.w, best.h, best.depth)) best = s;
        }
        return best;
    }

    private static Size infer(int len, List<Size> neighbors) {
        for (Size s : neighbors) {
            if (s.key() == len) return s;
        }
        for (Size s : neighbors) {
            for (int d : new int[]{2, 4}) {
                if (s.w * s.h * d == len) return new Size(s.w, s.h, d);
            }
        }
        List<Float> aspects = new ArrayList<>();
        for (Size s : neighbors) aspects.add(s.aspect());
        java.util.Collections.sort(aspects);
        float hint = aspects.isEmpty() ? 0f : aspects.get(aspects.size() / 2);

        Size best = null;
        float bestScore = 0f;
        for (int d : new int[]{2, 4}) {
            if (len % d != 0) continue;
            int px = len / d;
            for (int w = 2; (long) w * w <= px; w++) {
                if (px % w != 0) continue;
                int h = px / w;
                int[][] whs = {{w, h}, {h, w}};
                for (int[] wh : whs) {
                    if (wh[0] < 8 || wh[1] < 8) continue;
                    float sc;
                    if (hint > 0f) {
                        float ratio = ((float) wh[0] / wh[1]) / hint;
                        if (ratio < 1f / 1.5f || ratio > 1.5f) continue;
                        sc = Math.max(0.6f, 0.85f - 0.25f * Math.min(Math.abs(log2(ratio)), 1f));
                    } else {
                        sc = score(wh[0], wh[1], d);
                    }
                    if (sc > bestScore || (sc == bestScore && best != null
                            && (d > best.depth || (d == best.depth && wh[0] > best.w)))) {
                        bestScore = sc;
                        best = new Size(wh[0], wh[1], d);
                    }
                }
            }
        }
        return bestScore >= 0.62f ? best : null;
    }

    private static float log2(float x) {
        return (float) (Math.log(x) / Math.log(2));
    }

    private static float alphaValidity(byte[] raw, int len) {
        int total = Math.min(len / 4, 65536);
        int stride = Math.max(1, (len / 4) / total);
        int checked = 0, valid = 0;
        for (int i = 0; i < len / 4 && checked < total; i += stride) {
            int a = raw[i * 4 + 3] & 0xFF;
            if (a == 0 || a == 255) valid++;
            checked++;
        }
        return checked == 0 ? 0f : (float) valid / checked;
    }

    private static float score(int w, int h, int depth) {
        float s = 0.6f;
        if (w >= 16 && h >= 16) s += 0.05f;
        if (w % 8 == 0 || contains(W_HINT, w)) s += 0.03f;
        if (h % 8 == 0 || contains(H_HINT, h)) s += 0.03f;
        float r = (float) w / h;
        if (r >= 0.3f && r <= 2.4f) s += 0.04f;
        if (depth == 4) s += 0.01f;
        return Math.min(0.75f, s);
    }

    private static boolean contains(int[] arr, int v) {
        for (int x : arr) if (x == v) return true;
        return false;
    }

    private static byte[] inflate(byte[] data) {
        Inflater inf = new Inflater();
        inf.setInput(data);
        ByteArrayOutputStream out = new ByteArrayOutputStream();
        byte[] buf = new byte[8192];
        try {
            while (!inf.finished()) {
                int n = inf.inflate(buf);
                if (n == 0) {
                    if (inf.needsInput() || inf.needsDictionary()) break;
                    continue;
                }
                out.write(buf, 0, n);
            }
        } catch (DataFormatException e) {
            // 部分镜像尾部带冗余字节：保留已解出的部分
        } finally {
            inf.end();
        }
        return out.size() == 0 ? null : out.toByteArray();
    }

    private static byte[] deflate(byte[] raw) {
        Deflater def = new Deflater(Deflater.BEST_COMPRESSION);
        def.setInput(raw);
        def.finish();
        ByteArrayOutputStream out = new ByteArrayOutputStream();
        byte[] buf = new byte[8192];
        while (!def.finished()) out.write(buf, 0, def.deflate(buf));
        def.end();
        return out.toByteArray();
    }

    private static int u32(byte[] b, int off) {
        return (b[off] & 0xFF) | ((b[off + 1] & 0xFF) << 8) | ((b[off + 2] & 0xFF) << 16) | ((b[off + 3] & 0xFF) << 24);
    }

    private static void putU32(byte[] b, int off, int v) {
        b[off] = (byte) v;
        b[off + 1] = (byte) (v >> 8);
        b[off + 2] = (byte) (v >> 16);
        b[off + 3] = (byte) (v >> 24);
    }
}

package com.teyun.boottool;

import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import java.util.Locale;
import java.util.zip.CRC32;
import java.util.zip.GZIPInputStream;
import java.util.zip.GZIPOutputStream;

/**
 * Amlogic（晶晨）AML_RES! logo.img 解包/打包核心实现（纯 Java，对应 Python 版脚本）。
 *
 * 镜像结构（对应 u-boot 的 AmlResImgHead_t / pack_header）：
 *   Header 0x40 字节：
 *     +0x00 u32 crc            ~crc32(+0x04 起至 total_len) 的晶晨校验值，随镜像内容变化
 *     +0x04 u32 version        1 或 2
 *     +0x08 8s  signature      "AML_RES!"，格式标识
 *     +0x10 u32 total_len      有效数据末尾偏移
 *     +0x14 u32 count          资源项数
 *     +0x18 u32 align_sz       数据对齐粒度（通常 16）
 *     +0x1C u32 reserved
 *     +0x20 32 字节保留
 *   Entry 每项 0x40 字节：
 *     +0x00 u32 magic = 0x27051956 (U-Boot IH_MAGIC)
 *     +0x04 u32 hcrc
 *     +0x08 u32 data_len       数据长度（可能是 gzip 压缩后的长度）
 *     +0x0C u32 data_offset    数据起始偏移
 *     +0x10 u32 end
 *     +0x14 u32 next_ptr       下一表项偏移，最后一项为 0
 *     +0x18 u32 dcrc
 *     +0x1C u32 id
 *     +0x20 32s name           资源名（bootup / upgrade_success 等）
 *   Data 从 0x40 + count * 0x40 开始，每项后填充 1~align_sz 字节使下一项落在
 *   下一个 align_sz 字节边界；内容为裸 BMP 或 gzip 压缩的 BMP。
 */
public final class AmlLogo {

    public static final int ENTRY_MAGIC = 0x27051956;
    public static final int HEADER_SIZE = 0x40;
    public static final int ENTRY_SIZE = 0x40;
    public static final int VERSION_V1 = 1;
    public static final int VERSION_V2 = 2;
    private static final byte[] SIGNATURE = "AML_RES!".getBytes(StandardCharsets.US_ASCII);

    private AmlLogo() {}

    /** 一条资源记录。 */
    public static final class Entry {
        public int index;
        public String name;
        public int id;
        public int nextPtr;
        public final int[] reserved = new int[3];
        public int dataOffset;
        public int dataLen;
        public boolean compressed;
        public byte[] raw;       // 原始载荷（gzip 或裸 BMP）
        public byte[] decoded;   // 解压后的 BMP
        public int width, height, bpp; // BMP 规格，非 BMP 为 0
        public String fileName;  // 解包到目录使用的文件名
    }

    /** 解析结果。 */
    public static final class Image {
        public final byte[] bytes;
        public final int imageSize;
        public final int version, alignSz, field1c, totalLen, count;
        public final List<Entry> entries;

        Image(byte[] bytes, int version, int alignSz, int field1c, int totalLen,
              int count, List<Entry> entries) {
            this.bytes = bytes;
            this.imageSize = bytes.length;
            this.version = version;
            this.alignSz = alignSz;
            this.field1c = field1c;
            this.totalLen = totalLen;
            this.count = count;
            this.entries = entries;
        }
    }

    /** 解析镜像；校验头部、表项魔数与数据边界，并自动解压 gzip 资源。 */
    public static Image parse(byte[] data) throws IOException {
        if (data == null || data.length < HEADER_SIZE) {
            throw new IOException("文件过小，不是有效的 logo.img");
        }
        int version = u32(data, 4);
        byte[] sig = Arrays.copyOfRange(data, 8, 16);
        if (!Arrays.equals(sig, SIGNATURE)) {
            throw new IOException(String.format(Locale.US,
                    "镜像头不匹配：signature=%s（期望 AML_RES!）",
                    new String(sig, StandardCharsets.US_ASCII)));
        }
        if (version != VERSION_V1 && version != VERSION_V2) {
            throw new IOException("不支持的 AML_RES 版本：" + version);
        }
        int totalLen = u32(data, 0x10);
        int count = u32(data, 0x14);
        int alignSz = u32(data, 0x18);
        int field1c = u32(data, 0x1C);
        if (alignSz <= 0 || (alignSz & (alignSz - 1)) != 0) {
            throw new IOException("数据对齐参数异常：align_sz=" + alignSz);
        }
        if (count <= 0 || HEADER_SIZE + count * ENTRY_SIZE > data.length) {
            throw new IOException("资源数量异常：count=" + count);
        }

        List<Entry> entries = new ArrayList<>(count);
        for (int i = 0; i < count; i++) {
            int off = HEADER_SIZE + i * ENTRY_SIZE;
            int emagic = u32(data, off);
            if (emagic != ENTRY_MAGIC) {
                throw new IOException(String.format(Locale.US,
                        "第 %d 项表项魔数错误：0x%08x @ 0x%x", i, emagic, off));
            }
            Entry e = new Entry();
            e.index = i;
            e.reserved[0] = u32(data, off + 4);
            e.dataLen = u32(data, off + 8);
            e.dataOffset = u32(data, off + 12);
            e.reserved[1] = u32(data, off + 16);
            e.nextPtr = u32(data, off + 20);
            e.reserved[2] = u32(data, off + 24);
            e.id = u32(data, off + 28);
            byte[] nameBytes = new byte[32];
            System.arraycopy(data, off + 32, nameBytes, 0, 32);
            int nul = 0;
            while (nul < nameBytes.length && nameBytes[nul] != 0) nul++;
            e.name = new String(nameBytes, 0, nul, StandardCharsets.US_ASCII);
            if (e.dataLen < 0 || e.dataOffset < 0 || (long) e.dataOffset + e.dataLen > data.length) {
                throw new IOException(String.format(Locale.US,
                        "第 %d 项数据越界：offset=0x%x, len=%d", i, e.dataOffset, e.dataLen));
            }
            e.raw = Arrays.copyOfRange(data, e.dataOffset, e.dataOffset + e.dataLen);
            e.compressed = e.raw.length >= 2 && (e.raw[0] & 0xFF) == 0x1f && (e.raw[1] & 0xFF) == 0x8b;
            e.decoded = e.compressed ? gunzip(e.raw) : e.raw;
            int[] info = bmpInfo(e.decoded);
            if (info != null) {
                e.width = info[0];
                e.height = info[1];
                e.bpp = info[2];
            }
            e.fileName = fileNameFor(e);
            entries.add(e);
        }
        return new Image(data, version, alignSz, field1c, totalLen, count, entries);
    }

    /**
     * 用解码后的 BMP 列表重新打包镜像。
     *
     * decodedList 与 base.entries 一一对应；元素为 null 或与原解码结果相同时
     * 直接复用原 raw 字节（保证未修改的资源字节级无损）。
     */
    public static byte[] pack(Image base, byte[][] decodedList) throws IOException {
        if (base == null || decodedList == null || decodedList.length != base.entries.size()) {
            throw new IOException("打包参数与资源数量不匹配");
        }
        int count = base.entries.size();
        byte[][] payloads = new byte[count][];
        for (int i = 0; i < count; i++) {
            Entry e = base.entries.get(i);
            byte[] dec = decodedList[i];
            if (dec == null || Arrays.equals(dec, e.decoded)) {
                payloads[i] = e.raw;
            } else {
                payloads[i] = e.compressed ? gzip(dec) : dec;
            }
        }

        int cursor = HEADER_SIZE + count * ENTRY_SIZE;
        int[] offsets = new int[count];
        for (int i = 0; i < count; i++) {
            offsets[i] = cursor;
            cursor = alignNext(cursor + payloads[i].length, base.alignSz);
        }
        int totalLen = cursor;
        int imageSize = base.imageSize;
        if (totalLen > imageSize) {
            throw new IOException(String.format(Locale.US,
                    "打包后有效数据 0x%x 超过镜像大小 0x%x，请缩小图片", totalLen, imageSize));
        }

        byte[] out = new byte[imageSize];
        putU32(out, 4, base.version);
        System.arraycopy(SIGNATURE, 0, out, 8, 8);
        putU32(out, 0x10, totalLen);
        putU32(out, 0x14, count);
        putU32(out, 0x18, base.alignSz);
        putU32(out, 0x1C, base.field1c);

        for (int i = 0; i < count; i++) {
            Entry e = base.entries.get(i);
            int off = HEADER_SIZE + i * ENTRY_SIZE;
            byte[] nameBytes = e.name.getBytes(StandardCharsets.US_ASCII);
            if (nameBytes.length > 32) {
                throw new IOException("资源名超过 32 字节：" + e.name);
            }
            putU32(out, off, ENTRY_MAGIC);
            putU32(out, off + 4, e.reserved[0]);
            putU32(out, off + 8, payloads[i].length);
            putU32(out, off + 12, offsets[i]);
            putU32(out, off + 16, e.reserved[1]);
            putU32(out, off + 20, i + 1 < count ? HEADER_SIZE + (i + 1) * ENTRY_SIZE : 0);
            putU32(out, off + 24, e.reserved[2]);
            putU32(out, off + 28, e.id);
            System.arraycopy(nameBytes, 0, out, off + 32, nameBytes.length);
            System.arraycopy(payloads[i], 0, out, offsets[i], payloads[i].length);
        }
        putU32(out, 0, amlCrc(out, 4, totalLen));
        return out;
    }

    /** 每项数据后至少保留 1 字节填充，再对齐到下一个 align 字节边界。 */
    private static int alignNext(int value, int align) {
        return (value / align + 1) * align;
    }

    /** 晶晨资源头部 CRC：标准 CRC32 按位取反。 */
    private static int amlCrc(byte[] b, int from, int to) {
        CRC32 crc = new CRC32();
        crc.update(b, from, to - from);
        return (int) ~crc.getValue();
    }

    /** 解包到 /sdcard/LogoTool/Amg 时使用的文件名：<序号>_<资源名>.bmp。 */
    public static String fileNameFor(Entry e) {
        return String.format(Locale.US, "%02d_%s.bmp", e.index, safeName(e.name));
    }

    private static String safeName(String name) {
        StringBuilder sb = new StringBuilder();
        for (int i = 0; i < name.length(); i++) {
            char c = name.charAt(i);
            if (Character.isLetterOrDigit(c) || c == '-' || c == '_' || c == '.') sb.append(c);
            else sb.append('_');
        }
        return sb.toString();
    }

    public static byte[] gunzip(byte[] data) throws IOException {
        try (GZIPInputStream gis = new GZIPInputStream(new ByteArrayInputStream(data));
             ByteArrayOutputStream bos = new ByteArrayOutputStream()) {
            byte[] buf = new byte[64 * 1024];
            int n;
            while ((n = gis.read(buf)) > 0) bos.write(buf, 0, n);
            return bos.toByteArray();
        }
    }

    /** 按 Amlogic 常见 gzip 头（mtime=0, OS=3）压缩。 */
    public static byte[] gzip(byte[] data) throws IOException {
        ByteArrayOutputStream bos = new ByteArrayOutputStream();
        try (GZIPOutputStream gos = new GZIPOutputStream(bos, 64 * 1024)) {
            gos.write(data);
        }
        byte[] out = bos.toByteArray();
        if (out.length >= 10) out[9] = 3;
        return out;
    }

    /** 解析 BMP 头，返回 {width, height, bpp}；不是 BMP 返回 null。 */
    private static int[] bmpInfo(byte[] bmp) {
        if (bmp == null || bmp.length < 54 || bmp[0] != 'B' || bmp[1] != 'M') return null;
        int width = i32(bmp, 18);
        int height = Math.abs(i32(bmp, 22));
        int bpp = u16(bmp, 28);
        if (width <= 0 || height <= 0) return null;
        return new int[]{width, height, bpp};
    }

    /** 供界面显示的描述。 */
    public static String describeBmp(byte[] bmp) {
        int[] info = bmpInfo(bmp);
        if (info == null) return "非 BMP 图像";
        return info[0] + "x" + info[1] + " " + info[2] + "bpp";
    }

    private static int u16(byte[] b, int off) {
        return (b[off] & 0xFF) | ((b[off + 1] & 0xFF) << 8);
    }

    private static int u32(byte[] b, int off) {
        return (b[off] & 0xFF) | ((b[off + 1] & 0xFF) << 8)
                | ((b[off + 2] & 0xFF) << 16) | ((b[off + 3] & 0xFF) << 24);
    }

    private static int i32(byte[] b, int off) {
        return u32(b, off);
    }

    private static void putU32(byte[] b, int off, int v) {
        b[off] = (byte) (v & 0xFF);
        b[off + 1] = (byte) ((v >>> 8) & 0xFF);
        b[off + 2] = (byte) ((v >>> 16) & 0xFF);
        b[off + 3] = (byte) ((v >>> 24) & 0xFF);
    }
}

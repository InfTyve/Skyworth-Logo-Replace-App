package com.teyun.boottool;

import android.content.Context;
import android.graphics.Bitmap;
import android.graphics.BitmapFactory;
import android.net.Uri;

import java.io.ByteArrayOutputStream;
import java.io.File;
import java.io.FileOutputStream;
import java.io.InputStream;
import java.nio.ByteBuffer;
import java.nio.ByteOrder;

/**
 * 开机图片替换。
 *
 * 依据反编译：
 *  - 天空平台 setBootPicPath 统一把源图 resize 到 /data/local/logo.jpg (JPEG)
 *  - rtd2851d 的 bootup_logo.raw 是纯裸 RGB888（无文件头），需直接按像素写
 *
 * 大文件不通过命令行 base64 传递（会超 ARG_MAX），而是先用 FileOutputStream
 * 写到 App 私有目录，再由特权 shell 用 cp 拷到目标路径。
 */
public class BootImageReplacer {

    public static final String TAG = "BootTool.Img";
    public static final String LOGO_PATH = "/data/local/logo.jpg";

    public enum InputKind { RAW_RGB888, JPEG, AUTO }

    public static class Prepared {
        public final byte[] bytes;
        public final String ext;      // .jpg 或 .raw
        public final String targetPath;
        public final String describe;

        Prepared(byte[] bytes, String ext, String targetPath, String describe) {
            this.bytes = bytes;
            this.ext = ext;
            this.targetPath = targetPath;
            this.describe = describe;
        }
    }

    /**
     * 读取 Uri 内容并转成最终要写入的字节。
     * - 若内容是无头裸RGB（尺寸刚好 w*h*3）-> 直接透传，目标 .raw
     * - 否则按标准图片解码 -> 缩放到 w*h -> JPEG，目标 .jpg
     */
    public static Prepared prepare(Context ctx, Uri uri, DeviceProfile profile) throws Exception {
        byte[] input = readRawBytes(ctx, uri);

        // 判定裸RGB：文件大小恰好等于 w*h*3，且头部不是任何已知图片magic
        int rawSize = profile.logoWidth * profile.logoHeight * 3;
        if (input.length == rawSize && !hasImageHeader(input)) {
            return new Prepared(input, ".raw", LOGO_PATH,
                    "裸RGB888 " + profile.logoWidth + "x" + profile.logoHeight + " (" + input.length + "B)");
        }

        // 标准图片：解码 -> 缩放 -> JPEG
        Bitmap src = BitmapFactory.decodeByteArray(input, 0, input.length);
        if (src == null) {
            throw new Exception("无法解码图片：既不是标准图片，也不是 " + profile.logoWidth + "x"
                    + profile.logoHeight + " 裸RGB888(" + rawSize + "B)，实际 " + input.length + "B");
        }
        Bitmap scaled = Bitmap.createScaledBitmap(src, profile.logoWidth, profile.logoHeight, false);
        ByteArrayOutputStream bos = new ByteArrayOutputStream();
        scaled.compress(Bitmap.CompressFormat.JPEG, 100, bos);
        return new Prepared(bos.toByteArray(), ".jpg", LOGO_PATH,
                "JPEG " + profile.logoWidth + "x" + profile.logoHeight + " (" + bos.size() + "B)");
    }

    /**
     * 晶晨(Amlogic)专用：标准图片→缩放→JPEG，落到 /data/local/logo.jpg。
     *
     * 依据 vendor 反编译（libskyhal.so / SkyHalDevCtrl::setBootPicPath →
     * replaceBootupBmpInBootlogo）：系统 setBootPicPath 只接受"文件名含 .jpg 且存在"的
     * 标准图片，内部 covertJpgToBmp 转 24 位 BMP 覆盖 logo 镜像的 bootup 条目，
     * 再 res_pack 打包 dd 写回 /dev/block/logo。所以这里必须产出真 JPEG，
     * 且路径用工厂菜单约定的 /data/local/logo.jpg。
     *
     * 与 configPlugin.SystemSets.resizeImage 一致：createScaledBitmap + JPEG 质量 100。
     * 不处理裸RGB——RTD 走 prepare() 原路径，本方法只服务 AML。
     */
    public static Prepared prepareAmlogicJpeg(Context ctx, Uri uri, DeviceProfile profile) throws Exception {
        byte[] input = readRawBytes(ctx, uri);
        Bitmap src = BitmapFactory.decodeByteArray(input, 0, input.length);
        if (src == null) {
            throw new Exception("无法解码为标准图片（JPG/PNG/BMP）：晶晨通道需要标准图片，实际 "
                    + input.length + "B");
        }
        Bitmap scaled = Bitmap.createScaledBitmap(src, profile.logoWidth, profile.logoHeight, false);
        ByteArrayOutputStream bos = new ByteArrayOutputStream();
        scaled.compress(Bitmap.CompressFormat.JPEG, 100, bos);
        byte[] jpeg = bos.toByteArray();
        // 镜像大小上限 8MiB（dd count=16384 bs=512），JPEG 通常远小于此
        if (jpeg.length > 8 * 1024 * 1024) {
            throw new Exception("JPEG 超过 logo 分区 8MiB 上限：" + jpeg.length + "B");
        }
        return new Prepared(jpeg, ".jpg", LOGO_PATH,
                "晶晨JPEG " + profile.logoWidth + "x" + profile.logoHeight + " → " + LOGO_PATH
                        + " (" + jpeg.length + "B)");
    }

    /** 把字节写到 App 私有临时文件，返回绝对路径，避免命令行塞大数据。 */
    public static String writeTemp(Context ctx, byte[] data, String ext) throws Exception {
        File dir = new File(ctx.getFilesDir(), "staging");
        if (!dir.exists() && !dir.mkdirs()) throw new Exception("创建临时目录失败");
        File f = new File(dir, "logo" + ext);
        try (FileOutputStream fos = new FileOutputStream(f)) {
            fos.write(data);
            fos.flush();
        }
        return f.getAbsolutePath();
    }

    /** 生成从临时文件 cp 到目标路径的命令（无大数据参数）。 */
    public static String buildWriteCommand(String srcPath, String targetPath) {
        // app 私有文件普通 shell 可读（同 user 或 root 均可），cp 到 data/local
        return "mkdir -p " + targetPath.substring(0, targetPath.lastIndexOf('/')) + " && "
                + "cp -f " + srcPath + " " + targetPath + " && "
                + "chmod 644 " + targetPath + " && "
                + "sync && echo WROTE " + targetPath + " SIZE=" + new File(targetPath).length();
    }

    public static String buildInspectCommand() {
        return "ls -l " + LOGO_PATH + " 2>/dev/null || echo NO_LOGO";
    }

    /**
     * 探测 U 盘挂载目录（贴合工厂菜单 getExternalDiskInfo()）。
     * 工厂菜单把 bootup_logo.raw 放 U 盘根目录，tvservice 进程一定能读；
     * 返回第一个存在的候选目录，找不到返回 null。
     */
    public static String findUsbDir(PrivilegeManager priv) {
        String[] candidates = {
                "/mnt/usb/sda1", "/mnt/usb/sda", "/mnt/usb/sdd1", "/mnt/usb",
                "/mnt/sda1", "/mnt/external_sd", "/storage/usbcard1",
                "/mnt/mmcblk1p1", "/storage/emulated/0"
        };
        for (String dir : candidates) {
            PrivilegeManager.ExecResult r = priv.exec("test -d '" + dir + "' && echo YES || echo NO");
            if (r.success && r.output.contains("YES")) return dir;
        }
        return null;
    }

    /** 原样读取 Uri 指向的文件字节（不解包、不转换），供工厂菜单通道使用。 */
    public static byte[] readRawBytes(Context ctx, Uri uri) throws Exception {
        ByteArrayOutputStream bos = new ByteArrayOutputStream();
        try (InputStream is = UriUtil.open(ctx, uri)) {
            byte[] buf = new byte[16384];
            int n;
            while ((n = is.read(buf)) > 0) bos.write(buf, 0, n);
        }
        return bos.toByteArray();
    }

    private static boolean hasImageHeader(byte[] d) {
        if (d.length < 8) return false;
        // JPEG FF D8
        if ((d[0] & 0xFF) == 0xFF && (d[1] & 0xFF) == 0xD8) return true;
        // PNG
        if ((d[0] & 0xFF) == 0x89 && d[1] == 'P' && d[2] == 'N' && d[3] == 'G') return true;
        // BMP
        if (d[0] == 'B' && d[1] == 'M') return true;
        // GIF
        if (d[0] == 'G' && d[1] == 'I' && d[2] == 'F') return true;
        // WebP RIFF....WEBP
        if (d[0] == 'R' && d[1] == 'I' && d[2] == 'F' && d[3] == 'F'
                && d[8] == 'W' && d[9] == 'E' && d[10] == 'B' && d[11] == 'P') return true;
        return false;
    }
}

package com.example.boottool;

import android.content.Context;
import android.net.Uri;

import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.io.File;
import java.io.FileOutputStream;
import java.io.InputStream;
import java.util.zip.ZipEntry;
import java.util.zip.ZipInputStream;

/**
 * 生成 Magisk systemless 模块覆盖开机动画（规避 dm-verity）。
 *
 * 反编译确认动画落点（按芯片/机型不同）：
 *  - /system/media/bootanimation.zip          （通用，configPlugin）
 *  - /factory/atv/media/bootanimation.zip     （通用，configPlugin）
 *  - /oem/media/bootanimation.zip             （9H01J，CommonManager）
 *  - /skyworth/media/bootanimation.zip        （动态logo，Utils）
 *
 * Magisk 模块 system/ 映射到真实 /system；/factory、/oem、/skyworth 是独立路径，
 * 只能靠模块内的 post-fs-data.sh 做 bind mount 覆盖，这里一并生成。
 *
 * 大文件通过 App 私有临时文件 + cp 传递，不塞命令行。
 */
public class MagiskModuleInstaller {

    public static final String TAG = "BootTool.Magisk";
    public static final String MOD_ID = "boottool_anim";
    public static final String MOD_DIR = "/data/adb/modules/" + MOD_ID;

    private static final String MODULE_PROP =
            "id=" + MOD_ID + "\n" +
            "name=BootTool Boot Animation\n" +
            "version=2.0\n" +
            "versionCode=2\n" +
            "author=BootTool\n" +
            "description=Systemless boot animation overlay\n";

    /** 读取并校验 bootanimation.zip，写到 App 私有临时文件，返回路径。 */
    public static String stageZip(Context ctx, Uri zipUri) throws Exception {
        ByteArrayOutputStream bos = new ByteArrayOutputStream();
        try (InputStream is = ctx.getContentResolver().openInputStream(zipUri)) {
            if (is == null) throw new Exception("无法打开动画包");
            byte[] buf = new byte[16384];
            int n;
            while ((n = is.read(buf)) > 0) bos.write(buf, 0, n);
        }
        byte[] zipBytes = bos.toByteArray();
        if (!isBootAnimationZip(zipBytes)) {
            throw new Exception("不是合法的 bootanimation.zip（根目录缺少 desc.txt）");
        }
        File dir = new File(ctx.getFilesDir(), "staging");
        if (!dir.exists() && !dir.mkdirs()) throw new Exception("创建临时目录失败");
        File f = new File(dir, "bootanimation.zip");
        try (FileOutputStream fos = new FileOutputStream(f)) {
            fos.write(zipBytes);
            fos.flush();
        }
        return f.getAbsolutePath();
    }

    /**
     * 生成安装命令：srcPath 是 App 私有临时zip路径。
     * 覆盖 /system/media（Magisk system/ 映射），并用 post-fs-data.sh bind mount
     * 覆盖 /factory/atv/media、/oem/media、/skyworth/media（按 profile 决定）。
     */
    public static String buildInstallCommand(String srcPath, DeviceProfile profile) {
        StringBuilder sb = new StringBuilder();
        sb.append("set -e\n");
        String mod = MOD_DIR;
        sb.append("MOD=").append(mod).append("\n");
        sb.append("rm -rf \"$MOD\"\n");
        sb.append("mkdir -p \"$MOD/system/media\" \"$MOD/system/product/media\"\n");

        // module.prop（heredoc 保留多行）
        sb.append("cat > \"$MOD/module.prop\" <<'MPEOF'\n").append(MODULE_PROP).append("MPEOF\n");

        // 主 zip：/system/media 和 /system/product/media（后者映射 /product/media）
        sb.append("cp -f ").append(shellQuote(srcPath)).append(" \"$MOD/system/media/bootanimation.zip\"\n");
        sb.append("cp -f \"$MOD/system/media/bootanimation.zip\" \"$MOD/system/product/media/bootanimation.zip\"\n");
        sb.append("chmod 644 \"$MOD/system/media/bootanimation.zip\" \"$MOD/system/product/media/bootanimation.zip\"\n");

        // post-fs-data.sh：把模块内 zip bind-mount 到独立分区路径
        sb.append("mkdir -p \"$MOD/post-fs-data.d\"\n");
        sb.append("cat > \"$MOD/post-fs-data.d/bindanim.sh\" <<'EOF'\n");
        sb.append("#!/system/bin/sh\n");
        sb.append("ZIP=\"").append(mod).append("/system/media/bootanimation.zip\"\n");
        sb.append("mount_anim() { TARGET=\"$1\"; mkdir -p \"$TARGET\" 2>/dev/null; ");
        sb.append("[ -f \"$TARGET/bootanimation.zip\" ] && mount -o bind \"$ZIP\" \"$TARGET/bootanimation.zip\" 2>/dev/null; }\n");
        // 通用：/factory/atv/media
        sb.append("mount_anim /factory/atv/media\n");
        // 9H01J：/oem/media
        if (profile.is9H01J()) sb.append("mount_anim /oem/media\n");
        // 动态logo路径
        sb.append("mount_anim /skyworth/media\n");
        sb.append("EOF\n");
        sb.append("chmod 755 \"$MOD/post-fs-data.d/bindanim.sh\"\n");
        sb.append("sync\n");
        sb.append("echo MODULE_INSTALLED\n");
        return sb.toString();
    }

    public static String buildUninstallCommand() {
        return "rm -rf " + MOD_DIR + " && echo MODULE_REMOVED";
    }

    public static String buildCheckCommand() {
        return "ls -l " + MOD_DIR + "/system/media/bootanimation.zip 2>/dev/null || echo NO_MODULE";
    }

    private static boolean isBootAnimationZip(byte[] data) {
        try (ZipInputStream zis = new ZipInputStream(new ByteArrayInputStream(data))) {
            ZipEntry e;
            while ((e = zis.getNextEntry()) != null) {
                String name = e.getName();
                if ("desc.txt".equals(name) || name.endsWith("/desc.txt")) return true;
            }
        } catch (Exception ignored) {
        }
        return false;
    }

    /** 单引号包裹并把内部单引号转义为 '\'' ，避免路径/内容注入。 */
    private static String shellQuote(String s) {
        return "'" + s.replace("'", "'\\''") + "'";
    }
}

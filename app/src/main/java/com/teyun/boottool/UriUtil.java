package com.teyun.boottool;

import android.content.Context;
import android.net.Uri;

import java.io.File;
import java.io.FileInputStream;
import java.io.InputStream;

/**
 * 统一 Uri 读取：兼容自建文件浏览器的 file:// 与系统选择器的 content://。
 *
 * 关键点：TV 上普通 App 进程读 /storage/emulated/0、U盘 会被 SELinux 拒绝(EACCES)，
 * 即使文件浏览器用 root ls 列出了文件。所以 file:// 必须先经 root 复制
 * 到 App 私有目录(普通进程可读)，再读副本。
 */
public final class UriUtil {

    private UriUtil() {}

    public static InputStream open(Context ctx, Uri uri) throws Exception {
        if (uri == null) throw new Exception("Uri 为空");
        if ("file".equalsIgnoreCase(uri.getScheme())) {
            String path = uri.getPath();
            if (path == null) throw new Exception("文件路径为空: " + uri);

            // 先尝试普通读取（App 私有目录、已授权目录可直接读）
            try {
                return new FileInputStream(path);
            } catch (Exception directFail) {
                // 被 SELinux 拒绝 -> 走 root 复制到私有目录再读
                return openViaRoot(ctx, path, directFail);
            }
        }
        InputStream is = ctx.getContentResolver().openInputStream(uri);
        if (is == null) throw new Exception("无法打开: " + uri);
        return is;
    }

    /** 用 root 把文件复制到 App 私有 staging 目录，返回该副本的输入流。 */
    private static InputStream openViaRoot(Context ctx, String src, Exception cause) throws Exception {
        File staging = new File(ctx.getFilesDir(), "staging");
        if (!staging.exists() && !staging.mkdirs()) {
            throw new Exception("创建临时目录失败", cause);
        }
        File dst = new File(staging, "import_" + System.currentTimeMillis());
        PrivilegeManager priv = new PrivilegeManager(ctx);   // 复用全局授权状态
        if (!priv.isRoot()) {
            throw new Exception("无 root 权限，且无法直接读取: " + src + " (" + cause.getMessage() + ")");
        }
        String cmd = "cp -f '" + q(src) + "' '" + q(dst.getAbsolutePath()) + "' && "
                + "chmod 644 '" + q(dst.getAbsolutePath()) + "' && echo COPIED";
        PrivilegeManager.ExecResult r = priv.exec(cmd);
        if (!r.success || !r.output.contains("COPIED") || !dst.exists()) {
            throw new Exception("root 复制失败: " + src + " / " + r.output);
        }
        return new FileInputStream(dst);
    }

    /** shell 单引号转义，防路径含特殊字符。 */
    private static String q(String s) {
        return s.replace("'", "'\\''");
    }
}

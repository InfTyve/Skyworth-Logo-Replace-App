package com.teyun.boottool;

import android.content.Context;
import android.net.Uri;

import java.io.FileInputStream;
import java.io.InputStream;

/** 统一 Uri 读取：兼容自建文件浏览器的 file:// 与系统选择器的 content://。 */
public final class UriUtil {

    private UriUtil() {}

    public static InputStream open(Context ctx, Uri uri) throws Exception {
        if (uri == null) throw new Exception("Uri 为空");
        if ("file".equalsIgnoreCase(uri.getScheme())) {
            String path = uri.getPath();
            if (path == null) throw new Exception("文件路径为空: " + uri);
            return new FileInputStream(path);
        }
        InputStream is = ctx.getContentResolver().openInputStream(uri);
        if (is == null) throw new Exception("无法打开: " + uri);
        return is;
    }
}

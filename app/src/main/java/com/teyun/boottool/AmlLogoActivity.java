package com.teyun.boottool;

import android.Manifest;
import android.app.Activity;
import android.content.Intent;
import android.content.pm.PackageManager;
import android.database.Cursor;
import android.graphics.Bitmap;
import android.graphics.BitmapFactory;
import android.net.Uri;
import android.os.Build;
import android.os.Bundle;
import android.os.Environment;
import android.provider.OpenableColumns;
import android.provider.Settings;
import android.text.method.ScrollingMovementMethod;
import android.widget.ArrayAdapter;
import android.widget.ImageView;
import android.widget.ListView;
import android.widget.Switch;
import android.widget.TextView;
import android.widget.Toast;

import java.io.ByteArrayOutputStream;
import java.io.File;
import java.io.FileInputStream;
import java.io.FileOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.text.SimpleDateFormat;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Date;
import java.util.List;
import java.util.Locale;

/**
 * Amlogic logo.img 解包/打包界面。
 *
 * 导入镜像时自动清空 /sdcard/LogoTool/Amg/ 并把解出的 BMP 放进去；
 * 用户直接用文件管理器替换该目录中的图片，回到本页点「打包」即可生成新镜像。
 */
public class AmlLogoActivity extends Activity {

    private static final int REQ_PICK = 4001;
    private static final int REQ_SAVE = 4002;
    private static final int REQ_PICK_SYSTEM = 4003;
    private static final int REQ_STORAGE_PERM = 4004;

    /** 对外暴露的解包/替换目录。 */
    public static final String EXTRACT_DIR = "/sdcard/LogoTool/Amg";

    private TextView tvInfo, tvLog, tvMeta;
    private Switch swSystemPicker;
    private ImageView ivPreview;
    private ListView lvEntries;
    private ArrayAdapter<String> adapter;
    private final List<String> labels = new ArrayList<>();

    private File sourceCache;   // 私有目录缓存导入的原镜像（含表项元数据）
    private File packedCache;   // 私有目录缓存打包结果
    private String sourceName = "logo.img";
    private AmlLogo.Image current;
    private int selected;       // 列表当前选中项，重新渲染时保持
    private byte[] pendingSave;
    private Runnable pendingAfterStorage; // 获得存储权限后自动继续的操作
    private final SimpleDateFormat sdf = new SimpleDateFormat("HH:mm:ss", Locale.getDefault());

    @Override
    protected void onCreate(Bundle savedInstanceState) {
        super.onCreate(savedInstanceState);
        boolean useMd3 = getResources().getBoolean(R.bool.md3);
        if (useMd3) {
            setContentView(R.layout.activity_aml_logo_material);
        } else {
            setContentView(R.layout.activity_aml_logo);
        }

        sourceCache = new File(getFilesDir(), "aml_source.img");
        packedCache = new File(getFilesDir(), "aml_packed.img");

        swSystemPicker = findViewById(R.id.swAmlSystemPicker);
        swSystemPicker.setChecked(getPreferences(MODE_PRIVATE).getBoolean("use_system_picker", false));
        swSystemPicker.setOnCheckedChangeListener((b, checked) ->
                getPreferences(MODE_PRIVATE).edit().putBoolean("use_system_picker", checked).apply());

        tvInfo = findViewById(R.id.tvAmlInfo);
        tvLog = findViewById(R.id.tvAmlLog);
        tvMeta = findViewById(R.id.tvAmlMeta);
        tvLog.setMovementMethod(new ScrollingMovementMethod());
        ivPreview = findViewById(R.id.ivAmlPreview);
        lvEntries = findViewById(R.id.lvAmlEntries);

        adapter = new ArrayAdapter<>(this, android.R.layout.simple_list_item_1, labels);
        lvEntries.setAdapter(adapter);
        lvEntries.setOnItemClickListener((parent, view, position, id) -> selectEntry(position));

        findViewById(R.id.btnAmlPick).setOnClickListener(v -> pickImage());
        findViewById(R.id.btnAmlPack).setOnClickListener(v -> packDir());
        findViewById(R.id.btnAmlSave).setOnClickListener(v -> savePacked());
        findViewById(R.id.btnAmlBack).setOnClickListener(v -> finish());

        updateInfo();
        log(getString(R.string.aml_log_welcome));
        ensureStorageAccess(null);
    }

    @Override
    protected void onResume() {
        super.onResume();
        // 从系统「所有文件访问」设置页返回时，部分 ROM 不回传结果，在此补判
        if (pendingAfterStorage != null && (hasRoot() || hasStorageAccess())) {
            onStorageResult(true);
        }
        // 目录里的图片可能刚被文件管理器替换，回到本页时按磁盘内容刷新预览
        if (current != null) selectEntry(selected);
    }

    @Override
    public void onRequestPermissionsResult(int req, String[] permissions, int[] grantResults) {
        super.onRequestPermissionsResult(req, permissions, grantResults);
        if (req == REQ_STORAGE_PERM) {
            onStorageResult(grantResults.length > 0 && grantResults[0] == PackageManager.PERMISSION_GRANTED);
        }
    }

    /** 无 root 时尝试申请内部存储权限；Android 11+ 走「所有文件访问」，低版本走运行时权限。 */
    private boolean ensureStorageAccess(Runnable action) {
        if (hasRoot() || hasStorageAccess()) return true;
        pendingAfterStorage = action;
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
            try {
                Intent i = new Intent(Settings.ACTION_MANAGE_APP_ALL_FILES_ACCESS_PERMISSION);
                i.setData(Uri.parse("package:" + getPackageName()));
                startActivity(i);
                log(getString(R.string.aml_log_storage_request_android11));
            } catch (Exception e) {
                try {
                    startActivity(new Intent(Settings.ACTION_MANAGE_ALL_FILES_ACCESS_PERMISSION));
                    log(getString(R.string.aml_log_storage_request_android11));
                } catch (Exception e2) {
                    pendingAfterStorage = null;
                    log(getString(R.string.aml_log_storage_failed, e2.getMessage()));
                }
            }
        } else {
            requestPermissions(new String[]{
                    Manifest.permission.WRITE_EXTERNAL_STORAGE,
                    Manifest.permission.READ_EXTERNAL_STORAGE
            }, REQ_STORAGE_PERM);
            log(getString(R.string.aml_log_storage_request_legacy));
        }
        return false;
    }

    private boolean hasRoot() {
        return new PrivilegeManager(this).isRoot();
    }

    private boolean hasStorageAccess() {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
            return Environment.isExternalStorageManager();
        }
        return checkSelfPermission(Manifest.permission.WRITE_EXTERNAL_STORAGE)
                == PackageManager.PERMISSION_GRANTED;
    }

    private void onStorageResult(boolean granted) {
        Runnable action = pendingAfterStorage;
        pendingAfterStorage = null;
        if (granted) {
            log(getString(R.string.aml_log_storage_granted));
            if (action != null) action.run();
        } else {
            log(getString(R.string.aml_log_storage_denied));
        }
    }

    private void pickImage() {
        if (!ensureStorageAccess(this::pickImage)) return;
        try {
            if (swSystemPicker.isChecked()) {
                Intent i = new Intent(Intent.ACTION_OPEN_DOCUMENT);
                i.addCategory(Intent.CATEGORY_OPENABLE);
                i.setType("*/*");
                startActivityForResult(i, REQ_PICK_SYSTEM);
            } else {
                Intent i = new Intent(this, FilePickerActivity.class);
                i.putExtra(FilePickerActivity.EXTRA_EXT, new String[]{".img", ".bin"});
                startActivityForResult(i, REQ_PICK);
            }
        } catch (Exception e) {
            log(getString(R.string.aml_log_open_failed, e.getMessage()));
            toast(getString(R.string.aml_toast_failed));
        }
    }

    @Override
    protected void onActivityResult(int req, int res, Intent data) {
        super.onActivityResult(req, res, data);
        if (res != RESULT_OK || data == null) return;
        if (req == REQ_PICK) {
            Uri uri = null;
            String name = null;
            String path = data.getStringExtra(FilePickerActivity.EXTRA_RESULT_PATH);
            if (path != null && !path.isEmpty()) {
                uri = Uri.fromFile(new File(path));
                name = new File(path).getName();
            } else if (data.getData() != null) {
                uri = data.getData();
                name = displayName(uri);
            }
            if (uri != null) importLogo(uri, name);
        } else if (req == REQ_PICK_SYSTEM) {
            Uri uri = data.getData();
            if (uri == null) return;
            importLogo(uri, displayName(uri));
        } else if (req == REQ_SAVE) {
            Uri uri = data.getData();
            final byte[] bytes = pendingSave;
            pendingSave = null;
            if (uri != null && bytes != null) writeToUri(uri, bytes);
        }
    }

    private void importLogo(final Uri uri, final String name) {
        log(getString(R.string.aml_log_parsing, name));
        new Thread(() -> {
            try {
                byte[] bytes = readAll(uri);
                final AmlLogo.Image parsed = AmlLogo.parse(bytes);
                File dir = new File(EXTRACT_DIR);
                log(getString(R.string.aml_log_extracting, dir.getAbsolutePath()));
                clearAndPrepareDir(dir);

                for (AmlLogo.Entry e : parsed.entries) {
                    writeFileSafely(new File(dir, e.fileName), e.decoded);
                }
                // 原镜像保存在 App 私有目录，供后续打包复用表项元数据
                writeFileSafely(sourceCache, bytes);
                if (packedCache.exists() && !packedCache.delete()) {
                    log(getString(R.string.aml_log_save_failed, "无法清理旧打包缓存"));
                }
                runOnUiThread(() -> onImported(parsed, name));
            } catch (Exception e) {
                log(getString(R.string.aml_log_open_failed, e.getMessage()));
                toast(getString(R.string.aml_toast_failed));
            }
        }, "aml-import").start();
    }

    private void onImported(AmlLogo.Image parsed, String name) {
        sourceName = name;
        selected = 0;
        showImage(parsed);
        log(getString(R.string.aml_log_extracted, parsed.entries.size(), EXTRACT_DIR));
    }

    /** 按给定镜像重新渲染资源列表与预览，导入后与打包后共用。 */
    private void showImage(AmlLogo.Image img) {
        current = img;
        labels.clear();
        for (AmlLogo.Entry e : img.entries) {
            String comp = e.compressed ? "gzip" : "raw";
            String size = e.width > 0 ? e.width + "x" + e.height + " " + e.bpp + "bpp" : "非 BMP";
            labels.add(String.format(Locale.US, "%02d %s  %s  %s  %s",
                    e.index, e.name, size, comp, fmtBytes(e.dataLen)));
        }
        adapter.notifyDataSetChanged();
        updateInfo();
        if (!img.entries.isEmpty()) selectEntry(selected);
    }

    private void selectEntry(int position) {
        if (current == null || position < 0 || position >= current.entries.size()) return;
        selected = position;
        final AmlLogo.Image img = current;
        final AmlLogo.Entry e = img.entries.get(position);
        showMeta(e, null);
        ivPreview.setImageBitmap(null);
        new Thread(() -> {
            byte[] bmp = e.decoded;
            int[] spec = null;
            File file = findImageFile(new File(EXTRACT_DIR), e);
            if (file != null) {
                try {
                    byte[] disk = loadAsBmp(file, e, true);
                    if (!Arrays.equals(disk, bmp)) {
                        bmp = disk;
                        spec = bmpSpec(disk);
                    }
                } catch (Exception ignored) {
                    // 读不了就继续显示镜像里的原图
                }
            }
            final Bitmap preview = decodePreview(bmp);
            final int[] replacedSpec = spec;
            runOnUiThread(() -> {
                if (current != img || selected != position) return;
                if (replacedSpec != null) showMeta(e, replacedSpec);
                ivPreview.setImageBitmap(preview);
            });
        }, "aml-preview").start();
    }

    private void showMeta(AmlLogo.Entry e, int[] replacedSpec) {
        String comp = e.compressed ? "gzip" : "raw";
        String size = e.width > 0 ? e.width + "x" + e.height + " " + e.bpp + "bpp" : "非 BMP";
        String meta = getString(R.string.aml_meta_format, e.name, size, comp, e.fileName);
        if (replacedSpec != null) {
            meta += String.format(Locale.US, " · 已替换 %dx%d %dbpp",
                    replacedSpec[0], replacedSpec[1], replacedSpec[2]);
        }
        tvMeta.setText(meta);
    }

    /** 从 BMP 头取 {宽, 高, 位深}；非 BMP 返回 null。 */
    private static int[] bmpSpec(byte[] bmp) {
        if (bmp == null || bmp.length < 54 || bmp[0] != 'B' || bmp[1] != 'M') return null;
        int w = (bmp[18] & 0xFF) | ((bmp[19] & 0xFF) << 8)
                | ((bmp[20] & 0xFF) << 16) | ((bmp[21] & 0xFF) << 24);
        int h = (bmp[22] & 0xFF) | ((bmp[23] & 0xFF) << 8)
                | ((bmp[24] & 0xFF) << 16) | ((bmp[25] & 0xFF) << 24);
        int bpp = (bmp[28] & 0xFF) | ((bmp[29] & 0xFF) << 8);
        if (w <= 0 || h == 0) return null;
        return new int[]{w, Math.abs(h), bpp};
    }

    private Bitmap decodePreview(byte[] bmpBytes) {
        if (bmpBytes == null || bmpBytes.length < 54) return null;
        BitmapFactory.Options opt = new BitmapFactory.Options();
        int w = ((bmpBytes[18] & 0xFF) | ((bmpBytes[19] & 0xFF) << 8)
                | ((bmpBytes[20] & 0xFF) << 16) | ((bmpBytes[21] & 0xFF) << 24));
        opt.inSampleSize = w > 1280 ? 2 : 1;
        return BitmapFactory.decodeByteArray(bmpBytes, 0, bmpBytes.length, opt);
    }

    /** 读取 /sdcard/LogoTool/Amg 中对应的图片并重新打包。 */
    private void packDir() {
        if (!ensureStorageAccess(this::packDir)) return;
        if (!sourceCache.exists()) {
            log(getString(R.string.aml_log_need_import));
            toast(getString(R.string.aml_toast_failed));
            return;
        }
        log(getString(R.string.aml_log_packing));
        new Thread(() -> {
            try {
                AmlLogo.Image base = AmlLogo.parse(readPrivate(sourceCache));
                File dir = new File(EXTRACT_DIR);
                byte[][] decodedList = new byte[base.entries.size()][];
                for (AmlLogo.Entry e : base.entries) {
                    File img = findImageFile(dir, e);
                    if (img != null) {
                        decodedList[e.index] = loadAsBmp(img, e);
                    } else {
                        decodedList[e.index] = null; // 沿用原图
                        log("  " + e.fileName + " 未找到，沿用原图");
                    }
                }
                byte[] packed = AmlLogo.pack(base, decodedList);
                writeFileSafely(packedCache, packed);
                final AmlLogo.Image packedImage = AmlLogo.parse(packed);
                for (int i = 0; i < base.entries.size(); i++) {
                    AmlLogo.Entry e = base.entries.get(i);
                    if (decodedList[i] != null && !Arrays.equals(decodedList[i], e.decoded)) {
                        log("  " + e.fileName + " 已替换为 " + AmlLogo.describeBmp(decodedList[i]));
                    }
                }
                runOnUiThread(() -> {
                    showImage(packedImage);
                    log(getString(R.string.aml_log_packed));
                    toast(getString(R.string.aml_toast_ok));
                });
            } catch (Exception e) {
                log(getString(R.string.aml_log_pack_failed, e.getMessage()));
                toast(getString(R.string.aml_toast_failed));
            }
        }, "aml-pack").start();
    }

    /** 按「序号_」前缀匹配目录中的图片；若有多个（如同时存在 bmp 与新放入的 png），取最新修改的。 */
    private File findImageFile(File dir, AmlLogo.Entry e) {
        File[] files = dir.listFiles();
        if (files == null) return null;
        String prefix = String.format(Locale.US, "%02d_", e.index);
        String[] exts = {".bmp", ".png", ".jpg", ".jpeg", ".webp"};
        File best = null;
        for (File f : files) {
            if (!f.isFile() || !f.getName().startsWith(prefix)) continue;
            String lower = f.getName().toLowerCase(Locale.US);
            boolean ok = false;
            for (String ext : exts) {
                if (lower.endsWith(ext)) { ok = true; break; }
            }
            if (ok && (best == null || f.lastModified() >= best.lastModified())) best = f;
        }
        return best;
    }

    /** 读取替换图片：BMP 原样使用；PNG/JPG 等转为与原资源一致的 BMP 规格。 */
    private byte[] loadAsBmp(File file, AmlLogo.Entry e) throws IOException {
        return loadAsBmp(file, e, false);
    }

    private byte[] loadAsBmp(File file, AmlLogo.Entry e, boolean quiet) throws IOException {
        byte[] raw = readFileSafely(file);
        if (raw.length >= 54 && raw[0] == 'B' && raw[1] == 'M') return raw;
        Bitmap src = BitmapFactory.decodeByteArray(raw, 0, raw.length);
        if (src == null) throw new IOException("无法解码图片：" + file.getName());
        int w = e.width > 0 ? e.width : src.getWidth();
        int h = e.height > 0 ? e.height : src.getHeight();
        Bitmap scaled = (src.getWidth() == w && src.getHeight() == h)
                ? src : Bitmap.createScaledBitmap(src, w, h, true);
        byte[] bmp = encodeBmp(scaled, e.bpp == 32 ? 32 : 24);
        if (scaled != src) scaled.recycle();
        src.recycle();
        if (!quiet) {
            log("  " + file.getName() + " 已转换为 " + w + "x" + h + " " + (e.bpp == 32 ? 32 : 24) + "bpp BMP");
        }
        return bmp;
    }

    /** 生成 24/32bpp 未压缩 bottom-up BMP（54 字节文件头 + DIB 头）。 */
    private static byte[] encodeBmp(Bitmap bmp, int bpp) {
        int w = bmp.getWidth(), h = bmp.getHeight();
        int bytesPerPixel = bpp / 8;
        int stride = ((w * bytesPerPixel + 3) / 4) * 4;
        int pixelBytes = stride * h;
        byte[] out = new byte[54 + pixelBytes];
        out[0] = 'B';
        out[1] = 'M';
        putU32(out, 2, out.length);
        putU32(out, 10, 54);
        putU32(out, 14, 40);
        putU32(out, 18, w);
        putU32(out, 22, h);
        putU16(out, 26, 1);
        putU16(out, 28, bpp);
        putU32(out, 34, pixelBytes);
        int[] px = new int[w * h];
        bmp.getPixels(px, 0, w, 0, 0, w, h);
        for (int y = 0; y < h; y++) {
            int dst = 54 + (h - 1 - y) * stride;
            int src = y * w;
            for (int x = 0; x < w; x++) {
                int c = px[src + x];
                out[dst] = (byte) (c & 0xFF);
                out[dst + 1] = (byte) ((c >>> 8) & 0xFF);
                out[dst + 2] = (byte) ((c >>> 16) & 0xFF);
                if (bpp == 32) out[dst + 3] = (byte) ((c >>> 24) & 0xFF);
                dst += bytesPerPixel;
            }
        }
        return out;
    }

    private void savePacked() {
        if (!ensureStorageAccess(this::savePacked)) return;
        if (!packedCache.exists()) {
            log(getString(R.string.aml_log_need_pack));
            toast(getString(R.string.aml_toast_failed));
            return;
        }
        final byte[] bytes;
        try {
            bytes = readPrivate(packedCache);
        } catch (Exception e) {
            log(getString(R.string.aml_log_save_failed, e.getMessage()));
            return;
        }
        String title = stripExt(sourceName) + "_new.img";
        try {
            pendingSave = bytes;
            Intent i = new Intent(Intent.ACTION_CREATE_DOCUMENT);
            i.addCategory(Intent.CATEGORY_OPENABLE);
            i.setType("application/octet-stream");
            i.putExtra(Intent.EXTRA_TITLE, title);
            startActivityForResult(i, REQ_SAVE);
        } catch (Exception e) {
            pendingSave = null;
            // 系统选择器不可用 -> 直接保存到 /sdcard/LogoTool/aml_new.img
            File fallback = new File("/sdcard/LogoTool/aml_new.img");
            try {
                writeFileSafely(fallback, bytes);
                log(getString(R.string.aml_log_saved, fallback.getAbsolutePath()));
                toast(getString(R.string.aml_toast_ok));
            } catch (Exception ex) {
                log(getString(R.string.aml_log_save_failed, ex.getMessage()));
                toast(getString(R.string.aml_toast_failed));
            }
        }
    }

    private void writeToUri(final Uri uri, final byte[] bytes) {
        new Thread(() -> {
            try (OutputStream os = getContentResolver().openOutputStream(uri)) {
                if (os == null) throw new IOException("无法打开输出流");
                os.write(bytes);
                os.flush();
                log(getString(R.string.aml_log_saved, displayName(uri)));
                toast(getString(R.string.aml_toast_ok));
            } catch (Exception e) {
                log(getString(R.string.aml_log_save_failed, e.getMessage()));
                toast(getString(R.string.aml_toast_failed));
            }
        }, "aml-save").start();
    }

    /** 清空解包目录并重建，保证导入新镜像时不残留旧图片。 */
    private void clearAndPrepareDir(File dir) throws IOException {
        try {
            if (dir.exists()) {
                File[] children = dir.listFiles();
                if (children != null) {
                    for (File f : children) {
                        if (!deleteRecursively(f)) {
                            throw new IOException("无法删除旧文件：" + f.getAbsolutePath());
                        }
                    }
                }
            }
            if (!dir.exists() && !dir.mkdirs()) {
                throw new IOException("无法创建目录：" + dir.getAbsolutePath());
            }
        } catch (Exception normalFail) {
            PrivilegeManager priv = new PrivilegeManager(this);
            String p = q(dir.getAbsolutePath());
            PrivilegeManager.ExecResult r = priv.exec(
                    "rm -rf '" + p + "' && mkdir -p '" + p + "' && chmod 777 '" + p + "'");
            if (!r.success) {
                throw new IOException("清空目录失败：" + normalFail.getMessage() + " / " + r.output, normalFail);
            }
        }
    }

    private static boolean deleteRecursively(File f) {
        if (f.isDirectory()) {
            File[] children = f.listFiles();
            if (children != null) {
                for (File c : children) {
                    if (!deleteRecursively(c)) return false;
                }
            }
        }
        return !f.exists() || f.delete();
    }

    /** 写文件：普通方式优先，被 SELinux 拒绝时用已有 root 通道复制。 */
    private void writeFileSafely(File dst, byte[] data) throws IOException {
        try {
            File parent = dst.getParentFile();
            if (parent != null && !parent.exists() && !parent.mkdirs()) {
                throw new IOException("无法创建目录：" + parent);
            }
            try (FileOutputStream fos = new FileOutputStream(dst)) {
                fos.write(data);
                fos.flush();
            }
            return;
        } catch (Exception normalFail) {
            File staging = new File(getFilesDir(), "aml_staging");
            if (!staging.exists() && !staging.mkdirs()) {
                throw new IOException("创建临时目录失败", normalFail);
            }
            File tmp = new File(staging, "out_" + System.nanoTime());
            try (FileOutputStream fos = new FileOutputStream(tmp)) {
                fos.write(data);
            }
            PrivilegeManager priv = new PrivilegeManager(this);
            PrivilegeManager.ExecResult r = priv.exec(
                    "cp -f '" + q(tmp.getAbsolutePath()) + "' '" + q(dst.getAbsolutePath())
                            + "' && chmod 644 '" + q(dst.getAbsolutePath()) + "'");
            if (!r.success) {
                throw new IOException("写入失败：" + dst.getAbsolutePath() + " / " + r.output, normalFail);
            }
        }
    }

    /** 读目录中的图片：复用 UriUtil（file:// 被 SELinux 拒绝时自动走 root 复制）。 */
    private byte[] readFileSafely(File file) throws IOException {
        try (InputStream in = UriUtil.open(this, Uri.fromFile(file))) {
            return readAll(in);
        } catch (IOException e) {
            throw e;
        } catch (Exception e) {
            throw new IOException(e.getMessage(), e);
        }
    }

    private byte[] readPrivate(File file) throws IOException {
        try (InputStream in = new FileInputStream(file)) {
            return readAll(in);
        }
    }

    private byte[] readAll(Uri uri) throws Exception {
        try (InputStream in = UriUtil.open(this, uri)) {
            return readAll(in);
        }
    }

    private static byte[] readAll(InputStream in) throws IOException {
        ByteArrayOutputStream bos = new ByteArrayOutputStream();
        byte[] buf = new byte[64 * 1024];
        int n;
        while ((n = in.read(buf)) > 0) bos.write(buf, 0, n);
        return bos.toByteArray();
    }

    private void updateInfo() {
        if (current == null) {
            tvInfo.setText(R.string.aml_info_empty);
            return;
        }
        tvInfo.setText(getString(R.string.aml_info_format, sourceName, current.count,
                fmtBytes(current.imageSize), current.totalLen));
    }

    private String displayName(Uri uri) {
        try (Cursor c = getContentResolver().query(uri,
                new String[]{OpenableColumns.DISPLAY_NAME}, null, null, null)) {
            if (c != null && c.moveToFirst()) {
                int idx = c.getColumnIndex(OpenableColumns.DISPLAY_NAME);
                if (idx >= 0) {
                    String n = c.getString(idx);
                    if (n != null && !n.isEmpty()) return n;
                }
            }
        } catch (Exception ignored) {
        }
        String seg = uri.getLastPathSegment();
        return seg != null && !seg.isEmpty() ? seg : "logo.img";
    }

    private static String stripExt(String name) {
        int i = name.lastIndexOf('.');
        return i > 0 ? name.substring(0, i) : name;
    }

    private static String fmtBytes(long n) {
        if (n < 1024) return n + " B";
        if (n < 1024 * 1024) return String.format(Locale.US, "%.1f KB", n / 1024.0);
        return String.format(Locale.US, "%.2f MB", n / 1048576.0);
    }

    private static String q(String s) {
        return s.replace("'", "'\\''");
    }

    private static void putU16(byte[] b, int off, int v) {
        b[off] = (byte) (v & 0xFF);
        b[off + 1] = (byte) ((v >>> 8) & 0xFF);
    }

    private static void putU32(byte[] b, int off, int v) {
        b[off] = (byte) (v & 0xFF);
        b[off + 1] = (byte) ((v >>> 8) & 0xFF);
        b[off + 2] = (byte) ((v >>> 16) & 0xFF);
        b[off + 3] = (byte) ((v >>> 24) & 0xFF);
    }

    private void toast(final String msg) {
        runOnUiThread(() -> Toast.makeText(this, msg, Toast.LENGTH_LONG).show());
    }

    private void log(final String msg) {
        final String line = "[" + sdf.format(new Date()) + "] " + msg + "\n";
        runOnUiThread(() -> tvLog.append(line));
    }
}

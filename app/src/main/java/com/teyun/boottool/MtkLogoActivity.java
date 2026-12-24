package com.teyun.boottool;

import android.app.Activity;
import android.content.Intent;
import android.database.Cursor;
import android.graphics.Bitmap;
import android.net.Uri;
import android.os.Bundle;
import android.provider.OpenableColumns;
import android.text.method.ScrollingMovementMethod;
import android.widget.Switch;
import android.widget.TextView;
import android.widget.Toast;

import java.io.ByteArrayOutputStream;
import java.io.File;
import java.io.FileOutputStream;
import java.io.InputStream;
import java.text.SimpleDateFormat;
import java.util.Date;
import java.util.Locale;

/** MTK Logo 解包：解析 logo.bin 块表，把图像块导出为 PNG。 */
public class MtkLogoActivity extends Activity {

    private static final int REQ_PICK = 3001;
    private static final int REQ_PICK_SYSTEM = 3002;

    private TextView tvPicked, tvLog;
    private Switch swSystemPicker;
    private Uri pickedUri;
    private String pickedName;
    private final SimpleDateFormat sdf = new SimpleDateFormat("HH:mm:ss", Locale.getDefault());

    @Override
    protected void onCreate(Bundle savedInstanceState) {
        super.onCreate(savedInstanceState);
        setContentView(R.layout.activity_mtk_logo);
        tvPicked = findViewById(R.id.tvMtkPicked);
        tvLog = findViewById(R.id.tvMtkLog);
        tvLog.setMovementMethod(new ScrollingMovementMethod());
        swSystemPicker = findViewById(R.id.swMtkSystemPicker);
        swSystemPicker.setChecked(getPreferences(MODE_PRIVATE).getBoolean("use_system_picker", false));
        swSystemPicker.setOnCheckedChangeListener((b, checked) ->
                getPreferences(MODE_PRIVATE).edit().putBoolean("use_system_picker", checked).apply());
        findViewById(R.id.btnMtkPick).setOnClickListener(v -> pick());
        findViewById(R.id.btnMtkUnpack).setOnClickListener(v -> unpack());
        findViewById(R.id.btnMtkBack).setOnClickListener(v -> finish());
        log(getString(R.string.mtk_log_hint));
    }

    private void pick() {
        try {
            if (swSystemPicker.isChecked()) {
                Intent i = new Intent(Intent.ACTION_OPEN_DOCUMENT);
                i.addCategory(Intent.CATEGORY_OPENABLE);
                i.setType("*/*");
                startActivityForResult(i, REQ_PICK_SYSTEM);
            } else {
                Intent i = new Intent(this, FilePickerActivity.class);
                i.putExtra(FilePickerActivity.EXTRA_EXT, new String[]{".bin", ".img", ".logo"});
                startActivityForResult(i, REQ_PICK);
            }
        } catch (Exception e) {
            log(getString(R.string.log_open_picker_failed, e.getMessage()));
        }
    }

    @Override
    protected void onActivityResult(int req, int res, Intent data) {
        super.onActivityResult(req, res, data);
        if (res != RESULT_OK || data == null) return;
        if (req == REQ_PICK) {
            String path = data.getStringExtra(FilePickerActivity.EXTRA_RESULT_PATH);
            if (path == null || path.isEmpty()) return;
            Uri uri = Uri.fromFile(new File(path));
            setPicked(uri, new File(path).getName(), path);
        } else if (req == REQ_PICK_SYSTEM) {
            Uri uri = data.getData();
            if (uri == null) return;
            setPicked(uri, displayName(uri), uri.toString());
        }
    }

    private void setPicked(Uri uri, String name, String logPath) {
        pickedUri = uri;
        pickedName = name;
        tvPicked.setText(getString(R.string.mtk_picked_format, name));
        log(getString(R.string.mtk_log_picked, logPath));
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
        return seg != null && !seg.isEmpty() ? seg : "logo.bin";
    }

    private void unpack() {
        if (pickedUri == null) {
            log(getString(R.string.mtk_log_pick_first));
            return;
        }
        final Uri uri = pickedUri;
        final String sourceName = pickedName;
        new Thread(() -> {
            try {
                byte[] data = readAll(uri);
                MtkLogo logo = MtkLogo.parse(data);
                String dirName = sourceName.replaceAll("[^A-Za-z0-9._-]", "_") + "_unpack";
                File outDir = new File(new File(getExternalFilesDir(null), "mtk_logo"), dirName);
                if (!outDir.exists() && !outDir.mkdirs()) {
                    throw new Exception("创建输出目录失败: " + outDir);
                }
                log(getString(R.string.mtk_log_summary, logo.tag,
                        logo.rawMode ? getString(R.string.mtk_mode_raw) : getString(R.string.mtk_mode_table),
                        logo.blocks.size(), logo.fileSize));
                for (String w : logo.warnings) log("  " + w);
                int images = 0;
                for (MtkLogo.Block b : logo.blocks) {
                    String base = String.format(Locale.US, "block_%02d", b.index);
                    if (b.isImage()) {
                        String name = base + "_" + b.width + "x" + b.height
                                + (b.depth == 4 ? "_bgra" : "_rgb565") + ".png";
                        File f = new File(outDir, name);
                        Bitmap bmp = b.toBitmap();
                        try (FileOutputStream fos = new FileOutputStream(f)) {
                            bmp.compress(Bitmap.CompressFormat.PNG, 100, fos);
                        }
                        bmp.recycle();
                        images++;
                        log(getString(R.string.mtk_block_image, b.index, b.width, b.height,
                                b.depth == 4 ? "BGRA8888" : "RGB565", b.compressedLen, b.raw.length, name));
                    } else {
                        byte[] out = b.raw != null ? b.raw : new byte[0];
                        File f = new File(outDir, base + ".bin");
                        try (FileOutputStream fos = new FileOutputStream(f)) {
                            fos.write(out);
                        }
                        log(getString(R.string.mtk_block_binary, b.index, out.length, f.getName()));
                    }
                }
                log(getString(R.string.mtk_log_done, images, outDir.getAbsolutePath()));
                toast(getString(R.string.mtk_toast_done, images));
            } catch (Exception e) {
                log(getString(R.string.mtk_log_failed, e.getMessage()));
                toast(getString(R.string.mtk_toast_failed));
            }
        }, "mtk-unpack").start();
    }

    private byte[] readAll(Uri uri) throws Exception {
        ByteArrayOutputStream bos = new ByteArrayOutputStream();
        try (InputStream in = UriUtil.open(this, uri)) {
            byte[] buf = new byte[64 * 1024];
            int n;
            while ((n = in.read(buf)) > 0) bos.write(buf, 0, n);
        }
        return bos.toByteArray();
    }

    private void toast(final String msg) {
        runOnUiThread(() -> Toast.makeText(this, msg, Toast.LENGTH_LONG).show());
    }

    private void log(final String msg) {
        final String line = "[" + sdf.format(new Date()) + "] " + msg + "\n";
        runOnUiThread(() -> tvLog.append(line));
    }
}

package com.teyun.boottool;

import android.app.Activity;
import android.content.Intent;
import android.graphics.Bitmap;
import android.net.Uri;
import android.os.Bundle;
import android.text.method.ScrollingMovementMethod;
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

    private TextView tvPicked, tvLog;
    private String pickedPath;
    private final SimpleDateFormat sdf = new SimpleDateFormat("HH:mm:ss", Locale.getDefault());

    @Override
    protected void onCreate(Bundle savedInstanceState) {
        super.onCreate(savedInstanceState);
        setContentView(R.layout.activity_mtk_logo);
        tvPicked = findViewById(R.id.tvMtkPicked);
        tvLog = findViewById(R.id.tvMtkLog);
        tvLog.setMovementMethod(new ScrollingMovementMethod());
        findViewById(R.id.btnMtkPick).setOnClickListener(v -> pick());
        findViewById(R.id.btnMtkUnpack).setOnClickListener(v -> unpack());
        findViewById(R.id.btnMtkBack).setOnClickListener(v -> finish());
        log(getString(R.string.mtk_log_hint));
    }

    private void pick() {
        Intent i = new Intent(this, FilePickerActivity.class);
        i.putExtra(FilePickerActivity.EXTRA_EXT, new String[]{".bin", ".img", ".logo"});
        try {
            startActivityForResult(i, REQ_PICK);
        } catch (Exception e) {
            log(getString(R.string.log_open_picker_failed, e.getMessage()));
        }
    }

    @Override
    protected void onActivityResult(int req, int res, Intent data) {
        super.onActivityResult(req, res, data);
        if (req != REQ_PICK || res != RESULT_OK || data == null) return;
        String path = data.getStringExtra(FilePickerActivity.EXTRA_RESULT_PATH);
        if (path == null || path.isEmpty()) return;
        pickedPath = path;
        tvPicked.setText(getString(R.string.mtk_picked_format, new File(path).getName()));
        log(getString(R.string.mtk_log_picked, path));
    }

    private void unpack() {
        if (pickedPath == null) {
            log(getString(R.string.mtk_log_pick_first));
            return;
        }
        final String path = pickedPath;
        new Thread(() -> {
            try {
                byte[] data = readAll(Uri.fromFile(new File(path)));
                MtkLogo logo = MtkLogo.parse(data);
                String dirName = new File(path).getName().replaceAll("[^A-Za-z0-9._-]", "_") + "_unpack";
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

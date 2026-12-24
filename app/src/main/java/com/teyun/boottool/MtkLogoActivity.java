package com.teyun.boottool;

import android.app.Activity;
import android.app.AlertDialog;
import android.content.Intent;
import android.database.Cursor;
import android.graphics.Bitmap;
import android.graphics.BitmapFactory;
import android.net.Uri;
import android.os.Bundle;
import android.provider.OpenableColumns;
import android.text.InputType;
import android.text.method.ScrollingMovementMethod;
import android.util.TypedValue;
import android.widget.ArrayAdapter;
import android.widget.Button;
import android.widget.EditText;
import android.widget.ImageView;
import android.widget.LinearLayout;
import android.widget.ListView;
import android.widget.Switch;
import android.widget.TextView;
import android.widget.Toast;

import java.io.ByteArrayOutputStream;
import java.io.File;
import java.io.InputStream;
import java.io.OutputStream;
import java.text.SimpleDateFormat;
import java.util.ArrayList;
import java.util.Date;
import java.util.List;
import java.util.Locale;

/** MTK Logo 工具：解析 logo.bin，预览/替换图像块、设置尺寸、导出 PNG、重新打包保存镜像。 */
public class MtkLogoActivity extends Activity {

    private static final int REQ_PICK = 3001;
    private static final int REQ_PICK_SYSTEM = 3002;
    private static final int REQ_PICK_IMAGE = 3003;
    private static final int REQ_SAVE_LOGO = 3004;
    private static final int REQ_SAVE_PNG = 3005;

    private TextView tvInfo, tvMeta, tvLog;
    private ImageView ivPreview;
    private ListView lvBlocks;
    private Switch swSystemPicker;
    private Button btnSave, btnExportPng, btnReplace, btnAssignSize;
    private ArrayAdapter<String> adapter;
    private final List<String> blockLabels = new ArrayList<>();

    private MtkLogo logo;
    private String fileName = "logo.bin";
    private int selected = -1;
    private int selectGen;
    private byte[] pendingSaveLogo;
    private Bitmap pendingPng;
    private final SimpleDateFormat sdf = new SimpleDateFormat("HH:mm:ss", Locale.getDefault());

    @Override
    protected void onCreate(Bundle savedInstanceState) {
        super.onCreate(savedInstanceState);
        boolean useMd3 = getResources().getBoolean(R.bool.md3);
        if (useMd3) {
            setContentView(R.layout.activity_mtk_logo_material);
        } else {
            setContentView(R.layout.activity_mtk_logo);
        }
        tvInfo = findViewById(R.id.tvMtkInfo);
        tvMeta = findViewById(R.id.tvMtkMeta);
        tvLog = findViewById(R.id.tvMtkLog);
        tvLog.setMovementMethod(new ScrollingMovementMethod());
        ivPreview = findViewById(R.id.ivMtkPreview);
        lvBlocks = findViewById(R.id.lvMtkBlocks);
        swSystemPicker = findViewById(R.id.swMtkSystemPicker);
        btnSave = findViewById(R.id.btnMtkSave);
        btnExportPng = findViewById(R.id.btnMtkExportPng);
        btnReplace = findViewById(R.id.btnMtkReplace);
        btnAssignSize = findViewById(R.id.btnMtkAssignSize);

        swSystemPicker.setChecked(getPreferences(MODE_PRIVATE).getBoolean("use_system_picker", false));
        swSystemPicker.setOnCheckedChangeListener((b, checked) ->
                getPreferences(MODE_PRIVATE).edit().putBoolean("use_system_picker", checked).apply());

        adapter = new ArrayAdapter<>(this, android.R.layout.simple_list_item_1, blockLabels);
        lvBlocks.setAdapter(adapter);
        lvBlocks.setOnItemClickListener((parent, view, position, id) -> selectBlock(position));

        findViewById(R.id.btnMtkPick).setOnClickListener(v -> pick());
        btnSave.setOnClickListener(v -> saveLogo());
        btnExportPng.setOnClickListener(v -> exportPng());
        btnReplace.setOnClickListener(v -> replaceImage());
        btnAssignSize.setOnClickListener(v -> assignSize());
        findViewById(R.id.btnMtkBack).setOnClickListener(v -> finish());

        updateInfo();
        updateActions();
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
        switch (req) {
            case REQ_PICK:
            case REQ_PICK_SYSTEM: {
                Uri uri = null;
                String name = null;
                if (req == REQ_PICK) {
                    String path = data.getStringExtra(FilePickerActivity.EXTRA_RESULT_PATH);
                    if (path == null || path.isEmpty()) return;
                    uri = Uri.fromFile(new File(path));
                    name = new File(path).getName();
                } else {
                    uri = data.getData();
                    if (uri == null) return;
                    name = displayName(uri);
                }
                openLogo(uri, name);
                break;
            }
            case REQ_PICK_IMAGE: {
                Uri uri = data.getData();
                if (uri == null) {
                    String path = data.getStringExtra(FilePickerActivity.EXTRA_RESULT_PATH);
                    if (path == null || path.isEmpty()) return;
                    uri = Uri.fromFile(new File(path));
                }
                replaceImageFrom(uri);
                break;
            }
            case REQ_SAVE_LOGO: {
                Uri uri = data.getData();
                final byte[] bytes = pendingSaveLogo;
                pendingSaveLogo = null;
                if (uri == null || bytes == null) return;
                new Thread(() -> {
                    try {
                        try (OutputStream os = getContentResolver().openOutputStream(uri)) {
                            if (os == null) throw new Exception("无法打开输出流");
                            os.write(bytes);
                            os.flush();
                        }
                        log(getString(R.string.mtk_log_logo_saved, displayName(uri), fmtBytes(bytes.length)));
                        toast(getString(R.string.mtk_toast_saved));
                    } catch (Exception e) {
                        log(getString(R.string.mtk_log_logo_failed, e.getMessage()));
                        toast(getString(R.string.mtk_toast_failed));
                    }
                }, "mtk-save-logo").start();
                break;
            }
            case REQ_SAVE_PNG: {
                Uri uri = data.getData();
                final Bitmap bmp = pendingPng;
                pendingPng = null;
                if (uri == null || bmp == null) return;
                new Thread(() -> {
                    try {
                        try (OutputStream os = getContentResolver().openOutputStream(uri)) {
                            if (os == null || !bmp.compress(Bitmap.CompressFormat.PNG, 100, os)) {
                                throw new Exception("写入 PNG 失败");
                            }
                            os.flush();
                        }
                        log(getString(R.string.mtk_log_png_saved, displayName(uri)));
                        toast(getString(R.string.mtk_toast_saved));
                    } catch (Exception e) {
                        log(getString(R.string.mtk_log_png_failed, e.getMessage()));
                        toast(getString(R.string.mtk_toast_failed));
                    }
                }, "mtk-save-png").start();
                break;
            }
        }
    }

    private void openLogo(final Uri uri, final String name) {
        log(getString(R.string.mtk_log_parse_start, name));
        new Thread(() -> {
            try {
                byte[] data = readAll(uri);
                final MtkLogo parsed = MtkLogo.parse(data);
                runOnUiThread(() -> onLogoLoaded(parsed, name));
            } catch (Exception e) {
                log(getString(R.string.mtk_log_open_failed, e.getMessage()));
                toast(getString(R.string.mtk_toast_failed));
            }
        }, "mtk-parse").start();
    }

    private void onLogoLoaded(MtkLogo parsed, String name) {
        logo = parsed;
        fileName = name;
        selected = -1;
        pendingSaveLogo = null;
        ivPreview.setImageDrawable(null);
        tvMeta.setText("");
        refreshList();
        updateInfo();
        int images = 0;
        for (MtkLogo.Block b : logo.blocks) if (b.isImage()) images++;
        String warn = logo.warnings.isEmpty() ? "" : "，" + logo.warnings.size() + " 条提示";
        log(getString(R.string.mtk_log_loaded, name, logo.blocks.size(), images, warn));
        for (String w : logo.warnings) log("  " + w);
        int first = firstImage();
        if (first >= 0) selectBlock(first);
        updateActions();
    }

    private void refreshList() {
        blockLabels.clear();
        if (logo != null) {
            for (MtkLogo.Block b : logo.blocks) blockLabels.add(blockLabel(b));
        }
        adapter.notifyDataSetChanged();
    }

    private String blockLabel(MtkLogo.Block b) {
        String idx = String.format(Locale.US, "%02d", b.index);
        if (b.isImage()) {
            String tag = b.modified ? getString(R.string.mtk_tag_modified)
                    : (b.pending ? getString(R.string.mtk_tag_auto) : "");
            return getString(R.string.mtk_block_image_format, idx, b.width, b.height, b.depth,
                    b.depth == 4 ? "BGRA8888" : "RGB565",
                    fmtBytes(b.compressed == null ? 0 : b.compressed.length), fmtBytes(b.raw.length), tag);
        }
        if (b.raw != null && b.raw.length > 0) {
            return getString(R.string.mtk_block_pending_format, idx, fmtBytes(b.raw.length));
        }
        return getString(R.string.mtk_block_binary_format, idx, fmtBytes(b.binaryBytes().length));
    }

    private void selectBlock(int index) {
        if (logo == null || index < 0 || index >= logo.blocks.size()) return;
        selected = index;
        final int gen = ++selectGen;
        final MtkLogo.Block b = logo.blocks.get(index);
        updateActions();
        ivPreview.setImageDrawable(null);
        if (b.isImage()) {
            tvMeta.setText(metaText(b));
            new Thread(() -> {
                final Bitmap bmp = b.toBitmap();
                runOnUiThread(() -> {
                    if (gen != selectGen) return;
                    ivPreview.setImageBitmap(bmp);
                });
            }, "mtk-preview").start();
        } else if (b.raw != null && b.raw.length > 0) {
            tvMeta.setText(getString(R.string.mtk_meta_pending_format, fmtBytes(b.raw.length)));
        } else {
            tvMeta.setText(getString(R.string.mtk_meta_binary_format, fmtBytes(b.binaryBytes().length)));
        }
    }

    private String metaText(MtkLogo.Block b) {
        String tag = b.modified ? getString(R.string.mtk_tag_modified)
                : (b.pending ? getString(R.string.mtk_tag_auto) : "");
        return getString(R.string.mtk_meta_image_format, b.width, b.height,
                b.depth == 4 ? "BGRA8888" : "RGB565",
                fmtBytes(b.compressed == null ? 0 : b.compressed.length),
                fmtBytes(b.raw.length), tag);
    }

    private void updateActions() {
        MtkLogo.Block b = selectedBlock();
        btnSave.setEnabled(logo != null);
        btnExportPng.setEnabled(b != null && b.isImage());
        btnReplace.setEnabled(b != null && b.isImage());
        btnAssignSize.setEnabled(hasPixelData(b));
    }

    private void updateInfo() {
        if (logo == null) {
            tvInfo.setText(R.string.mtk_info_empty);
            return;
        }
        int images = 0;
        for (MtkLogo.Block b : logo.blocks) if (b.isImage()) images++;
        tvInfo.setText(getString(R.string.mtk_info_format, fileName, logo.tag,
                logo.blocks.size(), images, fmtBytes(logo.fileSize),
                logo.rawMode ? getString(R.string.mtk_mode_raw) : getString(R.string.mtk_mode_table)));
    }

    private void replaceImage() {
        MtkLogo.Block b = selectedBlock();
        if (b == null) {
            log(getString(R.string.mtk_log_need_select));
            return;
        }
        if (!b.isImage()) {
            log(getString(R.string.mtk_log_need_image));
            return;
        }
        Intent i;
        if (swSystemPicker.isChecked()) {
            i = new Intent(Intent.ACTION_OPEN_DOCUMENT);
            i.addCategory(Intent.CATEGORY_OPENABLE);
            i.setType("image/*");
        } else {
            i = new Intent(this, FilePickerActivity.class);
            i.putExtra(FilePickerActivity.EXTRA_EXT, new String[]{".png", ".jpg", ".jpeg", ".webp", ".bmp"});
        }
        try {
            startActivityForResult(i, REQ_PICK_IMAGE);
        } catch (Exception e) {
            log(getString(R.string.log_open_picker_failed, e.getMessage()));
        }
    }

    private void replaceImageFrom(final Uri uri) {
        if (logo == null || selected < 0 || selected >= logo.blocks.size()) return;
        final int index = selected;
        final MtkLogo.Block b = logo.blocks.get(index);
        if (!b.isImage()) return;
        new Thread(() -> {
            try {
                Bitmap src;
                try (InputStream in = UriUtil.open(this, uri)) {
                    src = BitmapFactory.decodeStream(in);
                }
                if (src == null) throw new Exception("无法解码所选图片");
                int w = b.width, h = b.height;
                Bitmap scaled = (src.getWidth() == w && src.getHeight() == h)
                        ? src : Bitmap.createScaledBitmap(src, w, h, true);
                int[] px = new int[w * h];
                scaled.getPixels(px, 0, w, 0, 0, w, h);
                if (scaled != src) scaled.recycle();
                src.recycle();
                b.replacePixels(px);
                runOnUiThread(() -> {
                    refreshList();
                    if (selected == index) selectBlock(index);
                    log(getString(R.string.mtk_log_replaced, b.index));
                });
            } catch (Exception e) {
                log(getString(R.string.mtk_log_replace_failed, e.getMessage()));
            }
        }, "mtk-replace").start();
    }

    private void exportPng() {
        MtkLogo.Block b = selectedBlock();
        if (b == null) {
            log(getString(R.string.mtk_log_need_select));
            return;
        }
        if (!b.isImage()) {
            log(getString(R.string.mtk_log_need_image));
            return;
        }
        pendingPng = b.toBitmap();
        String title = String.format(Locale.US, "%s_block%02d_%dx%d.png",
                stripExt(fileName), b.index, b.width, b.height);
        Intent i = new Intent(Intent.ACTION_CREATE_DOCUMENT);
        i.addCategory(Intent.CATEGORY_OPENABLE);
        i.setType("image/png");
        i.putExtra(Intent.EXTRA_TITLE, title);
        try {
            startActivityForResult(i, REQ_SAVE_PNG);
        } catch (Exception e) {
            pendingPng = null;
            log(getString(R.string.mtk_log_png_failed, e.getMessage()));
        }
    }

    private void saveLogo() {
        if (logo == null) return;
        new Thread(() -> {
            try {
                final byte[] bytes = logo.serialize();
                runOnUiThread(() -> {
                    pendingSaveLogo = bytes;
                    Intent i = new Intent(Intent.ACTION_CREATE_DOCUMENT);
                    i.addCategory(Intent.CATEGORY_OPENABLE);
                    i.setType("application/octet-stream");
                    i.putExtra(Intent.EXTRA_TITLE, stripExt(fileName) + "_new.bin");
                    try {
                        startActivityForResult(i, REQ_SAVE_LOGO);
                    } catch (Exception e) {
                        pendingSaveLogo = null;
                        log(getString(R.string.mtk_log_logo_failed, e.getMessage()));
                    }
                });
            } catch (Exception e) {
                log(getString(R.string.mtk_log_logo_failed, e.getMessage()));
            }
        }, "mtk-serialize").start();
    }

    private void assignSize() {
        final MtkLogo.Block b = selectedBlock();
        if (b == null) {
            log(getString(R.string.mtk_log_need_select));
            return;
        }
        // 修复：原条件写反，导致任何带像素数据的图像块都被判定为“不是图像”而直接返回
        if (!hasPixelData(b)) {
            log(getString(R.string.mtk_log_need_image));
            return;
        }
        final List<int[]> cands = logo.sizeCandidates(b);
        if (cands.isEmpty()) {
            int dw = b.isImage() ? b.width : -1;
            int dh = b.isImage() ? b.height : -1;
            int dd = b.isImage() ? b.depth : 2;
            showCustomSizeDialog(b, dw, dh, dd);
            return;
        }
        String[] labels = new String[cands.size()];
        int currentIdx = -1;
        for (int i = 0; i < labels.length; i++) {
            int[] c = cands.get(i);
            boolean current = b.isImage()
                && b.width == c[0] && b.height == c[1] && b.depth == c[2];
            if (current) currentIdx = i;
                labels[i] = c[0] + " × " + c[1] + " × " + c[2]
                        + " (" + (c[2] == 4 ? "BGRA" : "RGB565") + ")  " + c[3] + "%"
                        + (current ? "  ✓当前" : "");
        }
        final int finalCurrentIdx = currentIdx;
        new AlertDialog.Builder(this)
                .setTitle(getString(R.string.mtk_size_title, b.index))
                .setItems(labels, (d, which) -> {
                    int[] c = cands.get(which);
                    applySize(b, c[0], c[1], c[2]);
                })
                .setNegativeButton(R.string.mtk_size_custom, (d, w) -> {
                    if (b.isImage()) {
                        showCustomSizeDialog(b, b.width, b.height, b.depth);
                    } else if (finalCurrentIdx >= 0) {
                        int[] def = cands.get(finalCurrentIdx);
                        showCustomSizeDialog(b, def[0], def[1], def[2]);
                    } else {
                        int[] def = cands.get(0);
                        showCustomSizeDialog(b, def[0], def[1], def[2]);
                    }
                })
                .setNeutralButton(R.string.dialog_cancel, null)
                .show();
    }

    private void showCustomSizeDialog(final MtkLogo.Block b, int defW, int defH, int defD) {
        LinearLayout box = new LinearLayout(this);
        box.setOrientation(LinearLayout.VERTICAL);
        int pad = dp(16);
        box.setPadding(pad, pad, pad, 0);
        EditText[] inputs = new EditText[3];
        String[] hints = {
                getString(R.string.mtk_size_width),
                getString(R.string.mtk_size_height),
                getString(R.string.mtk_size_depth)
        };
        int[] defs = {defW, defH, defD};
        for (int i = 0; i < 3; i++) {
            EditText et = new EditText(this);
            et.setInputType(InputType.TYPE_CLASS_NUMBER);
            et.setHint(hints[i]);
            if (defs[i] > 0) et.setText(String.valueOf(defs[i]));
            box.addView(et);
            inputs[i] = et;
        }
        TextView hint = new TextView(this);
        final int rawLen = b.raw == null ? 0 : b.raw.length;
        hint.setText(getString(R.string.mtk_size_hint, rawLen));
        box.addView(hint);
        final AlertDialog dlg = new AlertDialog.Builder(this)
                .setTitle(getString(R.string.mtk_size_title, b.index))
                .setView(box)
                .setPositiveButton(R.string.mtk_size_confirm, null)
                .setNegativeButton(R.string.dialog_cancel, null)
                .create();
        dlg.setOnShowListener(x -> dlg.getButton(AlertDialog.BUTTON_POSITIVE).setOnClickListener(v -> {
            try {
                int w = Integer.parseInt(inputs[0].getText().toString().trim());
                int h = Integer.parseInt(inputs[1].getText().toString().trim());
                int d = Integer.parseInt(inputs[2].getText().toString().trim());
                if (applySize(b, w, h, d)) dlg.dismiss();
            } catch (NumberFormatException e) {
                toast(getString(R.string.mtk_size_hint, rawLen));
            }
        }));
        dlg.show();
    }

    private boolean applySize(MtkLogo.Block b, int w, int h, int d) {
        try {
            b.assignSize(w, h, d);
        } catch (Exception e) {
            log(getString(R.string.mtk_log_size_error, e.getMessage()));
            toast(getString(R.string.mtk_toast_failed));
            return false;
        }
        refreshList();
        if (selected == b.index) selectBlock(b.index);
        log(getString(R.string.mtk_log_size_set, b.index, w, h, d));
        return true;
    }

    /** 块是否持有解压后的像素数据（调整尺寸的前提）。 */
    private boolean hasPixelData(MtkLogo.Block b) {
        return b != null && b.raw != null && b.raw.length > 0;
    }

    private MtkLogo.Block selectedBlock() {
        if (logo == null || selected < 0 || selected >= logo.blocks.size()) return null;
        return logo.blocks.get(selected);
    }

    private int firstImage() {
        if (logo == null) return -1;
        for (int i = 0; i < logo.blocks.size(); i++) {
            MtkLogo.Block b = logo.blocks.get(i);
            if (b.isImage() || b.raw != null && b.raw.length > 0) return i;
        }
        return -1;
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

    private byte[] readAll(Uri uri) throws Exception {
        ByteArrayOutputStream bos = new ByteArrayOutputStream();
        try (InputStream in = UriUtil.open(this, uri)) {
            byte[] buf = new byte[64 * 1024];
            int n;
            while ((n = in.read(buf)) > 0) bos.write(buf, 0, n);
        }
        return bos.toByteArray();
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

    private int dp(int v) {
        return (int) TypedValue.applyDimension(TypedValue.COMPLEX_UNIT_DIP, v, getResources().getDisplayMetrics());
    }

    private void toast(final String msg) {
        runOnUiThread(() -> Toast.makeText(this, msg, Toast.LENGTH_LONG).show());
    }

    private void log(final String msg) {
        final String line = "[" + sdf.format(new Date()) + "] " + msg + "\n";
        runOnUiThread(() -> tvLog.append(line));
    }
}

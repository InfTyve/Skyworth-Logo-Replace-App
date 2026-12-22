package com.teyun.boottool;

import android.app.Activity;
import android.app.AlertDialog;
import android.content.Intent;
import android.os.Bundle;
import android.text.method.ScrollingMovementMethod;
import android.widget.TextView;
import android.widget.Toast;

import java.io.ByteArrayOutputStream;
import java.io.InputStream;
import java.text.SimpleDateFormat;
import java.util.Date;
import java.util.Locale;
import java.util.concurrent.atomic.AtomicBoolean;

/**
 * 还原页：把内置的三品牌 Logo 还原回去，替换统一走系统 setBootPicPath。
 *
 * 格式按芯片画像判定（可在页内手动切换）：
 *  - RTD(rtd2851) -> bootfile_{品牌}.raw（裸RGB），写到 U盘/data/local 的 bootup_logo.raw
 *  - 其他芯片     -> logo_{品牌}.jpg（标准JPEG），写到 /data/local/logo.jpg
 */
public class RestoreActivity extends Activity {

    /** 传入 DeviceProfile.Chip.ordinal()，未传则自动检测。 */
    public static final String EXTRA_CHIP = "restore_chip";

    private PrivilegeManager priv;
    private DeviceProfile profile;
    private TextView tvChip, tvFormat, tvLog;
    /** 防重入：连点品牌时只允许一次还原在跑，避免并发抢写固定 staging 文件与 cp/setBootPicPath。 */
    private final AtomicBoolean restoring = new AtomicBoolean(false);

    private static final class Brand {
        final int labelRes;
        final String rawAsset;
        final String jpgAsset;
        Brand(int labelRes, String rawAsset, String jpgAsset) {
            this.labelRes = labelRes;
            this.rawAsset = rawAsset;
            this.jpgAsset = jpgAsset;
        }
    }

    private static final Brand[] BRANDS = {
            new Brand(R.string.brand_skyworth, "bootfile_Skyworth.raw", "logo_Skyworth.jpg"),
            new Brand(R.string.brand_viviker, "bootfile_VIVIKER.raw", "logo_VIVIKER.jpg"),
            new Brand(R.string.brand_coocaa, "bootfile_Coocaa.raw", "logo_Coocaa.jpg"),
    };

    @Override
    protected void onCreate(Bundle savedInstanceState) {
        super.onCreate(savedInstanceState);
        boolean useMd3 = getResources().getBoolean(R.bool.md3);
        if (useMd3) {
            setContentView(R.layout.activity_restore_material);
        } else {
            setContentView(R.layout.activity_restore);
        }

        tvChip = findViewById(R.id.tvRestoreChip);
        tvFormat = findViewById(R.id.tvRestoreFormat);
        tvLog = findViewById(R.id.tvRestoreLog);
        tvLog.setMovementMethod(new ScrollingMovementMethod());

        // 共享 MainActivity 已探测到的授权状态；冷启动秒进本页时主动重探一次，
        // 避免"检测未完就判无 root"的竞态（detect 内部写全局共享状态，回调会同步）。
        priv = new PrivilegeManager(this);
        priv.detect(null);

        int ord = getIntent().getIntExtra(EXTRA_CHIP, -1);
        DeviceProfile.Chip[] all = DeviceProfile.Chip.values();
        profile = (ord >= 0 && ord < all.length) ? DeviceProfile.forChip(all[ord]) : DeviceProfile.detect();

        findViewById(R.id.btnRestorePickChip).setOnClickListener(v -> showChipPicker());
        findViewById(R.id.btnRestoreBack).setOnClickListener(v -> finish());
        findViewById(R.id.btnRestoreSkyworth).setOnClickListener(v -> restore(BRANDS[0]));
        findViewById(R.id.btnRestoreViviker).setOnClickListener(v -> restore(BRANDS[1]));
        findViewById(R.id.btnRestoreCoocaa).setOnClickListener(v -> restore(BRANDS[2]));

        updateView();
        log(getString(R.string.log_restore_enter));
    }

    private boolean isRaw() {
        return profile.chip == DeviceProfile.Chip.RTD;
    }

    private void updateView() {
        tvChip.setText(getString(R.string.restore_chip_format, profile.chip.label));
        String fmt = isRaw() ? getString(R.string.restore_fmt_raw) : getString(R.string.restore_fmt_jpg);
        String path = isRaw() ? profile.usbLogoFileName : BootImageReplacer.LOGO_PATH;
        tvFormat.setText(getString(R.string.restore_format_format, fmt, path));
    }

    /** 复用主界面同款芯片画像对话框，应对自动检测为"未知芯片"。 */
    private void showChipPicker() {
        final DeviceProfile.Chip[] all = DeviceProfile.Chip.values();
        String[] labels = new String[all.length];
        for (int i = 0; i < all.length; i++) {
            labels[i] = getString(R.string.chip_picker_item_format, all[i].label, all[i].note);
        }
        int checked = profile.chip.ordinal();
        new AlertDialog.Builder(this)
                .setTitle(R.string.chip_picker_title)
                .setSingleChoiceItems(labels, checked, (dialog, which) -> {
                    profile = DeviceProfile.forChip(all[which]);
                    updateView();
                    log(getString(R.string.log_restore_chip_switched, profile.chip.label));
                    dialog.dismiss();
                })
                .setNegativeButton(R.string.dialog_cancel, null)
                .show();
    }

    /** 点品牌即还原：取内置素材 -> 写目标路径 -> 调系统 setBootPicPath。 */
    private void restore(Brand brand) {
        // 防重入：连点只在第一次生效，避免并发抢写固定 staging 文件
        if (!restoring.compareAndSet(false, true)) {
            log(getString(R.string.log_restore_busy));
            return;
        }
        if (!priv.isRoot()) {
            // 冷启动秒进来时共享状态可能还没探完，重探一次再决定，避免误判"无root"
            log(getString(R.string.log_restore_recheck));
            priv.detect((mode, detail) -> {
                if (priv.isRoot()) {
                    restoring.set(false);   // 放行重试
                    restore(brand);
                } else {
                    restoring.set(false);
                    log(getString(R.string.log_restore_no_root));
                    toast(getString(R.string.log_restore_no_root));
                }
            });
            return;
        }
        final boolean raw = isRaw();
        final String assetName = raw ? brand.rawAsset : brand.jpgAsset;
        final String brandLabel = getString(brand.labelRes);
        new Thread(() -> {
            try {
                log(getString(R.string.log_restore_start, brandLabel,
                        raw ? getString(R.string.restore_fmt_raw) : getString(R.string.restore_fmt_jpg)));

                byte[] bytes = readAsset(assetName);
                log(getString(R.string.log_restore_asset, assetName, bytes.length));

                String target;
                if (raw) {
                    String usb = BootImageReplacer.findUsbDir(priv);
                    target = (usb != null ? usb : "/data/local") + "/" + profile.usbLogoFileName;
                    log(getString(R.string.log_target_path, target,
                            getString(usb != null ? R.string.target_usb_suffix : R.string.target_fallback_suffix)));
                } else {
                    target = BootImageReplacer.LOGO_PATH;
                    log(getString(R.string.log_restore_target_jpg, target));
                }

                String src = BootImageReplacer.writeTemp(this, bytes, raw ? ".raw" : ".jpg");
                String targetDir = target.substring(0, target.lastIndexOf('/'));
                PrivilegeManager.ExecResult r = priv.exec(
                        "mkdir -p '" + targetDir + "' && cp -f '" + src + "' '" + target + "'"
                                + " && chmod 644 '" + target + "' && sync && echo WROTE " + target);
                log(getString(R.string.log_write_target, target, r));
                if (!r.success) {
                    toast(getString(R.string.toast_write_failed));
                    return;
                }

                FrameworkLogoSetter.Result fr = FrameworkLogoSetter.setBootPicPath(target);
                log(getString(R.string.log_framework_result, fr));
                toast(fr.ok ? getString(R.string.toast_restore_success, brandLabel)
                        : getString(R.string.toast_framework_failed));
            } catch (Exception e) {
                log(getString(R.string.log_restore_failed, e.getMessage()));
                toast(getString(R.string.log_restore_failed, e.getMessage()));
            } finally {
                restoring.set(false);
            }
        }, "restore-image").start();
    }

    /** 从 assets 读内置素材字节（raw 与 jpg 均为成品，无需再编码）。 */
    private byte[] readAsset(String name) throws Exception {
        ByteArrayOutputStream bos = new ByteArrayOutputStream();
        try (InputStream is = getAssets().open(name)) {
            byte[] buf = new byte[16384];
            int n;
            while ((n = is.read(buf)) > 0) bos.write(buf, 0, n);
        }
        return bos.toByteArray();
    }

    private void toast(final String msg) {
        runOnUiThread(() -> Toast.makeText(this, msg, Toast.LENGTH_LONG).show());
    }

    private void log(String msg) {
        // SimpleDateFormat 非线程安全，日志可能来自 UI 线程与工作线程，改为每次新建
        SimpleDateFormat sdf = new SimpleDateFormat("HH:mm:ss", Locale.getDefault());
        final String line = "[" + sdf.format(new Date()) + "] " + msg + "\n";
        runOnUiThread(() -> {
            tvLog.append(line);
            int lines = tvLog.getLineCount();
            if (lines > 0) {
                try {
                    tvLog.scrollTo(0, tvLog.getLayout().getLineBottom(lines - 1));
                } catch (Exception ignored) {
                }
            }
        });
    }
}

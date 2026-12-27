package com.teyun.boottool;

import android.app.Activity;
import android.content.Intent;
import android.content.pm.PackageManager;
import android.net.Uri;
import android.os.Bundle;
import android.text.method.ScrollingMovementMethod;
import android.widget.Button;
import android.widget.TextView;
import android.widget.Toast;

import java.text.SimpleDateFormat;
import java.util.Date;
import java.util.Locale;

import rikka.shizuku.Shizuku;

/** 主界面：授权检测 + 图片/动画/配置三类操作。 */
public class MainActivity extends Activity {

    private static final int REQ_IMAGE = 1001;
    private static final int REQ_ANIM = 1002;
    private static final int REQ_SHIZUKU = 2001;

    private PrivilegeManager priv;
    private DeviceProfile profile;
    private TextView tvPrivTitle, tvPrivDetail, tvLog, tvDevice, tvPickedImage, tvPickedAnim;
    private Uri pickedImageUri;
    private Uri pickedAnimUri;
    private final SimpleDateFormat sdf = new SimpleDateFormat("HH:mm:ss", Locale.getDefault());

    // Shizuku 12.x 权限回调必须用 listener，不能靠 onRequestPermissionsResult
    private final Shizuku.OnRequestPermissionResultListener shizukuPermListener =
            (requestCode, grantResult) -> {
                if (requestCode == REQ_SHIZUKU) {
                    log(getString(R.string.log_shizuku_perm_callback,
                            grantResult == PackageManager.PERMISSION_GRANTED
                                    ? getString(R.string.perm_granted) : getString(R.string.perm_denied)));
                    detect();
                }
            };

    @Override
    protected void onCreate(Bundle savedInstanceState) {
        super.onCreate(savedInstanceState);
        boolean useMd3 = getResources().getBoolean(R.bool.md3);
        if (useMd3) {
            setContentView(R.layout.activity_main_material);
        } else {
            setContentView(R.layout.activity_main);
        }

        tvPrivTitle = findViewById(R.id.tvPrivTitle);
        tvPrivDetail = findViewById(R.id.tvPrivDetail);
        tvLog = findViewById(R.id.tvLog);
        tvLog.setMovementMethod(new ScrollingMovementMethod());

        priv = new PrivilegeManager(this);
        profile = DeviceProfile.detect();

        Shizuku.addRequestPermissionResultListener(shizukuPermListener);

        findViewById(R.id.btnDetect).setOnClickListener(v -> detect());
        findViewById(R.id.btnShizukuAuth).setOnClickListener(v -> requestShizuku());
        findViewById(R.id.btnPickImage).setOnClickListener(v -> pick(REQ_IMAGE));
        findViewById(R.id.btnApplyImage).setOnClickListener(v -> applyImage());
        findViewById(R.id.btnRestore).setOnClickListener(v -> openRestore());
        findViewById(R.id.btnPickAnim).setOnClickListener(v -> pick(REQ_ANIM));
        findViewById(R.id.btnApplyAnim).setOnClickListener(v -> applyAnim());
        findViewById(R.id.btnRemoveAnim).setOnClickListener(v -> removeAnim());
        findViewById(R.id.btnQueryConfig).setOnClickListener(v -> queryConfig());
        findViewById(R.id.btnCycleChip).setOnClickListener(v -> showChipPicker());
        findViewById(R.id.btnToolLogo).setOnClickListener(v ->
                startActivity(new Intent(this, MtkLogoActivity.class)));
        findViewById(R.id.btnPocRoot).setOnClickListener(v ->
                startActivity(new Intent(this, PocRootActivity.class)));
        findViewById(R.id.btnAmlLogo).setOnClickListener(v ->
                startActivity(new Intent(this, AmlLogoActivity.class)));

        tvDevice = findViewById(R.id.tvDevice);
        tvPickedImage = findViewById(R.id.tvPickedImage);
        tvPickedAnim = findViewById(R.id.tvPickedAnim);
        updateDeviceView();
        detect();
    }

    @Override
    protected void onDestroy() {
        super.onDestroy();
        try {
            Shizuku.removeRequestPermissionResultListener(shizukuPermListener);
        } catch (Throwable ignored) {
        }
    }

    private void updateDeviceView() {
        if (tvDevice != null) tvDevice.setText(getString(R.string.device_profile_format, profile.summary()));
    }

    /** 弹对话框选择芯片画像，应对自动检测不准的其他芯片设备。 */
    private void showChipPicker() {
        final DeviceProfile.Chip[] all = DeviceProfile.Chip.values();
        String[] labels = new String[all.length];
        for (int i = 0; i < all.length; i++) {
            labels[i] = getString(R.string.chip_picker_item_format, all[i].label, all[i].note);
        }
        int checked = profile.chip.ordinal();
        new android.app.AlertDialog.Builder(this)
                .setTitle(R.string.chip_picker_title)
                .setSingleChoiceItems(labels, checked, (dialog, which) -> {
                    profile = DeviceProfile.forChip(all[which]);
                    updateDeviceView();
                    log(getString(R.string.log_chip_switched, profile.chip.label));
                    dialog.dismiss();
                })
                .setNegativeButton(R.string.dialog_cancel, null)
                .show();
    }

    private void detect() {
        log(getString(R.string.log_detect_start));
        tvPrivTitle.setText(R.string.priv_status_detecting);
        priv.detect((mode, detail) -> runOnUiThread(() -> {
            String name;
            switch (mode) {
                case SHIZUKU: name = getString(R.string.priv_mode_shizuku); break;
                case MAGISK: name = getString(R.string.priv_mode_magisk); break;
                default: name = getString(R.string.priv_mode_none); break;
            }
            tvPrivTitle.setText(getString(R.string.priv_status_format, name));
            tvPrivDetail.setText(detail.trim());
            log(getString(R.string.log_auth_result, name, detail.trim()));
        }));
    }

    private void requestShizuku() {
        try {
            if (!Shizuku.pingBinder()) {
                log(getString(R.string.log_shizuku_not_running));
                toast(getString(R.string.toast_start_shizuku_root));
                return;
            }
            if (Shizuku.checkSelfPermission() == PackageManager.PERMISSION_GRANTED) {
                log(getString(R.string.log_shizuku_granted_uid, Shizuku.getUid()));
                detect();
            } else {
                Shizuku.requestPermission(REQ_SHIZUKU);
            }
        } catch (Throwable t) {
            log(getString(R.string.log_request_shizuku_error, t.getMessage()));
        }
    }

    /** 用自建文件浏览器选文件（设备无系统文件选择器）。 */
    private void pick(int req) {
        Intent i = new Intent(this, FilePickerActivity.class);
        if (req == REQ_IMAGE) {
            // 开机图片：裸RGB(.raw) 或 标准图片
            i.putExtra(FilePickerActivity.EXTRA_EXT,
                    new String[]{".raw", ".jpg", ".jpeg", ".png", ".bmp"});
        } else if (req == REQ_ANIM) {
            i.putExtra(FilePickerActivity.EXTRA_EXT, new String[]{".zip"});
        }
        try {
            startActivityForResult(i, req);
        } catch (Exception e) {
            log(getString(R.string.log_open_picker_failed, e.getMessage()));
        }
    }

    @Override
    protected void onActivityResult(int req, int res, Intent data) {
        super.onActivityResult(req, res, data);
        if (res != RESULT_OK || data == null) return;
        String path = data.getStringExtra(FilePickerActivity.EXTRA_RESULT_PATH);
        if (path == null || path.isEmpty()) return;
        Uri uri = Uri.fromFile(new java.io.File(path));
        String name = new java.io.File(path).getName();
        if (req == REQ_IMAGE) {
            pickedImageUri = uri;
            if (tvPickedImage != null) tvPickedImage.setText(getString(R.string.picked_image_format, name));
            log(getString(R.string.log_picked_image, path));
            toast(getString(R.string.toast_picked_image, name));
        } else if (req == REQ_ANIM) {
            pickedAnimUri = uri;
            if (tvPickedAnim != null) tvPickedAnim.setText(getString(R.string.picked_anim_format, name));
            log(getString(R.string.log_picked_anim, path));
            toast(getString(R.string.toast_picked_anim, name));
        }
    }

    /** 打开还原页，带上当前芯片画像（含用户手动切换的结果）。 */
    private void openRestore() {
        Intent i = new Intent(this, RestoreActivity.class);
        i.putExtra(RestoreActivity.EXTRA_CHIP, profile.chip.ordinal());
        startActivity(i);
    }

    private void applyImage() {
        if (!priv.isRoot()) {
            log(getString(R.string.log_no_root_image));
            return;
        }
        if (pickedImageUri == null) {
            log(getString(R.string.log_pick_image_first));
            return;
        }
        new Thread(() -> {
            try {
                // ===== 晶晨(Amlogic)分支：标准JPEG → /data/local/logo.jpg → framework =====
                // 系统 setBootPicPath 内部把 JPG 转 BMP 打包写 /dev/block/logo 分区。
                // rtd2851d 不进这里，走下面原有裸RGB路径，保持原样不动。
                if (profile.useFrameworkJpeg) {
                    log(getString(R.string.log_aml_channel, profile.chip.label));
                    log(getString(R.string.log_decoding_jpeg, profile.logoWidth, profile.logoHeight));
                    BootImageReplacer.Prepared prepared =
                            BootImageReplacer.prepareAmlogicJpeg(this, pickedImageUri, profile);
                    log(getString(R.string.log_image_prepared, prepared.describe));

                    String src = BootImageReplacer.writeTemp(this, prepared.bytes, ".jpg");
                    String target = prepared.targetPath;   // /data/local/logo.jpg
                    PrivilegeManager.ExecResult r = priv.exec(
                            "mkdir -p '" + target.substring(0, target.lastIndexOf('/')) + "' && "
                                    + "cp -f '" + src + "' '" + target + "'"
                                    + " && chmod 644 '" + target + "'"
                                    + " && sync && echo WROTE " + target);
                    log(getString(R.string.log_write_target, target, r));
                    if (!r.success) {
                        toast(getString(R.string.toast_write_failed));
                        return;
                    }

                    log(getString(R.string.log_call_set_boot_pic, target));
                    FrameworkLogoSetter.Result fr = FrameworkLogoSetter.setBootPicPath(target);
                    log(getString(R.string.log_framework_result, fr));
                    toast(fr.ok ? getString(R.string.toast_aml_success)
                            : getString(R.string.toast_framework_failed));
                    return;
                }

                // 忠实复刻工厂菜单：把裸RGB写到 U 盘根目录（tvservice 一定能读），
                // 找不到 U 盘再回退 /data/local。工厂菜单就是 setBootPicPath(U盘路径 + "/bootup_logo.raw")
                String usb = BootImageReplacer.findUsbDir(priv);
                final String targetRaw = (usb != null ? usb : "/data/local")
                        + "/" + profile.usbLogoFileName;
                log(getString(R.string.log_target_path, targetRaw,
                        getString(usb != null ? R.string.target_usb_suffix : R.string.target_fallback_suffix)));

                log(getString(R.string.log_read_raw));
                byte[] raw = BootImageReplacer.readRawBytes(this, pickedImageUri);
                log(getString(R.string.log_raw_read, raw.length, profile.logoWidth, profile.logoHeight,
                        profile.logoWidth * profile.logoHeight * 3));
                if (raw.length != profile.logoWidth * profile.logoHeight * 3) {
                    log(getString(R.string.log_raw_size_mismatch));
                }

                // 原样写到固定路径（root 复制）
                String src = BootImageReplacer.writeTemp(this, raw, ".raw");
                String targetDir = targetRaw.substring(0, targetRaw.lastIndexOf('/'));
                PrivilegeManager.ExecResult r = priv.exec(
                        "mkdir -p '" + targetDir + "' && cp -f '" + src + "' '" + targetRaw + "'"
                                + " && chmod 644 '" + targetRaw + "'"
                                + " && sync && echo WROTE " + targetRaw);
                log(getString(R.string.log_write_target, targetRaw, r));
                if (!r.success) {
                    toast(getString(R.string.toast_write_failed));
                    return;
                }

                // 调 framework，与工厂菜单完全同一条路
                log(getString(R.string.log_call_set_boot_pic, targetRaw));
                FrameworkLogoSetter.Result fr = FrameworkLogoSetter.setBootPicPath(targetRaw);
                log(getString(R.string.log_framework_result, fr));
                toast(fr.ok ? getString(R.string.toast_raw_success) : getString(R.string.toast_framework_failed));
            } catch (Exception e) {
                log(getString(R.string.log_process_failed, e.getMessage()));
            }
        }, "apply-image").start();
    }

    private void applyAnim() {
        if (priv.getMode() != PrivilegeManager.Mode.MAGISK) {
            log(getString(R.string.log_anim_only_magisk));
            log(getString(R.string.log_current_channel, priv.getMode()));
            return;
        }
        if (pickedAnimUri == null) {
            log(getString(R.string.log_pick_anim_first));
            return;
        }
        new Thread(() -> {
            try {
                log(getString(R.string.log_verify_anim));
                String src = MagiskModuleInstaller.stageZip(this, pickedAnimUri);
                log(getString(R.string.log_anim_staged, src));
                String cmd = MagiskModuleInstaller.buildInstallCommand(src, profile);
                PrivilegeManager.ExecResult r = priv.exec(cmd);
                log(getString(R.string.log_module_install_result, r));
                if (r.success) {
                    log(getString(R.string.log_module_installed, MagiskModuleInstaller.MOD_DIR));
                    log(getString(R.string.log_module_enable_hint));
                    log(getString(profile.is9H01J()
                            ? R.string.log_override_paths_9h01j
                            : R.string.log_override_paths_default));
                }
                toast(r.success ? getString(R.string.toast_anim_installed)
                        : getString(R.string.toast_install_failed));
            } catch (Exception e) {
                log(getString(R.string.log_install_failed, e.getMessage()));
            }
        }, "apply-anim").start();
    }

    private void removeAnim() {
        if (!priv.isRoot()) {
            log(getString(R.string.log_no_root_remove));
            return;
        }
        new Thread(() -> {
            PrivilegeManager.ExecResult r = priv.exec(MagiskModuleInstaller.buildUninstallCommand());
            log(getString(R.string.log_uninstall_result, r));
            toast(r.success ? getString(R.string.toast_anim_removed)
                    : getString(R.string.toast_uninstall_failed));
        }, "remove-anim").start();
    }

    private void queryConfig() {
        if (!priv.isRoot()) {
            log(getString(R.string.log_no_root_config));
            return;
        }
        new Thread(() -> {
            PrivilegeManager.ExecResult r = priv.exec(ProviderHelper.buildGetCommand());
            log(getString(R.string.log_config_result, r));
            log(getString(R.string.log_image_status, priv.exec(BootImageReplacer.buildInspectCommand()).output));
        }, "query-config").start();
    }

    private void toast(final String msg) {
        runOnUiThread(() -> Toast.makeText(this, msg, Toast.LENGTH_LONG).show());
    }

    private void log(String msg) {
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

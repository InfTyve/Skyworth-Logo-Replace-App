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
                    log("Shizuku 权限回调: " + (grantResult == PackageManager.PERMISSION_GRANTED ? "已授权" : "被拒绝"));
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
        findViewById(R.id.btnPickAnim).setOnClickListener(v -> pick(REQ_ANIM));
        findViewById(R.id.btnApplyAnim).setOnClickListener(v -> applyAnim());
        findViewById(R.id.btnRemoveAnim).setOnClickListener(v -> removeAnim());
        findViewById(R.id.btnQueryConfig).setOnClickListener(v -> queryConfig());
        findViewById(R.id.btnCycleChip).setOnClickListener(v -> showChipPicker());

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
        if (tvDevice != null) tvDevice.setText("设备画像：" + profile.summary());
    }

    /** 弹对话框选择芯片画像，应对自动检测不准的其他芯片设备。 */
    private void showChipPicker() {
        final DeviceProfile.Chip[] all = DeviceProfile.Chip.values();
        String[] labels = new String[all.length];
        for (int i = 0; i < all.length; i++) {
            labels[i] = all[i].label + " — " + all[i].note;
        }
        int checked = profile.chip.ordinal();
        new android.app.AlertDialog.Builder(this)
                .setTitle("选择芯片画像")
                .setSingleChoiceItems(labels, checked, (dialog, which) -> {
                    profile = DeviceProfile.forChip(all[which]);
                    updateDeviceView();
                    log("已切换芯片画像: " + profile.chip.label);
                    dialog.dismiss();
                })
                .setNegativeButton("取消", null)
                .show();
    }

    private void detect() {
        log(">>> 检测授权通道…");
        tvPrivTitle.setText("授权状态：检测中…");
        priv.detect((mode, detail) -> runOnUiThread(() -> {
            String name;
            switch (mode) {
                case SHIZUKU: name = "Shizuku (root 模式) ✅"; break;
                case MAGISK: name = "Magisk / root ✅"; break;
                default: name = "未检测到可用 root ❌"; break;
            }
            tvPrivTitle.setText("授权状态：" + name);
            tvPrivDetail.setText(detail.trim());
            log("授权结果: " + name + "\n" + detail.trim());
        }));
    }

    private void requestShizuku() {
        try {
            if (!Shizuku.pingBinder()) {
                log("Shizuku 未运行，请先启动 Shizuku App 并以 root 模式启动服务。");
                toast("请先以 root 模式启动 Shizuku");
                return;
            }
            if (Shizuku.checkSelfPermission() == PackageManager.PERMISSION_GRANTED) {
                log("Shizuku 已授权, uid=" + Shizuku.getUid());
                detect();
            } else {
                Shizuku.requestPermission(REQ_SHIZUKU);
            }
        } catch (Throwable t) {
            log("请求 Shizuku 异常: " + t.getMessage());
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
            log("打开文件浏览器失败: " + e.getMessage());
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
            if (tvPickedImage != null) tvPickedImage.setText("已选图片：" + name + "  ✓");
            log("已选开机图片: " + path);
            toast("已选择图片：" + name);
        } else if (req == REQ_ANIM) {
            pickedAnimUri = uri;
            if (tvPickedAnim != null) tvPickedAnim.setText("已选动画：" + name + "  ✓");
            log("已选动画包: " + path);
            toast("已选择动画包：" + name);
        }
    }

    private void applyImage() {
        if (!priv.isRoot()) {
            log("✗ 无 root 权限。开机图片需 Shizuku(root 模式) 或 Magisk。");
            return;
        }
        if (pickedImageUri == null) {
            log("✗ 请先选择图片。");
            return;
        }
        new Thread(() -> {
            try {
                // ===== 晶晨(Amlogic)分支：标准JPEG → /data/local/logo.jpg → framework =====
                // 系统 setBootPicPath 内部把 JPG 转 BMP 打包写 /dev/block/logo 分区。
                // rtd2851d 不进这里，走下面原有裸RGB路径，保持原样不动。
                if (profile.useFrameworkJpeg) {
                    log("芯片=" + profile.chip.label + "，走晶晨 JPEG→framework 通道");
                    log("解码标准图片并缩放为 " + profile.logoWidth + "x" + profile.logoHeight + " JPEG…");
                    BootImageReplacer.Prepared prepared =
                            BootImageReplacer.prepareAmlogicJpeg(this, pickedImageUri, profile);
                    log("图片已准备: " + prepared.describe);

                    String src = BootImageReplacer.writeTemp(this, prepared.bytes, ".jpg");
                    String target = prepared.targetPath;   // /data/local/logo.jpg
                    PrivilegeManager.ExecResult r = priv.exec(
                            "mkdir -p '" + target.substring(0, target.lastIndexOf('/')) + "' && "
                                    + "cp -f '" + src + "' '" + target + "'"
                                    + " && chmod 644 '" + target + "'"
                                    + " && sync && echo WROTE " + target);
                    log("写入 " + target + ": " + r);
                    if (!r.success) {
                        toast("写入失败，见日志");
                        return;
                    }

                    log("调用 framework setBootPicPath(" + target + ") …");
                    FrameworkLogoSetter.Result fr = FrameworkLogoSetter.setBootPicPath(target);
                    log("framework 返回: " + fr);
                    toast(fr.ok ? "已调用系统接口替换开机Logo(写入logo分区)，重启生效"
                            : "framework 调用失败，见日志");
                    return;
                }

                // 忠实复刻工厂菜单：把裸RGB写到 U 盘根目录（tvservice 一定能读），
                // 找不到 U 盘再回退 /data/local。工厂菜单就是 setBootPicPath(U盘路径 + "/bootup_logo.raw")
                String usb = BootImageReplacer.findUsbDir(priv);
                final String targetRaw = (usb != null ? usb : "/data/local")
                        + "/" + profile.usbLogoFileName;
                log("目标路径: " + targetRaw + (usb != null ? " (U盘)" : " (回退，无U盘)"));

                log("读取图片原始字节（不解包、不转换）…");
                byte[] raw = BootImageReplacer.readRawBytes(this, pickedImageUri);
                log("已读取 " + raw.length + " 字节，规格 " + profile.logoWidth + "x" + profile.logoHeight
                        + "x3=" + (profile.logoWidth * profile.logoHeight * 3));
                if (raw.length != profile.logoWidth * profile.logoHeight * 3) {
                    log("⚠ 字节数与裸RGB规格不符；若这是标准JPG/PNG，工厂菜单通道可能不接受，请改用raw打包工具转换");
                }

                // 原样写到固定路径（root 复制）
                String src = BootImageReplacer.writeTemp(this, raw, ".raw");
                String targetDir = targetRaw.substring(0, targetRaw.lastIndexOf('/'));
                PrivilegeManager.ExecResult r = priv.exec(
                        "mkdir -p '" + targetDir + "' && cp -f '" + src + "' '" + targetRaw + "'"
                                + " && chmod 644 '" + targetRaw + "'"
                                + " && sync && echo WROTE " + targetRaw);
                log("写入 " + targetRaw + ": " + r);
                if (!r.success) {
                    toast("写入失败，见日志");
                    return;
                }

                // 调 framework，与工厂菜单完全同一条路
                log("调用 framework setBootPicPath(" + targetRaw + ") …");
                FrameworkLogoSetter.Result fr = FrameworkLogoSetter.setBootPicPath(targetRaw);
                log("framework 返回: " + fr);
                toast(fr.ok ? "已调用系统接口替换开机图片，重启生效" : "framework 调用失败，见日志");
            } catch (Exception e) {
                log("✗ 处理失败: " + e.getMessage());
            }
        }, "apply-image").start();
    }

    private void applyAnim() {
        if (priv.getMode() != PrivilegeManager.Mode.MAGISK) {
            log("✗ 开机动画替换仅支持 Magisk 通道（systemless 模块，规避 dm-verity）。");
            log("  当前通道: " + priv.getMode() + "。请安装 Magisk 后重试。");
            return;
        }
        if (pickedAnimUri == null) {
            log("✗ 请先选择 bootanimation.zip。");
            return;
        }
        new Thread(() -> {
            try {
                log("正在校验 bootanimation.zip…");
                String src = MagiskModuleInstaller.stageZip(this, pickedAnimUri);
                log("动画包已暂存: " + src);
                String cmd = MagiskModuleInstaller.buildInstallCommand(src, profile);
                PrivilegeManager.ExecResult r = priv.exec(cmd);
                log("模块安装结果: " + r);
                if (r.success) {
                    log("✓ 模块已安装到 " + MagiskModuleInstaller.MOD_DIR);
                    log("  请在 Magisk App 中确认模块启用，重启生效。");
                    log("  覆盖路径: /system/media, /factory/atv/media"
                            + (profile.is9H01J() ? ", /oem/media" : "") + ", /skyworth/media");
                }
                toast(r.success ? "动画模块已安装，重启生效" : "安装失败，见日志");
            } catch (Exception e) {
                log("✗ 安装失败: " + e.getMessage());
            }
        }, "apply-anim").start();
    }

    private void removeAnim() {
        if (!priv.isRoot()) {
            log("✗ 需要 root 权限。");
            return;
        }
        new Thread(() -> {
            PrivilegeManager.ExecResult r = priv.exec(MagiskModuleInstaller.buildUninstallCommand());
            log("卸载动画模块: " + r);
            toast(r.success ? "动画模块已卸载，重启恢复默认" : "卸载失败");
        }, "remove-anim").start();
    }

    private void queryConfig() {
        if (!priv.isRoot()) {
            log("✗ 需要 root/shell 权限读取配置。");
            return;
        }
        new Thread(() -> {
            PrivilegeManager.ExecResult r = priv.exec(ProviderHelper.buildGetCommand());
            log("读取配置结果: " + r);
            log("图片文件状态: " + priv.exec(BootImageReplacer.buildInspectCommand()).output);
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

package com.teyun.boottool;

import java.lang.reflect.Method;

/**
 * 设备画像：按芯片/机型决定开机图片与动画的路径、文件名、格式。
 *
 * 依据 com.coocaa.factory + AtomicFactoryPlugin + configPlugin 反编译：
 *  - 图片：setBootPicPath 统一 resize 到 /data/local/logo.jpg（天空平台通用）
 *  - U盘更新文件名：非rtd=bootlogo.jpg，rtd=bootup_logo.raw，9H01J视频=bootanimation.zip
 *  - 动画落点：/system/media + /factory/atv/media（通用），/oem/media（9H01J），/skyworth/media（动态logo）
 *
 * 其他芯片适配点：只需在 detect() 里补 channel 分支，或用户手动选择 profile。
 */
public class DeviceProfile {

    public enum Chip {
        RTD("Realtek 瑞昱(适配)", "rtd2851d bootup_logo.raw"),
        MTK("MediaTek 联发科(未适配)", "bootlogo.jpg"),
        AML("Amlogic 晶晨(适配)", "bootlogo.jpg"),
        HISI("HiSilicon 海思(未适配)", "bootlogo.jpg"),
        MSTAR("MStar 晨星(未适配)", "bootlogo.jpg"),
        UNKNOWN("未知芯片", "按通用处理");

        public final String label;   // 完整显示名
        public final String note;    // 说明

        Chip(String label, String note) {
            this.label = label;
            this.note = note;
        }
    }

    public final Chip chip;
    public final String product;
    public final String skymodel;
    /** 工厂菜单U盘要找的静态logo更新文件名。 */
    public final String usbLogoFileName;
    /** 是否需要 raw 裸RGB格式（而非标准图片）。 */
    public final boolean preferRawLogo;
    /**
     * 是否走「标准图片→JPEG→/data/local/logo.jpg→framework setBootPicPath」通道。
     * 晶晨(Amlogic)专用：其真正写盘在系统侧 setBootPicPath(把JPG转BMP打包写/dev/block/logo)，
     * 不能照 RTD 那样把裸RGB原样写U盘。RTD 保持 false，走原有裸RGB路径，绝不改动。
     */
    public final boolean useFrameworkJpeg;
    /** 目标图片分辨率（宽）。默认1920，可按面板改。 */
    public final int logoWidth;
    public final int logoHeight;

    private DeviceProfile(Chip chip, String product, String skymodel,
                          String usbLogoFileName, boolean preferRawLogo,
                          boolean useFrameworkJpeg,
                          int logoWidth, int logoHeight) {
        this.chip = chip;
        this.product = product;
        this.skymodel = skymodel;
        this.usbLogoFileName = usbLogoFileName;
        this.preferRawLogo = preferRawLogo;
        this.useFrameworkJpeg = useFrameworkJpeg;
        this.logoWidth = logoWidth;
        this.logoHeight = logoHeight;
    }

    public static DeviceProfile detect() {
        // 与 com.coocaa.factory 保持一致：芯片型号优先 ro.base.skymodel，回退 ro.build.skymodel
        String product = safeGet("ro.build.product");
        String skymodel = safeGet("ro.base.skymodel");
        if (isBlank(skymodel)) skymodel = safeGet("ro.build.skymodel");
        String model = safeGet("ro.build.model");

        Chip chip = Chip.UNKNOWN;
        String p = product.toLowerCase();
        String s = skymodel.toLowerCase();
        String m = model.toLowerCase();

        // 依据 factory APK 里真实出现的取值判断：
        //  RTD: product=rtd2851d / rtk2885n
        //  AML: product=T963 / skymodel含aml / 模型含meson
        //  HISI: product=Hi3751V560 / 含hi37
        //  MSTAR: 含mstar / mst / 常见MStar型号
        //  MTK: product含mt / mt6 / mt9
        if (p.contains("rtd") || p.contains("rtk") || p.contains("realtek")) {
            chip = Chip.RTD;
        } else if (p.equals("t963") || s.contains("aml") || s.contains("meson")
                || p.contains("aml") || m.contains("meson")) {
            chip = Chip.AML;
        } else if (p.startsWith("hi37") || p.contains("hisi") || s.contains("hisi")) {
            chip = Chip.HISI;
        } else if (p.contains("mstar") || p.startsWith("mst") || s.contains("mstar")) {
            chip = Chip.MSTAR;
        } else if (p.startsWith("mt") || s.startsWith("mt") || p.contains("mtk")) {
            chip = Chip.MTK;
        }

        boolean raw = chip == Chip.RTD;
        String usbName = raw ? "bootup_logo.raw" : "bootlogo.jpg";
        // 只给晶晨开新通道；RTD 及未识别芯片保持原行为不变
        boolean frameworkJpeg = chip == Chip.AML;
        return new DeviceProfile(chip, product, skymodel, usbName, raw, frameworkJpeg, 1920, 1080);
    }

    private static boolean isBlank(String x) {
        return x == null || x.isEmpty() || "null".equalsIgnoreCase(x);
    }

    /** 手动指定芯片（当自动检测不准时），保留检测到的机型串。 */
    public static DeviceProfile forChip(Chip chip) {
        boolean raw = chip == Chip.RTD;
        String usbName = raw ? "bootup_logo.raw" : "bootlogo.jpg";
        // 只给晶晨开新通道；RTD 保持不变
        boolean frameworkJpeg = chip == Chip.AML;
        String skymodel = safeGet("ro.base.skymodel");
        if (isBlank(skymodel)) skymodel = safeGet("ro.build.skymodel");
        return new DeviceProfile(chip, safeGet("ro.build.product"), skymodel,
                usbName, raw, frameworkJpeg, 1920, 1080);
    }

    public boolean is9H01J() {
        return "9H01J".equalsIgnoreCase(skymodel);
    }

    public String summary() {
        return "product=" + product + ", skymodel=" + skymodel
                + "\n芯片=" + chip.label + ", U盘logo文件名=" + usbLogoFileName
                + ", 格式=" + (preferRawLogo ? "裸RGB" : "标准图片") + " (" + logoWidth + "x" + logoHeight + ")"
                + "\n替换通道=" + (useFrameworkJpeg ? "晶晨JPEG→framework(写/dev/block/logo)"
                        : (preferRawLogo ? "原路径(裸RGB→framework)" : "原路径(标准图片→framework)"));
    }

    private static String safeGet(String key) {
        try {
            // SystemProperties 是隐藏API，用反射规避编译期限制
            Class<?> c = Class.forName("android.os.SystemProperties");
            Method get = c.getMethod("get", String.class, String.class);
            String v = (String) get.invoke(null, key, "");
            return v == null ? "" : v;
        } catch (Throwable t) {
            try {
                // 兜底：getprop 命令（需权限，失败返回空）
                Process p = Runtime.getRuntime().exec(new String[]{"getprop", key});
                java.io.BufferedReader r = new java.io.BufferedReader(
                        new java.io.InputStreamReader(p.getInputStream()));
                String line = r.readLine();
                r.close();
                return line == null ? "" : line.trim();
            } catch (Throwable ignored) {
                return "";
            }
        }
    }
}

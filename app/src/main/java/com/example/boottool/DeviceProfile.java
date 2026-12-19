package com.example.boottool;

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
        RTD("Realtek 瑞昱", "rtd2851d 等，U盘文件名 bootup_logo.raw"),
        MTK("MediaTek 联发科", "bootlogo.jpg"),
        AML("Amlogic 晶晨", "bootlogo.jpg"),
        HISI("HiSilicon 海思", "bootlogo.jpg"),
        MSTAR("MStar 晨星", "bootlogo.jpg"),
        UNKNOWN("未知芯片", "按通用规则处理");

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
    /** 目标图片分辨率（宽）。默认1920，可按面板改。 */
    public final int logoWidth;
    public final int logoHeight;

    private DeviceProfile(Chip chip, String product, String skymodel,
                          String usbLogoFileName, boolean preferRawLogo,
                          int logoWidth, int logoHeight) {
        this.chip = chip;
        this.product = product;
        this.skymodel = skymodel;
        this.usbLogoFileName = usbLogoFileName;
        this.preferRawLogo = preferRawLogo;
        this.logoWidth = logoWidth;
        this.logoHeight = logoHeight;
    }

    public static DeviceProfile detect() {
        String product = safeGet("ro.build.product");
        String skymodel = safeGet("ro.build.skymodel");
        Chip chip = Chip.UNKNOWN;
        boolean raw = false;
        String usbName = "bootlogo.jpg";

        String p = product.toLowerCase();
        if (p.contains("rtd")) {
            chip = Chip.RTD;
            raw = true;
            usbName = "bootup_logo.raw";
        } else if (p.contains("mt") || p.contains("mtk")) {
            chip = Chip.MTK;
        } else if (p.contains("aml") || p.contains("meson")) {
            chip = Chip.AML;
        } else if (p.contains("hisi") || p.contains("hi37")) {
            chip = Chip.HISI;
        } else if (p.contains("mstar") || p.contains("mst")) {
            chip = Chip.MSTAR;
        }

        // 9H01J 机型动画走 /oem/media，单独标记在 skymodel
        return new DeviceProfile(chip, product, skymodel, usbName, raw, 1920, 1080);
    }

    /** 手动指定芯片（当自动检测不准时），保留检测到的机型串。 */
    public static DeviceProfile forChip(Chip chip) {
        boolean raw = chip == Chip.RTD;
        String usbName = raw ? "bootup_logo.raw" : "bootlogo.jpg";
        return new DeviceProfile(chip, safeGet("ro.build.product"), safeGet("ro.build.skymodel"),
                usbName, raw, 1920, 1080);
    }

    public boolean is9H01J() {
        return "9H01J".equalsIgnoreCase(skymodel);
    }

    public String summary() {
        return "product=" + product + ", skymodel=" + skymodel
                + "\n芯片=" + chip.label + ", U盘logo文件名=" + usbLogoFileName
                + ", 格式=" + (preferRawLogo ? "裸RGB" : "标准图片") + " (" + logoWidth + "x" + logoHeight + ")";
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

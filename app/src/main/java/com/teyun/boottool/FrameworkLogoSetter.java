package com.teyun.boottool;

import org.lsposed.hiddenapibypass.HiddenApiBypass;

import java.lang.reflect.Method;

/**
 * 忠实复刻工厂菜单的开机图片替换：
 *   工厂菜单最终调用 com.skyworth.android.tvapi.SystemSetting.setBootPicPath(path)
 *   -> SystemSettingImpl.setBootPicPathNative(path) -> native 层直接读裸RGB写flash。
 *
 * 本类通过反射调用同一个 framework API，实现与工厂菜单完全一致的效果。
 * 路径由调用方决定：RTD 传裸RGB路径；晶晨(AML)传已缩放的JPEG路径
 * (/data/local/logo.jpg)，系统native层再转BMP打包写 /dev/block/logo。
 *
 * SkyTv.jar 中的类属于非 SDK 接口，Android 9+ 默认禁止反射查找其成员
 * （表现为 getMethod 抛 NoSuchMethodException），所以先在进程内加 hidden API 豁免。
 */
public final class FrameworkLogoSetter {

    private static String bypassStatus;

    private FrameworkLogoSetter() {}

    public static class Result {
        public final boolean ok;
        public final String message;
        Result(boolean ok, String message) { this.ok = ok; this.message = message; }
        @Override public String toString() { return message; }
    }

    private static synchronized String ensureHiddenApiBypass() {
        if (bypassStatus == null) {
            try {
                boolean ok = HiddenApiBypass.addHiddenApiExemptions("L");
                bypassStatus = ok ? "hidden API 豁免已生效" : "hidden API 豁免返回失败";
            } catch (Throwable t) {
                bypassStatus = "hidden API 豁免异常: " + t;
            }
        }
        return bypassStatus;
    }

    /**
     * 调用 framework 的 setBootPicPath，把裸RGB文件路径交给系统native层。
     * @param rawFilePath 裸RGB888文件的绝对路径（如 /data/local/bootup_logo.raw）
     */
    public static Result setBootPicPath(String rawFilePath) {
        final String bypass = ensureHiddenApiBypass();

        // 方式1：SystemSettingImpl.getInstance().setBootPicPath()
        try {
            Class<?> impl = Class.forName("com.skyworth.android.tvapi.impl.SystemSettingImpl");
            Method getInstance = impl.getMethod("getInstance");
            getInstance.setAccessible(true);
            Object instance = getInstance.invoke(null);
            Method setBootPicPath = impl.getMethod("setBootPicPath", String.class);
            setBootPicPath.setAccessible(true);
            Object ret = setBootPicPath.invoke(instance, rawFilePath);
            int code = (ret instanceof Integer) ? (Integer) ret : -1;
            return new Result(code == 0,
                    "setBootPicPath via SystemSettingImpl 返回 " + code + (code == 0 ? " (成功)" : " (非0=失败)"));
        } catch (Throwable t1) {
            // 方式2：经 SkyTvManager.getInstance().getSystemSetting()
            try {
                Class<?> mgr = Class.forName("com.skyworth.android.tvapi.SkyTvManager");
                Method mGetInst = mgr.getMethod("getInstance");
                mGetInst.setAccessible(true);
                Object mgrObj = mGetInst.invoke(null);
                Method mGetSetting = mgr.getMethod("getSystemSetting");
                mGetSetting.setAccessible(true);
                Object setting = mGetSetting.invoke(mgrObj);
                Method setBootPicPath = setting.getClass().getMethod("setBootPicPath", String.class);
                setBootPicPath.setAccessible(true);
                Object ret = setBootPicPath.invoke(setting, rawFilePath);
                int code = (ret instanceof Integer) ? (Integer) ret : -1;
                return new Result(code == 0,
                        "setBootPicPath via SkyTvManager 返回 " + code + (code == 0 ? " (成功)" : " (非0=失败)"));
            } catch (Throwable t2) {
                return new Result(false,
                        "反射 framework 失败。\n"
                        + bypass + "\n"
                        + "方式1: " + t1 + "\n"
                        + "方式2: " + t2 + "\n"
                        + describeClass("com.skyworth.android.tvapi.impl.SystemSettingImpl") + "\n"
                        + describeClass("com.skyworth.android.tvapi.SkyTvManager"));
            }
        }
    }

    /** 诊断用：定位实际加载到的类来源及 getInstance 相关方法是否存在。 */
    private static String describeClass(String name) {
        try {
            Class<?> c = Class.forName(name);
            StringBuilder sb = new StringBuilder(name + ": loader=" + c.getClassLoader());
            try {
                java.security.CodeSource cs = c.getProtectionDomain().getCodeSource();
                sb.append(", source=").append(cs == null ? "null" : cs.getLocation());
            } catch (Throwable ignored) {
            }
            StringBuilder found = new StringBuilder();
            for (Method m : c.getDeclaredMethods()) {
                if (m.getName().contains("getInstance") || m.getName().contains("BootPic")) {
                    if (found.length() > 0) found.append(", ");
                    found.append(m.getName()).append(java.util.Arrays.toString(m.getParameterTypes()));
                }
            }
            sb.append(", matches=[").append(found).append(']');
            return sb.toString();
        } catch (Throwable t) {
            return name + ": " + t;
        }
    }
}

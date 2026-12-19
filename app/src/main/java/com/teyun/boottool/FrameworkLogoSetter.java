package com.teyun.boottool;

import java.lang.reflect.Method;

/**
 * 忠实复刻工厂菜单的开机图片替换：
 *   工厂菜单最终调用 com.skyworth.android.tvapi.SystemSetting.setBootPicPath(path)
 *   -> SystemSettingImpl.setBootPicPathNative(path) -> native 层直接读裸RGB写flash。
 *
 * 本类通过反射调用同一个 framework API，实现与工厂菜单完全一致的效果
 * （不解包、不转JPEG，原样把裸RGB路径交给native层）。
 *
 * 类在 framework.jar / SkyTv.jar 中，通常位于 boot classpath，第三方进程可反射加载。
 * 若加载失败，说明该类不在当前 classpath，需改用其他方式（见返回的错误信息）。
 */
public final class FrameworkLogoSetter {

    private FrameworkLogoSetter() {}

    public static class Result {
        public final boolean ok;
        public final String message;
        Result(boolean ok, String message) { this.ok = ok; this.message = message; }
        @Override public String toString() { return message; }
    }

    /**
     * 调用 framework 的 setBootPicPath，把裸RGB文件路径交给系统native层。
     * @param rawFilePath 裸RGB888文件的绝对路径（如 /data/local/bootup_logo.raw）
     */
    public static Result setBootPicPath(String rawFilePath) {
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
                        + "方式1: " + t1 + "\n"
                        + "方式2: " + t2 + "\n"
                        + "可能原因：SystemSettingImpl 类不在本进程 classpath；"
                        + "需确认 SkyTv.jar 是否在 boot classpath，或用系统签名/注入方式调用。");
            }
        }
    }
}

package com.example.boottool;

import android.os.Bundle;
import android.util.Log;

import com.topjohnwu.superuser.Shell;

import java.util.List;

/**
 * 通过天空系统 provider 读写配置。
 *
 * 依据反编译：
 *  - ApiUtil: getClient() -> content://com.tianci.provider
 *  - setData: client.call("METHOD_SYSTEM_CMD_SET_CONFIG", null, bundle)
 *             bundle 含 param(byte[]=TCSetData.toBytes()), tc_type(int)
 *  - TCInfoSetData.toBytes() = "type=..,name=..,current=..,enable=..,start=..,end=.."
 *    (SkyDataComposer 以 key=value 串拼装)
 *  - SKY_CFG_TV_BOOT_PICTURE_PATH 的配置项由 settingPlatform 注册。
 *
 * 注意：TCSetData 序列化使用天空私有 SkyDataComposer 格式，且 provider 的 call
 * 参数要求系统签名(domain 为 android.uid.system)。第三方 App 即便 root 调用
 * content call 也可能被 provider 拒绝。因此本类提供两种策略：
 *  1) 尝试 content call（需要系统权限，可能失败）
 *  2) 走 framework 的 setBootPicPath（通过反射系统 jar，风险高）—— 未实现
 *
 * 实际经验：直接写 /data/local/logo.jpg 后，多数 rom 开机即读取该文件；
 * provider 配置登记属于"锦上添花"，失败通常不影响图片显示。
 */
public class ProviderHelper {

    public static final String TAG = "BootTool.Provider";
    public static final String AUTHORITY = "com.tianci.provider";
    public static final String URI = "content://com.tianci.provider";
    public static final String METHOD_SET = "METHOD_SYSTEM_CMD_SET_CONFIG";
    public static final String METHOD_GET = "METHOD_SYSTEM_CMD_GET_CONFIG";
    public static final String KEY_BOOT_PIC = "SKY_CFG_TV_BOOT_PICTURE_PATH";

    /**
     * 用 content 命令尝试读取配置（仅探测用，输出原始 bundle）。
     * 需要 shell/root 权限执行。
     */
    public static String buildGetCommand() {
        return "content call --uri " + URI + " --method " + METHOD_GET
                + " --extra name:s:" + KEY_BOOT_PIC + " 2>&1 || echo CONTENT_CALL_FAILED";
    }

    /**
     * 尝试通过 content call 写入启动图片路径。
     * 注意天空 provider 的 param 是 TCSetData 的私有序列化字节，第三方难构造，
     * 这里只做"尽力而为"，失败时上层应提示用户以工厂菜单方式登记。
     */
    public static String buildSetCommand(String path) {
        // 构造一个最小 TCInfoSetData 串：type=SKY_CONFIG_INFO,name=KEY,current=path
        String payload = "type=SKY_CONFIG_INFO,name=" + KEY_BOOT_PIC + ",current=" + path;
        String b64 = android.util.Base64.encodeToString(
                payload.getBytes(java.nio.charset.StandardCharsets.UTF_8),
                android.util.Base64.NO_WRAP);
        return "content call --uri " + URI + " --method " + METHOD_SET
                + " --extra param:s:" + b64 + " 2>&1 || echo CONTENT_CALL_FAILED";
    }
}

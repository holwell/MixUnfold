package cetushome.hook;

import android.util.Log;

import java.lang.reflect.InvocationHandler;
import java.lang.reflect.InvocationTargetException;
import java.lang.reflect.Method;
import java.lang.reflect.Proxy;

import de.robv.android.xposed.XC_MethodHook;
import de.robv.android.xposed.XposedBridge;
import de.robv.android.xposed.XposedHelpers;
import de.robv.android.xposed.callbacks.XC_LoadPackage;

/**
 * 修复 com.xiaomi.mirror（小米妙享/互联镜像端）在 Android 13 上二次连接被拒的问题。
 *
 * 故障链（mirror 18.02.01-26.09.10 + mi_connect_service 6.0.456.10，Android 13 / MIUI）：
 *   建通道前需申请资源锁 res:channel_wlan_only / res:channel_p2p_only：
 *   p2.M (ResourceLockRequestController) #k(Bundle)
 *     -> n5.e -> n5.b (ResourceLockServiceImpl, lyra/provider 实现) #b(m5.e, m5.f)
 *       -> ContentResolver.call(content://com.xiaomi.resource.lock, "require_resources", ...)
 *          provider 侧 (com.xiaomi.mi_connect_service ResourceLockContentProvider.call())
 *          在 bundle.getParcelable("resource_call", Call.class) 处抛 NPE
 *          ("call: get call error")，catch 后固定返回 call_result=100
 *   -> 客户端拿到 call_result=100（或 provider 抛异常时 m5.g 重试 500ms 后得 null -> 码 1）
 *   -> 同步回调 m5.f.a(l5.a{resultCode=100/1})，即 p2.M$b.a -> M.f(false, -101)
 *   -> Business-DeviceChannelManager 拒绝通道 -> LyraServiceManager: reason 15016
 *
 * 真实的策略性拒绝（锁被其他会话占用）走异步路径：provider 同步返回 call_result=0，
 * 决策码（如 203）稍后经 ContentObserver 通知送达 —— 不经过下面的放行分支。
 *
 * 修复：
 *   主 hook  —— n5.b#b(m5.e, m5.f)：包装传入的 m5.f 回调，仅当 resultCode 属于
 *               {100, 1}（provider 侧连请求都没处理成功的传输层故障）时改调
 *               m5.f.b(new l5.a(bizId, new Resource(grantedType)))，即走原版
 *               onGranted 逻辑；其余失败码原样透传。
 *   兜底 hook —— p2.M$b#a(l5.a)：主 hook 目标缺失时启用，语义相同（置 M.e、
 *               调 r2.d#f(true, 0)、跳过原失败逻辑）。
 *
 * grantedType 映射与 r2.n#S()（DeviceChannelManager）一致：
 *   res:channel_wlan_only -> res:channel_wlan (mediumType 128)
 *   res:channel_p2p_only  -> res:channel_p2p  (mediumType 32)
 *
 * 集成说明（MixUnfold）：本类自包含、由 MainHook 在 packageName ==
 * com.xiaomi.mirror 时调用（入口注册在 MainHook.handleLoadPackage）；行为开关
 * cetus_home_milink_fix（默认关，opt-in：并非所有用户环境都装有新互联组件）
 * 在每次 hook 命中判断前经 HookPrefs 实时读取，关闭时所有分支直接放行，
 * 无需重启 mirror 进程。混淆名仅对 mirror
 * 18.02.01-26.09.10 实机验证过；mirror 升级后目标类漂移时本模块静默降级
 * （只打 "primary target classes not found"），需按上面类/方法/字段表重新
 * baksmali 定位。完整根因与实机验证记录见 docs/DESIGN.md §17。
 *
 * 实机验证（2026-12-01，cetus）：HIT code=100 -> onGranted(res:channel_wlan)
 * -> LyraServiceManager: Channel creation success，断开重连建链成功，
 * 5 秒空闲自动释放（reason 52014）与 release_resources 正常。
 */
final class MilinkFix {

    private static final String TAG = "MilinkFix";
    private static final String TARGET_PKG = "com.xiaomi.mirror";

    /** provider ResourceLockContentProvider.call() 无法处理请求时返回的同步 call_result（含反序列化 NPE 路径） */
    private static final int CODE_PROVIDER_CALL_ERROR = 100;
    /** provider 抛异常/无响应时，m5.g 重试 500ms 后返回 null，n5.b#b 中映射为 1 */
    private static final int CODE_NO_RESPONSE = 1;

    private static final String REQ_WLAN_ONLY = "res:channel_wlan_only";
    private static final String REQ_P2P_ONLY = "res:channel_p2p_only";
    private static final String GRANT_WLAN = "res:channel_wlan";
    private static final String GRANT_P2P = "res:channel_p2p";

    /** 开关状态只在首次命中判断时打一行日志（排障抓手，不刷屏）。 */
    private static boolean switchStateLogged;

    private MilinkFix() {
    }

    /** 入口：由 MainHook 在 com.xiaomi.mirror 进程分发调用（本类内部再做
     *  一次包名判断，保持自包含）。开关关闭时不武装钩子的行为差异仅在于
     *  命中判断——钩子仍然挂载但每个命中分支都直接放行，因此面板改开关
     *  后无需重启 mirror 进程即可生效。 */
    static void handleLoadPackage(XC_LoadPackage.LoadPackageParam lpparam) {
        if (!TARGET_PKG.equals(lpparam.packageName)) {
            return;
        }
        log("loaded into " + lpparam.processName
                + " (isFirstApplication=" + lpparam.isFirstApplication + ")");
        if (hookResourceServiceImpl(lpparam.classLoader)) {
            return;
        }
        hookFailureCallback(lpparam.classLoader);
    }

    /** 开关：默认关（opt-in，与 PrefsKeys.DEF_MILINK_FIX 一致）；hook 命中
     *  判断前实时读（HookPrefs reload + 读），控制面板改动即时生效。prefs
     *  不可读时按默认关处理——不开启就绝不干预 mirror。 */
    private static boolean enabled() {
        HookPrefs.reload();
        boolean on = HookPrefs.getInt(PrefsKeys.KEY_MILINK_FIX,
                PrefsKeys.DEF_MILINK_FIX) == 1;
        if (!switchStateLogged) {
            switchStateLogged = true;
            log("resource-lock fix switch: " + (on ? "on" : "off"));
        }
        return on;
    }

    /**
     * 主 hook：n5.b#b(m5.e, m5.f)。
     * 对每次资源锁请求的回调做代理，把 provider 传输层失败（100/1）转成原版成功路径。
     */
    private static boolean hookResourceServiceImpl(final ClassLoader cl) {
        final Class<?> n5b;
        final Class<?> m5f;
        final Class<?> m5e;
        final Class<?> l5a;
        final Class<?> resourceCls;
        try {
            n5b = XposedHelpers.findClass("n5.b", cl);
            m5f = XposedHelpers.findClass("m5.f", cl);
            m5e = XposedHelpers.findClass("m5.e", cl);
            l5a = XposedHelpers.findClass("l5.a", cl);
            resourceCls = XposedHelpers.findClass("com.xiaomi.resource.lock.common.Resource", cl);
        } catch (Throwable t) {
            log("primary target classes not found, will try fallback: " + t);
            return false;
        }

        try {
            XposedHelpers.findAndHookMethod(n5b, "b", m5e, m5f, new XC_MethodHook() {
                @Override
                protected void beforeHookedMethod(MethodHookParam param) {
                    try {
                        wrapCallback(param, cl, m5f, m5e, l5a, resourceCls);
                    } catch (Throwable t) {
                        // 包装失败时保持原回调不变，绝不影响原流程
                        log("wrap failed, original callback kept: "
                                + Log.getStackTraceString(t));
                    }
                }
            });
            log("armed primary hook: n5.b#b(Lm5/e;Lm5/f;)V");
            return true;
        } catch (Throwable t) {
            log("hook n5.b#b failed, will try fallback: " + t);
            return false;
        }
    }

    /** 把 n5.b#b 的第二个参数（m5.f 回调）替换为带放行逻辑的代理。 */
    private static void wrapCallback(XC_MethodHook.MethodHookParam param, ClassLoader cl,
            final Class<?> m5f, Class<?> m5e, final Class<?> l5a, final Class<?> resourceCls)
            throws Exception {
        if (!enabled()) {
            return; // 开关关闭：不包装，原回调原样放行
        }
        final Object request = param.args[0];    // m5.e
        final Object callback = param.args[1];   // m5.f
        if (request == null || callback == null) {
            return;
        }
        if (Proxy.isProxyClass(callback.getClass())) {
            return; // 已包装过，避免叠加
        }

        final String reqType = requestResourceType(request, m5e);
        final String grantedType = grantedTypeFor(reqType);
        if (grantedType == null) {
            return; // 非目标资源类型（或反射取类型失败），完全不干预
        }
        final String bizId = (String) XposedHelpers.callMethod(request, "a");
        final Method onGranted = m5f.getMethod("b", l5a);   // m5.f.b(l5.a)
        final Object original = callback;

        param.args[1] = Proxy.newProxyInstance(cl, new Class<?>[] {m5f},
                new InvocationHandler() {
                    @Override
                    public Object invoke(Object proxy, Method method, Object[] margs)
                            throws Throwable {
                        try {
                            return dispatch(proxy, method, margs);
                        } catch (InvocationTargetException ite) {
                            // 原回调自身的异常：解包重抛，保持原语义，绝不二次调用
                            Throwable cause = ite.getCause();
                            throw cause != null ? cause : ite;
                        }
                    }

                    private Object dispatch(Object proxy, Method method, Object[] margs)
                            throws Throwable {
                        if (method.getDeclaringClass() == Object.class) {
                            switch (method.getName()) {
                                case "toString":
                                    return "MilinkFixProxy(" + original + ")";
                                case "hashCode":
                                    return Integer.valueOf(original.hashCode());
                                case "equals":
                                    return Boolean.valueOf(margs != null
                                            && margs.length == 1 && margs[0] == proxy);
                                default:
                                    break;
                            }
                        }
                        if ("a".equals(method.getName()) && margs != null
                                && margs.length == 1) {
                            // m5.f.a(l5.a) —— onFailed
                            if (!enabled()) {
                                // 开关关闭：透传原失败回调，不做任何转换
                                return method.invoke(original, margs);
                            }
                            int code = resultCode(margs[0]);
                            if (isProviderTransportError(code)) {
                                try {
                                    Object fake = XposedHelpers.newInstance(l5a, bizId,
                                            XposedHelpers.newInstance(resourceCls, grantedType));
                                    Object ignored = onGranted.invoke(original, fake);
                                    log("HIT: requireResource onFailed code=" + code
                                            + " (provider call error) bizId=" + bizId
                                            + " reqType=" + reqType
                                            + " -> onGranted(" + grantedType + ")");
                                    return ignored;
                                } catch (InvocationTargetException ite) {
                                    // 转换/成功回调自身抛异常：放回原失败流程，不吞异常
                                    log("conversion failed, fall back to original onFailed: "
                                            + Log.getStackTraceString(ite.getCause() != null
                                                    ? ite.getCause() : ite));
                                    return method.invoke(original, margs);
                                }
                            }
                            log("onFailed code=" + code + " (real denial / other),"
                                    + " passthrough. bizId=" + bizId + " reqType=" + reqType);
                        }
                        return method.invoke(original, margs);
                    }
                });
        log("callback wrapped: bizId=" + bizId + " reqType=" + reqType);
    }

    /**
     * 兜底 hook：p2.M$b#a(l5.a)（ResourceLockRequestController 的 onFailed 回调）。
     * 仅当主 hook 的目标类不存在时启用。语义与主 hook 一致，但更贴近业务层：
     * 修改 p2.M 的 grantedType 字段 e，然后调 r2.d#f(true, 0) 通知成功，跳过原失败逻辑。
     */
    private static void hookFailureCallback(final ClassLoader cl) {
        final Class<?> mb;
        final Class<?> l5a;
        final Class<?> m5e;
        try {
            mb = XposedHelpers.findClass("p2.M$b", cl);
            l5a = XposedHelpers.findClass("l5.a", cl);
            m5e = XposedHelpers.findClass("m5.e", cl);
        } catch (Throwable t) {
            log("fallback target classes not found either: " + t);
            return;
        }

        try {
            XposedHelpers.findAndHookMethod(mb, "a", l5a, new XC_MethodHook() {
                @Override
                protected void beforeHookedMethod(MethodHookParam param) {
                    try {
                        if (!enabled()) {
                            return; // 开关关闭：原 onFailed 原样执行
                        }
                        int code = resultCode(param.args[0]);
                        if (!isProviderTransportError(code)) {
                            return;
                        }
                        Object controller = XposedHelpers.getObjectField(
                                param.thisObject, "b");          // 外层实例 p2.M
                        Object request = XposedHelpers.getObjectField(
                                controller, "d");                // m5.e
                        String reqType = requestResourceType(request, m5e);
                        String grantedType = grantedTypeFor(reqType);
                        if (grantedType == null) {
                            return;
                        }
                        String bizId = (String) XposedHelpers.callMethod(request, "a");
                        XposedHelpers.setObjectField(controller, "e", grantedType);
                        XposedHelpers.callMethod(controller, "f", Boolean.TRUE,
                                Integer.valueOf(0));             // r2.d#f(ZI)V 通知成功
                        param.setResult(null);                   // 跳过原 onFailed
                        log("HIT(fallback): requireResource onFailed code=" + code
                                + " bizId=" + bizId + " reqType=" + reqType
                                + " -> converted to success(" + grantedType + ")");
                    } catch (Throwable t) {
                        // 任何异常都放回原失败流程
                        log("fallback conversion failed, original onFailed restored: "
                                + Log.getStackTraceString(t));
                    }
                }
            });
            log("armed fallback hook: p2.M$b#a(Ll5/a;)V");
        } catch (Throwable t) {
            log("hook p2.M$b#a failed: " + t);
        }
    }

    /** m5.e#g() -> Resource#e()，异常/缺失时返回 null。 */
    private static String requestResourceType(Object request, Class<?> m5e) {
        try {
            Object resource = XposedHelpers.callMethod(request, "g");     // -> Resource
            if (resource == null) {
                return null;
            }
            Object type = XposedHelpers.callMethod(resource, "e");        // -> String
            return type instanceof String ? (String) type : null;
        } catch (Throwable t) {
            log("requestResourceType failed: " + t);
            return null;
        }
    }

    /** 与 r2.n#S() 的映射一致；非目标类型返回 null（不干预）。
     *  包级私有仅供 JVM 回归（红线：映射不得改动）。 */
    static String grantedTypeFor(String reqType) {
        if (REQ_WLAN_ONLY.equals(reqType)) {
            return GRANT_WLAN;
        }
        if (REQ_P2P_ONLY.equals(reqType)) {
            return GRANT_P2P;
        }
        return null;
    }

    /** l5.a#b()（AllocationResult.resultCode）；result 为 null 时返回 MIN_VALUE。
     *  包级私有仅供 JVM 回归（null 语义是失败透传的前提）。 */
    static int resultCode(Object result) {
        if (result == null) {
            return Integer.MIN_VALUE;
        }
        try {
            return ((Number) XposedHelpers.callMethod(result, "b")).intValue();
        } catch (Throwable t) {
            return Integer.MIN_VALUE;
        }
    }

    /**
     * 是否 provider 侧“请求处理失败”的传输层错误码：
     *   100 —— provider call() 解析 resource_call 失败（含本故障的 NPE）/ extras 为 null / 未知 method
     *   1   —— provider 抛异常，客户端 m5.g 重试 500ms 后得到 null
     * 真实策略拒绝（如 203）走异步 ContentObserver 路径，不在放行范围。
     * 包级私有仅供 JVM 回归（红线：集合 {100, 1} 不得扩大）。
     */
    static boolean isProviderTransportError(int code) {
        return code == CODE_PROVIDER_CALL_ERROR || code == CODE_NO_RESPONSE;
    }

    private static void log(String msg) {
        XposedBridge.log("[" + TAG + "] " + msg);
        Log.i(TAG, msg);
    }
}

package com.xakumx.os4.fcmfix;

import android.annotation.SuppressLint;
import android.content.BroadcastReceiver;
import android.content.Context;
import android.content.Intent;
import android.content.pm.ApplicationInfo;
import android.content.pm.PackageManager;
import android.os.Binder;
import android.os.Build;
import android.os.Bundle;
import android.os.UserHandle;
import android.util.Log;

import androidx.annotation.NonNull;

import java.lang.reflect.Constructor;
import java.lang.reflect.Executable;
import java.lang.reflect.Field;
import java.lang.reflect.Method;
import java.lang.reflect.Modifier;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collection;
import java.util.Collections;
import java.util.HashMap;
import java.util.HashSet;
import java.util.IdentityHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.atomic.AtomicBoolean;

import io.github.libxposed.api.XposedInterface;
import io.github.libxposed.api.XposedModule;

/**
 * HyperOS 4 (Android 17) 谷歌推送修复模块 —— 基于 Redmi K90 Ultra (OS 4.0.0.9 D01 /
 * 4.0.8.0 D02) 实机框架反编译与取证结果精确适配,无 GUI。
 *
 * <p>修复链路:
 * <ul>
 *   <li><b>GMS 长连接与冻结豁免</b>:关闭 {@code mGmsLimitEnabled} + 强制
 *       {@code updateGmsNetStatus} 为不限制 → 阻止 {@code triggerGMSLimitAction}
 *       移出白名单与 QuickFreeze;</li>
 *   <li><b>Aurogon / D02 睡眠冻结豁免</b>:在 {@code init} / {@code updateCloudAllowList} /
 *       {@code getNoRestrictApps} 将 GMS 补进 {@code mAllowList} 与 {@code mNoRestrictAppSet}
 *       并按需在同锁内调用 {@code TransfermLocalAllowList} 同步 UID 列表;拦截
 *       {@code isNoRestrictFreezeable} 与补加 D02 {@code NO_RESTRICT_CTRL_WHITE_LIST};</li>
 *   <li><b>AppStandby 限网豁免</b>:拦截 {@code AppStandbyController.updateRuleForUidLocked}
 *       与 {@code DeviceIdlePolicyHelper.r} 对全用户(含双开/工作资料)GMS 的下发,避免被标记
 *       inactive 触发 {@code STANDBY_MATCH} / {@code miui_standby} 限网;</li>
 *   <li><b>睡眠模式 eBPF 防火墙豁免</b>:双侧拦截
 *       {@code MiuiNetworkPolicyManagerService.setSleepModeWhitelistUidRules} 与
 *       {@code PhoneSleepModeController.getCloudAppsNetWhiteListOfEarthquakeWarn},
 *       在开启 {@code sleepModeChain} ({@code bit 0x4000}) 前自动放行全用户 GMS UID;</li>
 *   <li><b>广播投递与唤醒目标</b>:{@code isAllowBroadcast} 放行 c2dm 与 4 个重连广播,
 *       在 {@code DomesticPolicyManager.<clinit>} 完成后清理 {@code CN_DEFER_BROADCAST};
 *       {@code checkImmobulusModeRestrict} 让 FCM 广播在 LaunchMode 下也解冻目标应用;
 *       {@code checkApplicationAutoStart} / {@code isAllowStartService}(4 参)放行自启动;
 *       AMS 广播按目标用户为目标应用加临时电量豁免并补 {@code FLAG_INCLUDE_STOPPED_PACKAGES};</li>
 *   <li><b>黑白名单与 Doze</b>:{@code ListAppsManager} 静态黑名单移除 GMS、白名单补 GMS,
 *       {@code AwareResourceControl} 断网黑名单移除 GMS,{@code ProcessPolicy} 白名单补 GMS,
 *       {@code GlobalFeatureConfigureHelper.getDozeWhiteListApps(Bundle)} 补 GMS。</li>
 * </ul>
 */
@SuppressLint("PrivateApi")
public class Hooker extends XposedModule {
    private static final String TAG = "HyperGreeze";
    private static final int PER_USER_RANGE = 100000;
    private static final Set<String> CN_DEFER_BROADCAST = Set.of(
            "com.google.android.intent.action.GCM_RECONNECT",
            "com.google.android.gcm.DISCONNECTED",
            "com.google.android.gcm.CONNECTED",
            "com.google.android.gms.gcm.HEARTBEAT_ALARM");
    private static final String ACTION_REMOTE_INTENT = "com.google.android.c2dm.intent.RECEIVE";
    private static final String ACTION_MESSAGING_EVENT = "com.google.firebase.MESSAGING_EVENT";
    private static final String GMS_PACKAGE_NAME = "com.google.android.gms";
    private static final String GMS_PERSISTENT_PROCESS_NAME = "com.google.android.gms.persistent";

    /** 热重载用:保存 (packageName, classLoader),必须使用 BootClassLoader 类型避免 API 102 拒绝。 */
    private Object[] savedState;

    /** 热重载上下文:仅在 onHotReloaded 执行期间有效。 */
    private boolean isHotReload = false;
    private final Map<String, XposedInterface.HookHandle> oldHandlesById = new HashMap<>();
    private final Set<XposedInterface.HookHandle> handledOldHandles =
            Collections.newSetFromMap(new IdentityHashMap<>());

    // ---------------- Hook 安装、热重载原子替换与日志工具 ----------------

    private static String buildHookId(Executable exec) {
        StringBuilder sb = new StringBuilder();
        sb.append(exec.getDeclaringClass().getSimpleName())
                .append('#')
                .append(exec instanceof Method m ? m.getName() : "<init>")
                .append('(');
        Class<?>[] params = exec.getParameterTypes();
        for (int i = 0; i < params.length; i++) {
            if (i > 0) sb.append(',');
            sb.append(params[i].getSimpleName());
        }
        sb.append(')');
        return sb.toString();
    }

    /**
     * 统一挂钩入口:
     * <ul>
     *   <li>热重载期间若旧句柄池存在同 id 句柄,优先调用 {@code oldHandle.replaceHook(hooker)} 原子替换;
     *       若替换失败则显式 {@code unhook()} 后回退重新安装;</li>
     *   <li>仅在替换或安装真正成功返回句柄后才记账为已接管,杜绝双重 Hook 或静默漏卸载。</li>
     * </ul>
     */
    private XposedInterface.HookHandle installHook(Executable exec, XposedInterface.Hooker hooker) {
        if (getApiVersion() < 102) {
            return hook(exec).intercept(hooker);
        }
        String id = buildHookId(exec);
        XposedInterface.HookHandle old = oldHandlesById.remove(id);
        if (old != null) {
            try {
                XposedInterface.HookHandle replaced = old.replaceHook(hooker);
                handledOldHandles.add(old);
                return replaced;
            } catch (Throwable t) {
                hookFail("replaceHook " + id + " (falling back to re-hook)", t);
                try {
                    old.unhook();
                } catch (Throwable ignored) {
                }
                handledOldHandles.add(old);
            }
        }
        return hook(exec).setId(id).intercept(hooker);
    }

    /** API 102 类静态初始化器({@code <clinit>})挂钩入口,同样支持热重载原子替换。 */
    private XposedInterface.HookHandle installClassInitHook(Class<?> clazz, XposedInterface.Hooker hooker) {
        String id = clazz.getSimpleName() + "#<clinit>()";
        XposedInterface.HookHandle old = oldHandlesById.remove(id);
        if (old != null) {
            try {
                XposedInterface.HookHandle replaced = old.replaceHook(hooker);
                handledOldHandles.add(old);
                return replaced;
            } catch (Throwable t) {
                hookFail("replaceHook " + id + " (falling back to re-hook)", t);
                try {
                    old.unhook();
                } catch (Throwable ignored) {
                }
                handledOldHandles.add(old);
            }
        }
        return hookClassInitializer(clazz).setId(id).intercept(hooker);
    }

    /** 反优化指定类中按方法名匹配的 caller 方法,防止 ART 将被 Hook 的极短方法内联。 */
    private int deoptimizeCallers(Class<?> clazz, String... methodNames) {
        if (clazz == null) return 0;
        int count = 0;
        for (Method m : clazz.getDeclaredMethods()) {
            String name = m.getName();
            for (String target : methodNames) {
                if (name.equals(target)) {
                    try {
                        if (deoptimize(m)) count++;
                    } catch (Throwable ignored) {
                    }
                    break;
                }
            }
        }
        return count;
    }

    /**
     * 扫描 {@code outer} 的成员内部类与匿名内部类({@code Outer$1..Outer$N},传 {@code initialize=false}
     * 不触发 {@code <clinit>}),对实现/继承 {@code ifaceOrSuper}(传 null 则不限类型)的类中匹配
     * {@code methodName}(及可选 {@code paramTypes})的方法执行 {@code deoptimize}。
     */
    private int deoptimizeInnerClassMethod(Class<?> outer, Class<?> ifaceOrSuper,
                                           String methodName, Class<?>... paramTypes) {
        if (outer == null) return 0;
        int count = 0;
        Set<Class<?>> candidates = Collections.newSetFromMap(new IdentityHashMap<>());
        try {
            Collections.addAll(candidates, outer.getDeclaredClasses());
        } catch (Throwable ignored) {
        }
        ClassLoader cl = outer.getClassLoader();
        String prefix = outer.getName() + "$";
        int consecutiveMisses = 0;
        for (int i = 1; i <= 128 && consecutiveMisses < 5; i++) {
            try {
                Class<?> inner = Class.forName(prefix + i, false, cl);
                candidates.add(inner);
                consecutiveMisses = 0;
            } catch (Throwable ignored) {
                consecutiveMisses++;
            }
        }
        for (Class<?> inner : candidates) {
            if (ifaceOrSuper != null && !ifaceOrSuper.isAssignableFrom(inner)) {
                continue;
            }
            try {
                if (paramTypes != null && paramTypes.length > 0) {
                    Method m = findMethod(inner, methodName, paramTypes);
                    if (m != null && deoptimize(m)) count++;
                } else {
                    for (Method m : inner.getDeclaredMethods()) {
                        if (m.getName().equals(methodName)) {
                            m.setAccessible(true);
                            if (deoptimize(m)) count++;
                        }
                    }
                }
            } catch (Throwable ignored) {
            }
        }
        return count;
    }

    private void hookOk(String what) {
        log(Log.INFO, TAG, "[OK] hooked " + what);
    }

    private void hookFail(String what, Throwable t) {
        log(Log.ERROR, TAG, "[FAIL] " + what + " -> " + t.getClass().getSimpleName() + ": " + t.getMessage(), t);
    }

    private static boolean isGmsCallee(Object callee) {
        return GMS_PACKAGE_NAME.equals(callee) || GMS_PERSISTENT_PROCESS_NAME.equals(callee);
    }

    /** 判断 action 是否为 FCM 推送/重连相关(c2dm、MESSAGING_EVENT 或 4 个重连广播)。 */
    private static boolean isFcmAction(String action) {
        return ACTION_REMOTE_INTENT.equals(action)
                || ACTION_MESSAGING_EVENT.equals(action)
                || CN_DEFER_BROADCAST.contains(action);
    }

    private static boolean isFcmIntent(Object arg) {
        if (!(arg instanceof Intent intent)) return false;
        String action = intent.getAction();
        return ACTION_REMOTE_INTENT.equals(action) || ACTION_MESSAGING_EVENT.equals(action);
    }

    /**
     * 判断对象是否为 GMS 发出的 c2dm BroadcastRecord。
     * 调用前应确保 obj 确为 BroadcastRecord 实例,避免热路径触发反射异常。
     */
    private static boolean isGmsC2dmRecord(Object obj, Field intentField, Field callerField) {
        if (obj == null) return false;
        Object intent;
        Object caller;
        if (intentField != null) {
            try {
                intent = intentField.get(obj);
            } catch (Throwable t) {
                return false;
            }
            caller = fieldValue(callerField, obj, "callerPackage", "callerPkg", "callingPackage");
        } else {
            intent = getFieldValue(obj, "intent");
            caller = getFieldValue(obj, "callerPackage", "callerPkg", "callingPackage");
        }
        return intent instanceof Intent it
                && ACTION_REMOTE_INTENT.equals(it.getAction())
                && isGmsCallee(caller);
    }

    private static Object fieldValue(Field field, Object obj, String... fallbackNames) {
        if (field != null) {
            try {
                return field.get(obj);
            } catch (Throwable ignored) {
            }
        }
        return getFieldValue(obj, fallbackNames);
    }

    /**
     * 调用方已持有 {@code col} 锁时,向 String 集合增/删目标元素。
     * 类型校验遍历寻找首个非 null 元素;删除时清理全部重复项。
     */
    @SuppressWarnings("unchecked")
    private static boolean patchStringCollectionUnlocked(Collection<?> col, String value, boolean add) {
        for (Object item : col) {
            if (item != null) {
                if (!(item instanceof String)) return false;
                break;
            }
        }
        Collection<String> strCol = (Collection<String>) col;
        if (add) {
            if (strCol.contains(value)) return false;
            return strCol.add(value);
        }
        boolean changed = false;
        while (strCol.remove(value)) {
            changed = true;
        }
        return changed;
    }

    /** 线程安全地向 String 集合增/删目标元素,返回集合是否发生了实际变更。 */
    private static boolean patchStringCollection(Object obj, String value, boolean add) {
        if (!(obj instanceof Collection<?> col)) return false;
        synchronized (col) {
            return patchStringCollectionUnlocked(col, value, add);
        }
    }

    /** 把所有 Boolean 参数强制置 false。 */
    private static void forceBooleanArgsFalse(Object[] args) {
        for (int i = 0; i < args.length; i++) {
            if (args[i] instanceof Boolean) {
                args[i] = Boolean.FALSE;
            }
        }
    }

    // ---------------- 生命周期 ----------------

    @Override
    public void onSystemServerStarting(@NonNull SystemServerStartingParam param) {
        var classLoader = param.getClassLoader();
        this.savedState = new Object[]{"system", classLoader};
        this.isHotReload = false;
        log(Log.INFO, TAG, "[LOAD] HyperFCM A17 v2.0.0 loading in system_server, api=" + getApiVersion());
        try {
            hookSystemServer(classLoader);
        } catch (Throwable tr) {
            hookFail("SystemServer", tr);
        }
    }

    private void hookSystemServer(ClassLoader classLoader) {
        runHook("GreezeManagerService", () -> hookGreezeManagerService(classLoader));
        runHook("AurogonImmobulusMode", () -> hookAurogonImmobulusMode(classLoader));
        runHook("DomesticPolicyManager", () -> hookDomesticPolicyManager(classLoader));
        runHook("ListAppsManager", () -> hookListAppsManager(classLoader));
        runHook("AutoStartChecks", () -> hookAutoStartChecks(classLoader));
        runHook("ProcessPolicy", () -> hookProcessPolicy(classLoader));
        runHook("AwareResourceControl", () -> hookAwareResourceControl(classLoader));
        runHook("MiuiNetworkPolicyManagerService", () -> hookSleepModeNetworkPolicy(classLoader));
        runHook("ActivityManagerService", () -> hookActivityManagerService(classLoader));
    }

    @Override
    public void onPackageReady(@NonNull PackageReadyParam param) {
        if (!param.isFirstPackage()) return;
        var packageName = param.getPackageName();
        var classLoader = param.getClassLoader();
        this.savedState = new Object[]{packageName, classLoader};
        this.isHotReload = false;
        try {
            hookPackage(packageName, classLoader);
        } catch (Throwable tr) {
            hookFail("package " + packageName, tr);
        }
    }

    private void hookPackage(String packageName, ClassLoader classLoader) {
        if ("com.miui.powerkeeper".equals(packageName)) {
            runHook("StandbyNetworkExemption", () -> hookStandbyNetworkExemption(classLoader));
            runHook("PhoneSleepModeController", () -> hookSleepModeWhitelist(classLoader));
            runHook("GlobalFeatureConfigureHelper", () -> hookGlobalFeatureConfigureHelper(classLoader));
        }
    }

    @FunctionalInterface
    private interface ThrowingRunnable {
        void run() throws Throwable;
    }

    private void runHook(String name, ThrowingRunnable task) {
        try {
            task.run();
        } catch (Throwable t) {
            hookFail(name, t);
        }
    }

    // ---------------- 热重载 ----------------

    @Override
    public boolean onHotReloading(@NonNull HotReloadingParam param) {
        param.setSavedInstanceState(this.savedState);
        return true;
    }

    @Override
    public void onHotReloaded(@NonNull HotReloadedParam param) {
        if (!(param.getSavedInstanceState() instanceof Object[] state)
                || state.length < 2
                || !(state[0] instanceof String packageName)
                || !(state[1] instanceof ClassLoader classLoader)) {
            hookFail("Hot reload aborted: invalid savedInstanceState (preserving old hooks)",
                    new IllegalStateException("savedState=" + param.getSavedInstanceState()));
            return;
        }

        this.savedState = state;
        this.isHotReload = true;
        oldHandlesById.clear();
        handledOldHandles.clear();

        List<XposedInterface.HookHandle> oldList = param.getOldHookHandles();
        for (XposedInterface.HookHandle h : oldList) {
            String id = h.getId();
            if (id != null && !oldHandlesById.containsKey(id)) {
                oldHandlesById.put(id, h);
            }
        }

        try {
            if (param.isSystemServer()) {
                hookSystemServer(classLoader);
            } else {
                hookPackage(packageName, classLoader);
            }
        } catch (Throwable tr) {
            hookFail("Hot reload", tr);
        } finally {
            // 仅卸载本次未被 replaceHook 接管的旧句柄
            int unhooked = 0;
            for (XposedInterface.HookHandle h : oldList) {
                if (!handledOldHandles.contains(h)) {
                    try {
                        h.unhook();
                        unhooked++;
                    } catch (Throwable ignored) {
                    }
                }
            }
            log(Log.INFO, TAG, "[RELOAD] replaced=" + handledOldHandles.size()
                    + ", unhooked=" + unhooked + " (" + packageName + ")");
            oldHandlesById.clear();
            handledOldHandles.clear();
            this.isHotReload = false;
        }
    }

    // ---------------- system_server:GreezeManagerService ----------------

    private void hookGreezeManagerService(ClassLoader classLoader) {
        var GreezeManagerServiceClass = findClass(classLoader,
                "com.miui.server.greeze.GreezeManagerService");
        if (GreezeManagerServiceClass == null) {
            hookFail("GreezeManagerService class", new ClassNotFoundException("class not found"));
            return;
        }

        // 0) 构造器完成后关闭 GMS 限制总开关(同时阻断 updateGmsNetStatus 与 MSG_GMS_MULTI_USER_LIMIT)
        final Field gmsLimitField = findField(GreezeManagerServiceClass,
                "mGmsLimitEnabled", "mGmsLimitEnable", "mGmsLimit");
        if (gmsLimitField != null) {
            for (Constructor<?> ctor : GreezeManagerServiceClass.getDeclaredConstructors()) {
                installHook(ctor, chain -> {
                    try {
                        return chain.proceed();
                    } finally {
                        try {
                            gmsLimitField.setBoolean(chain.getThisObject(), false);
                            hookOk("GreezeManagerService.mGmsLimitEnabled=false");
                        } catch (Throwable e) {
                            hookFail("GreezeManagerService.mGmsLimitEnabled", e);
                        }
                    }
                });
            }
        }

        // 1) isAllowBroadcast(callerUid, callerPkgName, calleeUid, calleePkgName, action)
        //    安装期按参数个数分流,热路径直接 getArg(i) 避免每次调用 chain.getArgs() 分配列表。
        final Method isAllowBroadcast = findMethodLoose(GreezeManagerServiceClass, 5, "isAllowBroadcast");
        if (isAllowBroadcast != null) {
            if (isAllowBroadcast.getParameterCount() >= 5) {
                installHook(isAllowBroadcast, chain -> {
                    if (chain.getArg(4) instanceof String action) {
                        if (ACTION_REMOTE_INTENT.equals(action)) {
                            if (isGmsCallee(chain.getArg(1)) || isGmsCallee(chain.getArg(3))) {
                                return true;
                            }
                        } else if (CN_DEFER_BROADCAST.contains(action) && isGmsCallee(chain.getArg(3))) {
                            return true;
                        }
                    }
                    return chain.proceed();
                });
            } else {
                installHook(isAllowBroadcast, chain -> {
                    boolean hasGms = false;
                    boolean hasFcmAct = false;
                    for (Object a : chain.getArgs()) {
                        if (a instanceof String s) {
                            if (isGmsCallee(s)) hasGms = true;
                            else if (ACTION_REMOTE_INTENT.equals(s) || CN_DEFER_BROADCAST.contains(s)) {
                                hasFcmAct = true;
                            }
                        }
                    }
                    return (hasGms && hasFcmAct) ? true : chain.proceed();
                });
            }
            hookOk("GreezeManagerService." + isAllowBroadcast.getName());
        } else {
            hookFail("GreezeManagerService.isAllowBroadcast", new NoSuchMethodException("isAllowBroadcast"));
        }

        // 2) updateGmsNetStatus(boolean):低频双保险,避免向 Handler 投递无效限制任务
        final Method updateGmsNetStatus = findMethodLoose(GreezeManagerServiceClass, 1, "updateGmsNetStatus");
        if (updateGmsNetStatus != null) {
            if (updateGmsNetStatus.getParameterCount() == 1
                    && (updateGmsNetStatus.getParameterTypes()[0] == boolean.class
                    || updateGmsNetStatus.getParameterTypes()[0] == Boolean.class)) {
                installHook(updateGmsNetStatus, chain -> {
                    if (Boolean.TRUE.equals(chain.getArg(0))) {
                        return chain.proceed(new Object[]{Boolean.FALSE});
                    }
                    return chain.proceed();
                });
            } else {
                installHook(updateGmsNetStatus, chain -> {
                    var args = chain.getArgs().toArray();
                    forceBooleanArgsFalse(args);
                    return chain.proceed(args);
                });
            }
            hookOk("GreezeManagerService." + updateGmsNetStatus.getName());
        } else {
            hookFail("GreezeManagerService.updateGmsNetStatus", new NoSuchMethodException("updateGmsNetStatus"));
        }

        // 3) checkImmobulusModeRestrict(String targetPkgName, String action):
        //    LaunchMode 下 FCM 广播返回 false,确保系统继续执行 thawUidAsync 解冻目标应用。
        final Method checkRestrict = findMethodLoose(GreezeManagerServiceClass, 2, "checkImmobulusModeRestrict");
        if (checkRestrict != null) {
            if (checkRestrict.getParameterCount() == 2) {
                installHook(checkRestrict, chain -> {
                    if (chain.getArg(1) instanceof String action && isFcmAction(action)) {
                        return false;
                    }
                    return chain.proceed();
                });
            } else {
                installHook(checkRestrict, chain -> {
                    for (Object a : chain.getArgs()) {
                        if (a instanceof String s && isFcmAction(s)) {
                            return false;
                        }
                    }
                    return chain.proceed();
                });
            }
            int deopt = deoptimizeCallers(GreezeManagerServiceClass, "isRestrictReceiver");
            hookOk("GreezeManagerService." + checkRestrict.getName() + " (deopt callers=" + deopt + ")");
        } else {
            hookFail("GreezeManagerService.checkImmobulusModeRestrict",
                    new NoSuchMethodException("checkImmobulusModeRestrict"));
        }
    }

    // ---------------- system_server:AurogonImmobulusMode ----------------

    private void hookAurogonImmobulusMode(ClassLoader classLoader) {
        var AurogonClass = findClass(classLoader, "com.miui.server.greeze.AurogonImmobulusMode");
        if (AurogonClass == null) {
            hookFail("AurogonImmobulusMode class", new ClassNotFoundException("class not found"));
            return;
        }

        final Method transferLocalAllowList = findMethodLoose(AurogonClass, 1, "TransfermLocalAllowList");
        final var transferInvoker = transferLocalAllowList == null ? null : getInvoker(transferLocalAllowList);
        final Field mAllowListField = findField(AurogonClass, "mAllowList");
        final Field mAllowUidListField = findField(AurogonClass, "mAllowUidList");
        final Field mNoRestrictAppSetField = findField(AurogonClass, "mNoRestrictAppSet");
        final Field mPmField = findField(AurogonClass, "mPm");

        XposedInterface.Hooker ensureGmsAllowed = chain -> {
            Object result = chain.proceed();
            addGmsToAurogonExemption(chain.getThisObject(), mAllowListField, mAllowUidListField,
                    mNoRestrictAppSetField, mPmField, transferInvoker);
            return result;
        };

        // 1) init(Context, HandlerThread, GreezeManagerService):此时 mPm 与 mLocalAllowList 均已就绪
        Method initMethod = findMethodLoose(AurogonClass, 3, "init");
        if (initMethod != null) {
            installHook(initMethod, ensureGmsAllowed);
            hookOk("AurogonImmobulusMode." + initMethod.getName());
        } else {
            for (Constructor<?> ctor : AurogonClass.getDeclaredConstructors()) {
                installHook(ctor, ensureGmsAllowed);
            }
            hookOk("AurogonImmobulusMode constructors fallback x"
                    + AurogonClass.getDeclaredConstructors().length);
        }

        // 2) 云端白名单刷新后补加
        Method updateCloudMethod = findMethodByName(AurogonClass, "updateCloudAllowList");
        if (updateCloudMethod != null) {
            installHook(updateCloudMethod, ensureGmsAllowed);
            hookOk("AurogonImmobulusMode.updateCloudAllowList");
        }

        // 3) Settings(MILLET_NO_RESTRICT_APP) 变化清空重建 mNoRestrictAppSet 后补加
        Method getNoRestrictMethod = findMethodByName(AurogonClass, "getNoRestrictApps");
        if (getNoRestrictMethod != null) {
            installHook(getNoRestrictMethod, ensureGmsAllowed);
            hookOk("AurogonImmobulusMode.getNoRestrictApps");
        }

        // 4) D02(4.0.8.0) 睡眠模式冻结回归修复:isNoRestrictFreezeable(String, int) 对 GMS 恒返回 false
        Method isNoRestrictFreezeable = findMethodLoose(AurogonClass, 2, "isNoRestrictFreezeable");
        if (isNoRestrictFreezeable != null) {
            final int pkgIdx = findArgIndex(isNoRestrictFreezeable, String.class);
            if (pkgIdx >= 0) {
                installHook(isNoRestrictFreezeable, chain -> {
                    if (GMS_PACKAGE_NAME.equals(chain.getArg(pkgIdx))) {
                        return false;
                    }
                    return chain.proceed();
                });
            } else {
                installHook(isNoRestrictFreezeable, chain -> {
                    for (Object a : chain.getArgs()) {
                        if (GMS_PACKAGE_NAME.equals(a)) return false;
                    }
                    return chain.proceed();
                });
            }
            Class<?> filterMgrClass = findClass(classLoader, "com.miui.server.greeze.AurogonFilterManager");
            int deopt = deoptimizeCallers(filterMgrClass, "filter");
            hookOk("AurogonImmobulusMode." + isNoRestrictFreezeable.getName() + " (deopt callers=" + deopt + ")");
        }
    }

    /**
     * 把 GMS 补加进 Aurogon 白名单(mAllowList)与 QuickFreeze 豁免集合(mNoRestrictAppSet)。
     * 对 mAllowList 的修改与 TransfermLocalAllowList 同步在同一把 {@code synchronized (allowList)}
     * 锁内完成,与原生 {@code updateCloudAllowList()} 保持一致。
     */
    private void addGmsToAurogonExemption(Object target, Field mAllowListField, Field mAllowUidListField,
                                          Field mNoRestrictAppSetField, Field mPmField,
                                          XposedInterface.Invoker<?, Method> transferInvoker) {
        try {
            if (mAllowListField != null && mAllowListField.get(target) instanceof Collection<?> allowList) {
                boolean added;
                boolean synced = false;
                Object pmObj = mPmField == null ? null : mPmField.get(target);
                int gmsAppId = resolveSysGmsAppId(pmObj instanceof PackageManager pm ? pm : null);

                synchronized (allowList) {
                    added = patchStringCollectionUnlocked(allowList, GMS_PACKAGE_NAME, true);
                    boolean needSync = added;
                    if (!needSync && mAllowUidListField != null
                            && mAllowUidListField.get(target) instanceof Collection<?> uids) {
                        if (uids.isEmpty()) {
                            needSync = true;
                        } else if (gmsAppId > 0) {
                            boolean foundGmsUid = false;
                            for (Object u : uids) {
                                if (u instanceof Integer iv && (iv % PER_USER_RANGE) == gmsAppId) {
                                    foundGmsUid = true;
                                    break;
                                }
                            }
                            if (!foundGmsUid) needSync = true;
                        }
                    }
                    boolean pmReady = mPmField == null || pmObj != null;
                    if (transferInvoker != null && pmReady && needSync) {
                        transferInvoker.invoke(target, allowList);
                        synced = true;
                    }
                }
                if (added) {
                    hookOk("AurogonImmobulusMode.mAllowList + GMS");
                }
                if (synced && added) {
                    hookOk("AurogonImmobulusMode.TransfermLocalAllowList synced");
                }
            }
        } catch (Throwable e) {
            hookFail("AurogonImmobulusMode.mAllowList", e);
        }
        try {
            if (mNoRestrictAppSetField != null
                    && patchStringCollection(mNoRestrictAppSetField.get(target), GMS_PACKAGE_NAME, true)) {
                hookOk("AurogonImmobulusMode.mNoRestrictAppSet + GMS");
            }
        } catch (Throwable e) {
            hookFail("AurogonImmobulusMode.mNoRestrictAppSet", e);
        }
    }

    // ---------------- system_server:DomesticPolicyManager ----------------

    private static boolean clearCnDeferBroadcast(Field deferListField) {
        if (deferListField == null) return false;
        try {
            if (deferListField.get(null) instanceof Collection<?> list) {
                synchronized (list) {
                    list.removeAll(CN_DEFER_BROADCAST);
                }
                return true;
            }
        } catch (Throwable ignored) {
        }
        return false;
    }

    private void installDeferBroadcastFallback(Class<?> domesticClass) {
        final Method deferBroadcast = findMethodLoose(domesticClass, 1, "deferBroadcast");
        if (deferBroadcast != null) {
            installHook(deferBroadcast, chain -> false);
            hookOk("DomesticPolicyManager." + deferBroadcast.getName() + " (fallback)");
        } else {
            hookFail("DomesticPolicyManager.deferBroadcast", new NoSuchMethodException("deferBroadcast"));
        }
    }

    /**
     * 国内策略广播延迟链为单入口嵌套:isAllowBroadcast → deferBroadcastForMiui →
     * DomesticPolicyManager.deferBroadcast(action) → CN_DEFER_BROADCAST.contains(action)。
     *
     * <p>冷启动阶段绝不调用 {@code deferListField.get(null)} 以免提前触发
     * {@code DomesticPolicyManager.<clinit>}(及其中的 {@code HyperOSCustFeatureResolve});
     * 改为通过 API 102 {@code hookClassInitializer} 在 {@code <clinit>} 正常完成后清理。
     * 热重载阶段系统早已完成初始化,直接清理静态集合即可;若集合不可变则自动回退 Hook {@code deferBroadcast}。
     */
    private void hookDomesticPolicyManager(ClassLoader classLoader) {
        var DomesticClass = findClass(classLoader, "com.miui.server.greeze.DomesticPolicyManager");
        if (DomesticClass == null) {
            hookFail("DomesticPolicyManager class", new ClassNotFoundException("class not found"));
            return;
        }
        final Field deferListField = findField(DomesticClass, "CN_DEFER_BROADCAST");

        // 热重载阶段:系统早已初始化完成,直接清理静态字段(零 Hook)
        if (isHotReload) {
            if (clearCnDeferBroadcast(deferListField)) {
                hookOk("DomesticPolicyManager.CN_DEFER_BROADCAST cleared (hot-reload, zero-hook)");
            } else {
                installDeferBroadcastFallback(DomesticClass);
            }
            return;
        }

        // 冷启动阶段:绝不提前触发 <clinit>,优先使用 API 102 hookClassInitializer 延迟清理
        if (deferListField != null && getApiVersion() >= 102) {
            try {
                installClassInitHook(DomesticClass, chain -> {
                    Object res = chain.proceed();
                    if (clearCnDeferBroadcast(deferListField)) {
                        hookOk("DomesticPolicyManager.CN_DEFER_BROADCAST cleared (clinit)");
                    } else {
                        installDeferBroadcastFallback(DomesticClass);
                    }
                    return res;
                });
                hookOk("DomesticPolicyManager.<clinit> watcher");
                return;
            } catch (Throwable t) {
                hookFail("DomesticPolicyManager.hookClassInitializer (falling back to ctor)", t);
            }
        }

        // API < 102 或 hookClassInitializer 不可用时:挂钩构造器在首次实例化后清理
        Constructor<?>[] ctors = DomesticClass.getDeclaredConstructors();
        if (deferListField != null && ctors.length > 0) {
            final AtomicBoolean cleared = new AtomicBoolean(false);
            for (Constructor<?> ctor : ctors) {
                installHook(ctor, chain -> {
                    try {
                        return chain.proceed();
                    } finally {
                        if (cleared.compareAndSet(false, true)) {
                            if (clearCnDeferBroadcast(deferListField)) {
                                hookOk("DomesticPolicyManager.CN_DEFER_BROADCAST cleared (ctor)");
                            } else {
                                installDeferBroadcastFallback(DomesticClass);
                            }
                        }
                    }
                });
            }
            hookOk("DomesticPolicyManager constructors watcher x" + ctors.length);
            return;
        }

        installDeferBroadcastFallback(DomesticClass);
    }

    // ---------------- system_server:ListAppsManager ----------------

    private void hookListAppsManager(ClassLoader classLoader) {
        var ListAppsManagerClass = findClass(classLoader,
                "com.miui.server.greeze.power.ListAppsManager");
        if (ListAppsManagerClass == null) {
            hookFail("ListAppsManager class", new ClassNotFoundException("class not found"));
            return;
        }
        // HyperOS 4:字段全部 static 且非 final(SYSTEM_BLACK_LIST / USE_DATA_WHITE_LIST / D02 NO_RESTRICT_CTRL_WHITE_LIST)
        final Field systemBlackField = findField(ListAppsManagerClass, "SYSTEM_BLACK_LIST", "mSystemBlackList");
        final Field useDataWhiteField = findField(ListAppsManagerClass, "USE_DATA_WHITE_LIST", "mUseDataWhiteList");
        final Field noRestrictWhiteField = findField(ListAppsManagerClass, "NO_RESTRICT_CTRL_WHITE_LIST");

        // 仅在热重载时于安装期检查并写时复制修补已填充的静态集合;
        // 冷启动阶段不触碰静态字段,由构造器 Hook 在系统初始化完数组后安全修补。
        if (isHotReload) {
            patchListAppsFields(null, systemBlackField, useDataWhiteField, noRestrictWhiteField, true);
        }

        for (Constructor<?> ctor : ListAppsManagerClass.getDeclaredConstructors()) {
            installHook(ctor, chain -> {
                try {
                    return chain.proceed();
                } finally {
                    patchListAppsFields(chain.getThisObject(), systemBlackField, useDataWhiteField,
                            noRestrictWhiteField, false);
                }
            });
        }
        hookOk("ListAppsManager constructors x" + ListAppsManagerClass.getDeclaredConstructors().length);
    }

    private void patchListAppsFields(Object target, Field systemBlackField, Field useDataWhiteField,
                                     Field noRestrictWhiteField, boolean hotReloadCow) {
        patchOneListAppsField(target, systemBlackField, "ListAppsManager.SYSTEM_BLACK_LIST",
                false, hotReloadCow);
        patchOneListAppsField(target, useDataWhiteField, "ListAppsManager.USE_DATA_WHITE_LIST",
                true, hotReloadCow);
        patchOneListAppsField(target, noRestrictWhiteField, "ListAppsManager.NO_RESTRICT_CTRL_WHITE_LIST",
                true, hotReloadCow);
    }

    /**
     * 修补单个 ListAppsManager 集合字段:
     * <ul>
     *   <li>兼容静态字段与旧版实例字段回退(非静态字段在 {@code target == null} 时跳过,避免 NPE);</li>
     *   <li>热重载路径({@code hotReloadCow == true})先只读检查,确需修改时采用写时复制(Copy-on-Write)
     *       原子替换静态引用,避免原位修改并发读写中的非线程安全 {@code HashSet}/{@code ArrayList}。</li>
     * </ul>
     */
    @SuppressWarnings("unchecked")
    private void patchOneListAppsField(Object target, Field field, String label,
                                       boolean add, boolean hotReloadCow) {
        if (field == null) return;
        boolean isStatic = Modifier.isStatic(field.getModifiers());
        if (!isStatic && target == null) return;
        try {
            Object val = field.get(isStatic ? null : target);
            if (!(val instanceof Collection<?> col)) return;
            if (hotReloadCow) {
                if (col.isEmpty()) return;
                boolean alreadySatisfied = add
                        ? col.contains(GMS_PACKAGE_NAME)
                        : !col.contains(GMS_PACKAGE_NAME);
                if (alreadySatisfied) return;
                if (isStatic && !Modifier.isFinal(field.getModifiers())) {
                    Collection<String> copy;
                    if (col instanceof Set<?>) {
                        copy = new HashSet<>((Collection<String>) col);
                    } else if (col instanceof List<?>) {
                        copy = new ArrayList<>((Collection<String>) col);
                    } else {
                        copy = null;
                    }
                    if (copy != null && patchStringCollectionUnlocked(copy, GMS_PACKAGE_NAME, add)) {
                        field.set(null, copy);
                        hookOk(label + (add ? " + GMS (COW)" : " - GMS (COW)"));
                        return;
                    }
                }
            }
            if (patchStringCollection(col, GMS_PACKAGE_NAME, add)) {
                hookOk(label + (add ? " + GMS" : " - GMS"));
            }
        } catch (Throwable e) {
            hookFail(label, e);
        }
    }

    // ---------------- system_server:AwareResourceControl ----------------

    private void hookAwareResourceControl(ClassLoader classLoader) {
        var AwareClass = findClass(classLoader, "com.miui.server.greeze.power.AwareResourceControl");
        if (AwareClass == null) {
            hookFail("AwareResourceControl class", new ClassNotFoundException("class not found"));
            return;
        }
        final Field noNetworkField = findField(AwareClass, "mNoNetworkBlackUids", "mNoNetworkBlackList");
        for (Constructor<?> ctor : AwareClass.getDeclaredConstructors()) {
            installHook(ctor, chain -> {
                try {
                    return chain.proceed();
                } finally {
                    try {
                        if (noNetworkField != null
                                && patchStringCollection(noNetworkField.get(chain.getThisObject()),
                                GMS_PACKAGE_NAME, false)) {
                            hookOk("AwareResourceControl.mNoNetworkBlackUids - GMS");
                        }
                    } catch (Throwable e) {
                        hookFail("AwareResourceControl.mNoNetworkBlackUids", e);
                    }
                }
            });
        }
        hookOk("AwareResourceControl constructors x" + AwareClass.getDeclaredConstructors().length);
    }

    // ---------------- system_server:自启动检查(多代回退链) ----------------

    private void hookAutoStartChecks(ClassLoader classLoader) {
        final Class<?> broadcastRecordClass = findClass(classLoader, "com.android.server.am.BroadcastRecord");
        final Field brIntentField = broadcastRecordClass == null ? null : findField(broadcastRecordClass, "intent");
        final Field brCallerField = broadcastRecordClass == null ? null
                : findField(broadcastRecordClass, "callerPackage", "callerPkg", "callingPackage");

        String[] queueCandidates = {
                "com.android.server.am.BroadcastQueueModernStubImpl", // HyperOS 1.x~4.x(已确认存在)
                "com.android.server.am.BroadcastQueueImpl",           // MIUI 13
                "com.android.server.am.BroadcastQueueInjector",       // MIUI 12
                "com.android.server.am.BroadcastQueue",               // AOSP 17 新队列
                "com.android.server.am.BroadcastController",
        };
        Class<?> checkedClass = null;
        for (String name : queueCandidates) {
            Class<?> c = findClass(classLoader, name);
            if (c == null) continue;
            Method m = findMethodByName(c, "checkApplicationAutoStart");
            if (m == null) continue;
            checkedClass = c;
            // 安装期精确定位 BroadcastRecord 参数下标(通常为 1),彻底消除热路径反射异常。
            final int recordIdx = broadcastRecordClass == null ? -1 : findArgIndex(m, broadcastRecordClass);
            if (recordIdx >= 0) {
                installHook(m, chain -> {
                    if (isGmsC2dmRecord(chain.getArg(recordIdx), brIntentField, brCallerField)) {
                        return true;
                    }
                    return chain.proceed();
                });
            } else {
                installHook(m, chain -> {
                    for (Object a : chain.getArgs()) {
                        if ((broadcastRecordClass == null || broadcastRecordClass.isInstance(a))
                                && isGmsC2dmRecord(a, brIntentField, brCallerField)) {
                            return true;
                        }
                    }
                    return chain.proceed();
                });
            }
            hookOk(c.getName() + ".checkApplicationAutoStart"
                    + (recordIdx >= 0 ? " (record@" + recordIdx + ")" : ""));
            // 注意:不可 hook checkReceiverIfRestricted 返回 false —— 那样会跳过
            // isRestrictReceiver 内部的 thawUidAsync 解冻逻辑,导致冻结目标对广播无响应。
            break;
        }
        if (checkedClass == null) {
            hookFail("checkApplicationAutoStart", new ClassNotFoundException("no candidate queue class found"));
        }

        var AutoStartClass = findClass(classLoader, "com.android.server.am.AutoStartManagerServiceStubImpl");
        if (AutoStartClass != null) {
            // 3 参版仅转发至 4 参版,而 JobServiceContextImpl.checkIfCancelJob 直接调用 4 参版,
            // 优先 hook 4 参版即可同时覆盖全部路径。
            final Method m = findMethodLoose(AutoStartClass, 4, "isAllowStartService");
            if (m != null) {
                final int intentIdx = findArgIndex(m, Intent.class);
                if (intentIdx >= 0) {
                    installHook(m, chain -> {
                        if (isFcmIntent(chain.getArg(intentIdx))) {
                            return true;
                        }
                        return chain.proceed();
                    });
                } else {
                    installHook(m, chain -> {
                        for (Object a : chain.getArgs()) {
                            if (isFcmIntent(a)) return true;
                        }
                        return chain.proceed();
                    });
                }
                hookOk("AutoStartManagerServiceStubImpl." + m.getName()
                        + "(" + m.getParameterCount() + " params, intent@" + intentIdx + ")");
            }
        }
    }

    // ---------------- system_server:ProcessPolicy ----------------

    private void hookProcessPolicy(ClassLoader classLoader) {
        var ProcessPolicyClass = findClass(classLoader, "com.android.server.am.ProcessPolicy");
        if (ProcessPolicyClass == null) {
            hookFail("ProcessPolicy class", new ClassNotFoundException("ProcessPolicy not found"));
            return;
        }
        final Method getWhiteListMethod = findMethodLoose(ProcessPolicyClass, 1, "getWhiteList");
        if (getWhiteListMethod != null) {
            final int flagsIdx = findArgIndex(getWhiteListMethod, int.class);
            installHook(getWhiteListMethod, chain -> {
                var result = chain.proceed();
                int flags = 0;
                if (flagsIdx >= 0) {
                    if (chain.getArg(flagsIdx) instanceof Integer i) flags = i;
                } else {
                    for (Object a : chain.getArgs()) {
                        if (a instanceof Integer i2) {
                            flags = i2;
                            break;
                        }
                    }
                }
                if ((flags & 1) != 0 && result instanceof List<?>) {
                    @SuppressWarnings("unchecked")
                    var whiteList = (List<String>) result;
                    if (!whiteList.contains(GMS_PACKAGE_NAME)) whiteList.add(GMS_PACKAGE_NAME);
                    if (!whiteList.contains(GMS_PERSISTENT_PROCESS_NAME)) {
                        whiteList.add(GMS_PERSISTENT_PROCESS_NAME);
                    }
                }
                return result;
            });
            hookOk("ProcessPolicy." + getWhiteListMethod.getName());
        }
    }

    // ---------------- system_server:睡眠模式 eBPF 防火墙链 ----------------

    /** 缓存 system_server 侧的 GMS appId(uid % 100000,避免重复查 PackageManager)。 */
    private static volatile int sSysGmsAppId = -1;

    private static int resolveSysGmsAppId(PackageManager pm) {
        int appId = sSysGmsAppId;
        if (appId > 0 || pm == null) return appId;
        try {
            int gmsUid = pm.getApplicationInfo(GMS_PACKAGE_NAME, 0).uid;
            appId = gmsUid % PER_USER_RANGE;
            if (appId > 0) {
                sSysGmsAppId = appId;
            }
        } catch (Throwable ignored) {
        }
        return appId;
    }

    /**
     * 国行睡眠模式(23:00-07:00) + 地震预警开启时,MiuiNetworkPolicyManagerService 启用
     * BpfNetMaps.enableSleepModeChain(true) [bit 0x4000] 仅放行 mSleepModeWhitelistUids。
     * 在 setSleepModeWhitelistUidRules() 执行前将所有用户(含分身)下的 GMS UID 补入白名单集合,
     * 退出睡眠或亮屏时由原 clearSleepModeWhitelistUidRules() 自动清理,不留脏规则。
     */
    private void hookSleepModeNetworkPolicy(ClassLoader classLoader) {
        var NetPolicyClass = findClass(classLoader,
                "com.android.server.net.MiuiNetworkPolicyManagerService");
        if (NetPolicyClass == null) {
            hookFail("MiuiNetworkPolicyManagerService class", new ClassNotFoundException("class not found"));
            return;
        }
        final Field whitelistUidsField = findField(NetPolicyClass, "mSleepModeWhitelistUids");
        final Field contextField = findField(NetPolicyClass, "mContext");
        final Field userManagerField = findField(NetPolicyClass, "mUserManager");
        final Class<?> userManagerClass = findClass(classLoader, "android.os.UserManager");
        final Method getUsersMethod = userManagerClass == null ? null : findMethod(userManagerClass, 0, "getUsers");

        Method setRulesMethod = findMethodLoose(NetPolicyClass, 0, "setSleepModeWhitelistUidRules");
        if (setRulesMethod == null) {
            hookFail("MiuiNetworkPolicyManagerService.setSleepModeWhitelistUidRules",
                    new NoSuchMethodException("setSleepModeWhitelistUidRules"));
            return;
        }

        installHook(setRulesMethod, chain -> {
            try {
                Object self = chain.getThisObject();
                if (whitelistUidsField != null && contextField != null
                        && whitelistUidsField.get(self) instanceof Set<?> rawSet
                        && contextField.get(self) instanceof Context ctx) {
                    @SuppressWarnings("unchecked")
                    Set<Integer> uidSet = (Set<Integer>) rawSet;
                    int appId = resolveSysGmsAppId(ctx.getPackageManager());
                    if (appId > 0) {
                        boolean resolvedUsers = false;
                        boolean addedAny = false;
                        Object um = userManagerField == null ? null : userManagerField.get(self);
                        if (um != null && getUsersMethod != null
                                && getUsersMethod.invoke(um) instanceof List<?> users) {
                            for (Object userInfo : users) {
                                if (getFieldValue(userInfo, "id") instanceof Integer userId) {
                                    resolvedUsers = true;
                                    if (uidSet.add(userId * PER_USER_RANGE + appId)) {
                                        addedAny = true;
                                    }
                                }
                            }
                        }
                        if (!resolvedUsers && uidSet.add(appId)) {
                            addedAny = true;
                        }
                        if (addedAny) {
                            hookOk("SleepModeNet: GMS UID added to mSleepModeWhitelistUids (appId=" + appId + ")");
                        }
                    }
                }
            } catch (Throwable e) {
                hookFail("SleepModeNet whitelist inject", e);
            }
            return chain.proceed();
        });
        int deopt = deoptimizeInnerClassMethod(NetPolicyClass, BroadcastReceiver.class,
                "onReceive", Context.class, Intent.class);
        hookOk("MiuiNetworkPolicyManagerService." + setRulesMethod.getName()
                + " (deopt receivers=" + deopt + ")");
    }

    // ---------------- system_server:AMS 广播 ----------------

    /** 按目标 userId 缓存 PowerExemptionManager 实例,支持主用户与双开/工作资料跨用户豁免。 */
    private static final ConcurrentHashMap<Integer, Object> sPemByUser = new ConcurrentHashMap<>();

    private static Object getPowerExemptionManager(Constructor<?> pemCtor, Method createContextAsUser,
                                                   Context baseContext, int userId) throws Throwable {
        Object cached = sPemByUser.get(userId);
        if (cached != null) return cached;

        if (userId > 0 && createContextAsUser != null) {
            try {
                UserHandle uh = UserHandle.getUserHandleForUid(userId * PER_USER_RANGE);
                Object userCtx = createContextAsUser.invoke(baseContext, uh, 0);
                if (userCtx instanceof Context uc) {
                    Object mgr = pemCtor.newInstance(uc);
                    Object prev = sPemByUser.putIfAbsent(userId, mgr);
                    return prev != null ? prev : mgr;
                }
            } catch (Throwable ignored) {
                // 回退至 user 0 实例
            }
        }

        Object user0 = sPemByUser.get(0);
        if (user0 != null) return user0;
        Object mgr = pemCtor.newInstance(baseContext);
        Object prev = sPemByUser.putIfAbsent(0, mgr);
        return prev != null ? prev : mgr;
    }

    private void hookActivityManagerService(ClassLoader classLoader) throws NoSuchFieldException {
        var AmsClass = findClass(classLoader, "com.android.server.am.ActivityManagerService");
        if (AmsClass == null) {
            hookFail("ActivityManagerService class", new ClassNotFoundException("class not found"));
            return;
        }
        var mContextField = AmsClass.getDeclaredField("mContext");
        mContextField.setAccessible(true);
        var IApplicationThreadClass = findClass(classLoader, "android.app.IApplicationThread");
        var ProcessRecordClass = findClass(classLoader, "com.android.server.am.ProcessRecord");
        if (ProcessRecordClass == null) {
            hookFail("ProcessRecord class", new ClassNotFoundException("class not found"));
            return;
        }
        var infoField = ProcessRecordClass.getDeclaredField("info");
        infoField.setAccessible(true);

        Constructor<?> pemCtor = null;
        Method pemAddTempAllowList = null;
        Method createContextAsUser = null;
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
            try {
                Class<?> pemClass = findClass(classLoader, "android.os.PowerExemptionManager");
                if (pemClass != null) {
                    pemCtor = pemClass.getDeclaredConstructor(Context.class);
                    pemCtor.setAccessible(true);
                    pemAddTempAllowList = pemClass.getDeclaredMethod("addToTemporaryAllowList",
                            String.class, int.class, String.class, long.class);
                    pemAddTempAllowList.setAccessible(true);
                }
                createContextAsUser = findMethod(Context.class, "createContextAsUser",
                        UserHandle.class, int.class);
            } catch (Throwable e) {
                hookFail("PowerExemptionManager resolve", e);
            }
        }
        final Constructor<?> finalPemCtor = pemCtor;
        final Method finalPemAdd = pemAddTempAllowList;
        final Method finalCreateContextAsUser = createContextAsUser;

        Method broadcastMethod = findMethodWithMaxParams(AmsClass,
                "broadcastIntentWithFeature", "broadcastIntent");
        if (broadcastMethod == null) {
            hookFail("AMS broadcastIntentWithFeature/broadcastIntent",
                    new NoSuchMethodException("broadcastIntentWithFeature"));
            return;
        }
        final int intentArgIndex = findArgIndex(broadcastMethod, Intent.class);
        if (intentArgIndex < 0) {
            hookFail("AMS broadcast intent arg", new NoSuchMethodException("no Intent param"));
            return;
        }
        final int userIdIdx = findLastArgIndex(broadcastMethod, int.class);

        Method getRecordMethod = IApplicationThreadClass == null ? null
                : findMethodWithFirstParam(AmsClass, IApplicationThreadClass,
                "getRecordForAppLOSP", "getRecordForAppLocked");
        if (getRecordMethod == null) {
            getRecordMethod = findMethodByName(AmsClass, "getRecordForAppLOSP", "getRecordForAppLocked");
        }
        final var getRecordInvoker = getRecordMethod == null ? null : getInvoker(getRecordMethod);

        installHook(broadcastMethod, chain -> {
            if (chain.getArg(intentArgIndex) instanceof Intent intent
                    && ACTION_REMOTE_INTENT.equals(intent.getAction())
                    && getRecordInvoker != null) {
                boolean fromGms = false;
                try {
                    Object app = getRecordInvoker.invoke(chain.getThisObject(), chain.getArg(0));
                    if (app != null && infoField.get(app) instanceof ApplicationInfo info
                            && GMS_PACKAGE_NAME.equals(info.packageName)) {
                        fromGms = true;
                    }
                } catch (Throwable ignored) {
                }
                if (fromGms) {
                    String packageName = intent.getPackage();
                    if (packageName == null && intent.getComponent() != null) {
                        packageName = intent.getComponent().getPackageName();
                    }
                    if (finalPemCtor != null && finalPemAdd != null
                            && packageName != null
                            && mContextField.get(chain.getThisObject()) instanceof Context mContext) {
                        int userId = 0;
                        if (userIdIdx >= 0 && chain.getArg(userIdIdx) instanceof Integer u && u >= 0) {
                            userId = u;
                        }
                        long token = Binder.clearCallingIdentity();
                        try {
                            Object mgr = getPowerExemptionManager(finalPemCtor, finalCreateContextAsUser,
                                    mContext, userId);
                            if (mgr != null) {
                                finalPemAdd.invoke(mgr,
                                        packageName,
                                        102 /* PowerExemptionManager.REASON_PUSH_MESSAGING_OVER_QUOTA */,
                                        "GOOGLE_C2DM", 2000L);
                            }
                        } catch (Throwable e) {
                            hookFail("PowerExemptionManager(user=" + userId + ")", e);
                        } finally {
                            Binder.restoreCallingIdentity(token);
                        }
                    }
                    if ((intent.getFlags() & Intent.FLAG_INCLUDE_STOPPED_PACKAGES) == 0) {
                        intent.addFlags(Intent.FLAG_INCLUDE_STOPPED_PACKAGES);
                    }
                }
            }
            return chain.proceed();
        });
        hookOk("ActivityManagerService." + broadcastMethod.getName()
                + " (" + broadcastMethod.getParameterCount() + " params, intent@" + intentArgIndex
                + ", userId@" + userIdIdx + ")");
    }

    // ---------------- powerkeeper:AppStandby 限网豁免 ----------------

    /** GMS 的 appId(uid % 100000,懒解析并缓存,跨主用户/双开/工作资料统一生效)。 */
    private static volatile int sGmsAppId = -1;

    private static int resolveGmsAppId(Object holder) {
        int appId = sGmsAppId;
        if (appId > 0) return appId;
        // Controller.mContext 为 AppStandbyController 父类真实字段;
        // DeviceIdlePolicyHelper 的 Context 字段真实 DEX 名为 "c"(若未来被混淆改名则按 Context 类型兜底)。
        Object ctx = getFieldValue(holder, "mContext", "c");
        if (!(ctx instanceof Context)) {
            ctx = getFieldValueByType(holder, Context.class);
        }
        if (ctx instanceof Context c) {
            try {
                int uid = c.getPackageManager().getApplicationInfo(GMS_PACKAGE_NAME, 0).uid;
                appId = uid % PER_USER_RANGE;
                if (appId > 0) {
                    sGmsAppId = appId;
                }
            } catch (Throwable ignored) {
            }
        }
        return appId;
    }

    /**
     * PowerKeeper AppStandby 限网豁免(云控开启 mCloudRequiresMiuiStandbyEnable 时活跃):
     * <pre>
     * AppStandbyController.updateRuleForUidLocked(uid, rule=1)
     *   → setUidState(uid, allow=false)
     *     → DeviceIdlePolicyHelper.r(uid, disallow=true)
     *       → IUsageStatsManager.setAppInactive(pkg, true, userId)
     *         → 触发内核 STANDBY_MATCH / miui_standby 防火墙链限网
     * </pre>
     */
    private void hookStandbyNetworkExemption(ClassLoader classLoader) {
        var StandbyClass = findClass(classLoader,
                "com.miui.powerkeeper.controller.AppStandbyController");
        if (StandbyClass != null) {
            final Method updateRule = findMethodLoose(StandbyClass, 2, "updateRuleForUidLocked");
            if (updateRule != null) {
                installHook(updateRule, chain -> {
                    int uid = chain.getArg(0) instanceof Integer i ? i : -1;
                    if (uid > 0 && (uid % PER_USER_RANGE) == resolveGmsAppId(chain.getThisObject())
                            && chain.getArg(1) instanceof Integer rule && rule == 1) {
                        hookOk("StandbyRule: GMS 待机断网规则被豁免 (uid=" + uid + ")");
                        return chain.proceed(new Object[]{uid, 0});
                    }
                    return chain.proceed();
                });
                int deopt = deoptimizeCallers(StandbyClass, "onEnable", "onSetUidPolicy", "updateRuleForAllUids")
                        + deoptimizeInnerClassMethod(StandbyClass, null, "onAppRuleChange", int.class, int.class);
                hookOk("AppStandbyController." + updateRule.getName() + " (deopt callers=" + deopt + ")");
            } else {
                hookFail("AppStandbyController.updateRuleForUidLocked",
                        new NoSuchMethodException("updateRuleForUidLocked"));
            }
        }

        var HelperClass = findClass(classLoader, "com.miui.powerkeeper.DeviceIdlePolicyHelper");
        if (HelperClass != null) {
            Method disallowMethod = findMethod(HelperClass, "r", int.class, boolean.class);
            if (disallowMethod != null && disallowMethod.getReturnType() != void.class) {
                disallowMethod = null;
            }
            if (disallowMethod == null) {
                // 混淆名重排兜底:寻找唯一的 public void (int, boolean) 实例方法
                Method unique = null;
                int matches = 0;
                for (Method m : HelperClass.getDeclaredMethods()) {
                    int mods = m.getModifiers();
                    if (Modifier.isPublic(mods) && !Modifier.isStatic(mods)
                            && m.getReturnType() == void.class
                            && m.getParameterCount() == 2
                            && m.getParameterTypes()[0] == int.class
                            && m.getParameterTypes()[1] == boolean.class) {
                        unique = m;
                        matches++;
                    }
                }
                if (matches == 1) {
                    unique.setAccessible(true);
                    disallowMethod = unique;
                }
            }
            if (disallowMethod != null) {
                installHook(disallowMethod, chain -> {
                    int uid = chain.getArg(0) instanceof Integer i ? i : -1;
                    if (uid > 0 && Boolean.TRUE.equals(chain.getArg(1))
                            && (uid % PER_USER_RANGE) == resolveGmsAppId(chain.getThisObject())) {
                        hookOk("StandbyNet: GMS 断网下发被豁免 (uid=" + uid + ")");
                        return chain.proceed(new Object[]{uid, Boolean.FALSE});
                    }
                    return chain.proceed();
                });
                int deopt = deoptimizeCallers(StandbyClass, "setUidState");
                hookOk("DeviceIdlePolicyHelper." + disallowMethod.getName() + "(int,boolean) (deopt callers=" + deopt + ")");
            } else {
                hookFail("DeviceIdlePolicyHelper.r(int,boolean)",
                        new NoSuchMethodException("unique public void (int,boolean) not found"));
            }
        } else {
            hookFail("DeviceIdlePolicyHelper class", new ClassNotFoundException("DeviceIdlePolicyHelper not found"));
        }
    }

    // ---------------- powerkeeper:睡眠模式网络白名单 ----------------

    private void hookSleepModeWhitelist(ClassLoader classLoader) {
        var SleepModeClass = findClass(classLoader,
                "com.miui.powerkeeper.statemachine.PhoneSleepModeController");
        if (SleepModeClass == null) {
            hookFail("PhoneSleepModeController class", new ClassNotFoundException("class not found"));
            return;
        }
        Method getWhiteListMethod = findMethodLoose(SleepModeClass, 0,
                "getCloudAppsNetWhiteListOfEarthquakeWarn");
        if (getWhiteListMethod == null) {
            hookFail("PhoneSleepModeController.getCloudAppsNetWhiteListOfEarthquakeWarn",
                    new NoSuchMethodException("getCloudAppsNetWhiteListOfEarthquakeWarn"));
            return;
        }
        installHook(getWhiteListMethod, chain -> {
            Object result = chain.proceed();
            if (result instanceof String[] apps) {
                for (String app : apps) {
                    if (GMS_PACKAGE_NAME.equals(app)) {
                        return result;
                    }
                }
                String[] expanded = Arrays.copyOf(apps, apps.length + 1);
                expanded[apps.length] = GMS_PACKAGE_NAME;
                hookOk("PhoneSleepModeController: appended GMS to sleep network whitelist");
                return expanded;
            }
            return result;
        });
        int deopt = deoptimizeCallers(SleepModeClass, "whitelistCloudAppsForEarthquakeWarning");
        hookOk("PhoneSleepModeController." + getWhiteListMethod.getName() + " (deopt callers=" + deopt + ")");
    }

    // ---------------- powerkeeper:GlobalFeatureConfigureHelper ----------------

    private void hookGlobalFeatureConfigureHelper(ClassLoader classLoader) {
        var HelperClass = findClass(classLoader,
                "com.miui.powerkeeper.provider.GlobalFeatureConfigureHelper");
        if (HelperClass == null) {
            hookFail("GlobalFeatureConfigureHelper class", new ClassNotFoundException("class not found"));
            return;
        }
        // DEX 中存在 (Context) 与 (Bundle) 两个重载,PowerKeeperAppConfigure 业务调用全部使用 (Bundle);
        // 必须按 Bundle.class 精确匹配,避免 findMethodByName 误命中排在前面的 (Context) 重载。
        Method getDozeWhiteListAppsMethod = findMethod(HelperClass, "getDozeWhiteListApps", Bundle.class);
        if (getDozeWhiteListAppsMethod == null) {
            getDozeWhiteListAppsMethod = findMethodByName(HelperClass, "getDozeWhiteListApps");
        }
        if (getDozeWhiteListAppsMethod != null) {
            installHook(getDozeWhiteListAppsMethod, chain -> {
                var result = chain.proceed();
                if (result instanceof List<?>) {
                    @SuppressWarnings("unchecked")
                    var whiteList = (List<String>) result;
                    if (!whiteList.contains(GMS_PACKAGE_NAME)) {
                        whiteList.add(GMS_PACKAGE_NAME);
                    }
                }
                return result;
            });
            Class<?>[] pts = getDozeWhiteListAppsMethod.getParameterTypes();
            String sig = pts.length == 1 ? pts[0].getSimpleName() : (pts.length + " params");
            hookOk("GlobalFeatureConfigureHelper." + getDozeWhiteListAppsMethod.getName() + "(" + sig + ")");
        } else {
            hookFail("GlobalFeatureConfigureHelper.getDozeWhiteListApps",
                    new NoSuchMethodException("getDozeWhiteListApps"));
        }
    }

    // ---------------- 反射工具(找类 / 找方法 / 找字段) ----------------

    /** 依次尝试候选类名(不触发 {@code <clinit>}),返回第一个能加载的类;全部失败返回 null。 */
    private static Class<?> findClass(ClassLoader cl, String... candidates) {
        for (String name : candidates) {
            try {
                return Class.forName(name, false, cl);
            } catch (Throwable ignored) {
            }
        }
        return null;
    }

    /** 按精确方法名与参数类型查找。 */
    private static Method findMethod(Class<?> c, String name, Class<?>... paramTypes) {
        if (c == null) return null;
        try {
            Method m = c.getDeclaredMethod(name, paramTypes);
            m.setAccessible(true);
            return m;
        } catch (Throwable ignored) {
            return null;
        }
    }

    /** 按方法名 + 参数个数查找。 */
    private static Method findMethod(Class<?> c, int paramCount, String... names) {
        if (c == null) return null;
        for (String name : names) {
            for (Method m : c.getDeclaredMethods()) {
                if (m.getName().equals(name) && m.getParameterCount() == paramCount) {
                    m.setAccessible(true);
                    return m;
                }
            }
        }
        return null;
    }

    /** 按方法名查找(任意参数个数与类型),返回第一个匹配的方法。 */
    private static Method findMethodByName(Class<?> c, String... names) {
        if (c == null) return null;
        for (String name : names) {
            for (Method m : c.getDeclaredMethods()) {
                if (m.getName().equals(name)) {
                    m.setAccessible(true);
                    return m;
                }
            }
        }
        return null;
    }

    /** 先按"方法名 + 参数个数"查找,失败再按方法名模糊查找。 */
    private static Method findMethodLoose(Class<?> c, int paramCount, String... names) {
        Method m = findMethod(c, paramCount, names);
        return m != null ? m : findMethodByName(c, names);
    }

    /** 在重载中找参数个数最多的版本(用于 broadcastIntentWithFeature 等持续加参的方法)。 */
    private static Method findMethodWithMaxParams(Class<?> c, String... names) {
        Method best = null;
        if (c == null) return null;
        for (String name : names) {
            for (Method m : c.getDeclaredMethods()) {
                if (m.getName().equals(name)
                        && (best == null || m.getParameterCount() > best.getParameterCount())) {
                    best = m;
                }
            }
        }
        if (best != null) best.setAccessible(true);
        return best;
    }

    /** 在重载中找第一个参数类型为 {@code paramType} 的版本(用于 getRecordForAppLOSP 双重重载)。 */
    private static Method findMethodWithFirstParam(Class<?> c, Class<?> paramType, String... names) {
        if (c == null) return null;
        for (String name : names) {
            for (Method m : c.getDeclaredMethods()) {
                if (m.getName().equals(name) && m.getParameterCount() > 0
                        && m.getParameterTypes()[0] == paramType) {
                    m.setAccessible(true);
                    return m;
                }
            }
        }
        return null;
    }

    /** 返回方法参数列表中第一个类型为 {@code targetType} 的下标;没有则返回 -1。 */
    private static int findArgIndex(Method m, Class<?> targetType) {
        Class<?>[] types = m.getParameterTypes();
        for (int i = 0; i < types.length; i++) {
            if (types[i] == targetType) return i;
        }
        return -1;
    }

    /** 返回方法参数列表中最后一个类型为 {@code targetType} 的下标;没有则返回 -1。 */
    private static int findLastArgIndex(Method m, Class<?> targetType) {
        Class<?>[] types = m.getParameterTypes();
        for (int i = types.length - 1; i >= 0; i--) {
            if (types[i] == targetType) return i;
        }
        return -1;
    }

    /** 沿类层级向上查找字段(不取值),字段名按候选顺序尝试;失败返回 null。 */
    private static Field findField(Class<?> c, String... names) {
        for (Class<?> cur = c; cur != null; cur = cur.getSuperclass()) {
            for (String name : names) {
                try {
                    Field f = cur.getDeclaredField(name);
                    f.setAccessible(true);
                    return f;
                } catch (Throwable ignored) {
                }
            }
        }
        return null;
    }

    /** 沿类层级向上查找并读取字段值,失败返回 null。 */
    private static Object getFieldValue(Object obj, String... names) {
        if (obj == null) return null;
        Field f = findField(obj.getClass(), names);
        if (f == null) return null;
        try {
            return f.get(obj);
        } catch (Throwable ignored) {
            return null;
        }
    }

    /** 沿类层级向上按字段类型查找并读取首个非静态匹配字段的值(抗单字母混淆重命名)。 */
    private static Object getFieldValueByType(Object obj, Class<?> targetType) {
        if (obj == null || targetType == null) return null;
        for (Class<?> cur = obj.getClass(); cur != null; cur = cur.getSuperclass()) {
            for (Field f : cur.getDeclaredFields()) {
                if (!Modifier.isStatic(f.getModifiers()) && targetType.isAssignableFrom(f.getType())) {
                    try {
                        f.setAccessible(true);
                        Object v = f.get(obj);
                        if (v != null) return v;
                    } catch (Throwable ignored) {
                    }
                }
            }
        }
        return null;
    }
}

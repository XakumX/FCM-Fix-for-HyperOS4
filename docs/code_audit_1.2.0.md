# 模块 `1.2.0` 代码审计报告、历史勘误与修复路线图

> 审计对象：`OS4FCMFix/src/main/java/com/xakumx/os4/fcmfix/Hooker.java`（955 行）与 `Utils.java`（144 行），版本 `1.2.0`（`versionCode 120`），以及实机打包产物 `HyperOS4-FCM-Fix-1.2.0-release.apk`。
> 审计依据：D01/D02 反编译源码与 DEX 字节码、实机 `OS4.0.8.0.XHPCNXM`（`warsaw`）`adb` 只读取证。

---

## 一、实锤功能缺口

### 1. [P0] 缺失「睡眠模式 eBPF 防火墙链」GMS 豁免（凌晨断连 3h41m 真凶）
- **现状**：`1.2.0` 完全没有 Hook `PhoneSleepModeController` 或 `MiuiNetworkPolicyManagerService` 的睡眠模式网络白名单链。
- **后果**：在国行开启睡眠模式 + 地震预警（实机已确认两项均为开启）时，凌晨静置入睡后 `MiuiNetworkPolicyManagerService` 开启 `BpfNetMaps.enableSleepModeChain(true)`（`0x4000`），因 `sleep_mode_network_white_apps` 不含 GMS，GMS 心跳约 60s 后报 `Close err:6`，随后所有重连在 5~15ms 内被内核秒拒 `Failed connection err:3`，持续至亮屏。
- **修复方向**（双保险建议）：
  - `system_server` 侧：Hook `MiuiNetworkPolicyManagerService.setSleepModeWhitelistUidRules()`（或 `enableSleepModeChain(boolean)`），在开启睡眠链前确保 GMS UID（含多用户/分身）已通过 `updateSleepModeUidRule(gmsUid, true)` 放行（或加入 `mSleepModeWhitelistUids`）；
  - `com.miui.powerkeeper` 侧：在 `PhoneSleepModeController` 读取/解析 `sleep_mode_network_white_apps`（`getCloudAppsNetWhiteListOfEarthquakeWarn` / `initCloudConfig`）时追加 `com.google.android.gms`。

### 2. [P1] D02（`4.0.8.0`）睡眠模式下 `isNoRestrictFreezeable` 回归
- **现状**：D02 将 `NO_RESTRICT_CTRL_LIST` 改为白名单 `NO_RESTRICT_CTRL_WHITE_LIST`（实机仅 2 个血糖 App，不含 GMS），进入睡眠模式时 `AurogonImmobulusMode.isNoRestrictFreezeable("com.google.android.gms", uid)` 返回 `true`，导致 `AurogonFilterManager` 的 `NO_RESTRICT_APP` 保护失效。
- **修复方向**：Hook `AurogonImmobulusMode.isNoRestrictFreezeable` 对 GMS 返回 `false`，或在 `ListAppsManager` 构造器中同步将 GMS 加入 `NO_RESTRICT_CTRL_WHITE_LIST`。

### 3. [P2] `AutoStartManagerServiceStubImpl.isAllowStartService` 漏掉 4 参版
- **现状**：`Hooker.java:700` 使用 `Utils.findMethodLoose(AutoStartClass, 3, "isAllowStartService")` 仅 Hook 了 3 参版。
- **证据**：实机 `miui-services.jar` 中 `JobServiceContextImpl.checkIfCancelJob` 直接调用 4 参版 `(Context, Intent, int, int)`，不经过 3 参版；而 3 参版内部仅转发至 4 参版。
- **修复方向**：改为 Hook 4 参版（或同时兼容 3/4 参，前提是修复 `hb()` 的 Hook ID 唯一性）。

---

## 二、实锤代码 Bug 与设计隐患

| 严重度 | 位置 | 问题描述 | 实锤依据 |
|---|---|---|---|
| **高** | `Hooker.java:940` `hookGlobalFeatureConfigureHelper` | 用 `Utils.findMethodByName(..., "getDozeWhiteListApps")` 只取首个命中方法，实际命中 `(Context)` 错重载而非 `(Bundle)` | ① DEX 规范强制 `type_ids` 字典序升序（`Context` < `Bundle`），D01/D02 实测 `direct_methods` 均先 `(Context)` 后 `(Bundle)`；② ART `Class_getDeclaredMethodsUnchecked` 正向遍历填充；③ 反编译 1.2.0 APK 证实 R8 后仍为正向循环；④ `PowerKeeperAppConfigure` 3 处业务调用全调 `(Bundle)` |
| **中** | `Hooker.java:863, 886-918` `hookStandbyNetworkExemption` | ① 反射回退字段名 `"f232c"` 为 JADX 伪造防冲突名，DEX 真实字段名为 `"c"`：正常启动下因 `AppStandbyController.onEnable()` 先通过父类 `Controller.mContext` 解析并缓存了静态 `sGmsUid = 10132`，所以 `DeviceIdlePolicyHelper.r` 实际命中缓存仍能生效；但若极端情况下 `r()` 先于 `updateRuleForUidLocked()` 执行，`"f232c"` 会解析失败；② 注释误将 `DeviceIdlePolicyHelper.r` 写为调用 `DeviceIdleController.setAppInactive`（实际调 `IUsageStatsManager.setAppInactive` → 触发内核 `STANDBY_MATCH`） | D01/D02 DEX 字段表 + `Controller.java:33` + `PowerKeeperBackgroundService` 实机 dump（云控已开启 `AppStandbyController`） |
| **中** | `Hooker.java:465-475` `hookAurogonImmobulusMode` 构造器回调 | 构造器返回后立即调用 `TransfermLocalAllowList`，此时 `this.mPm` 尚未在 `init()` 中赋值，每次开机必抛一次 `InvocationTargetException(NullPointerException)` | `AurogonImmobulusMode.java` 源码 + 所有实机开机 LSPosed 日志 |
| **中** | `Hooker.java:79-89` `hb(Executable)` | 对方法仅用 `m.getName()` 作为 LibXposed API 102 的 `setId(id)`，缺少类名与参数签名。一旦同进程 Hook 两个同名重载或不同类同名方法，会发生 ID 冲突覆盖与热重载误判 | 源码静态审查 |
| **低** | `Hooker.java:281-303` 热重载与集合并发 | ① `onHotReloaded` 重挂构造器 Hook 对已存活的 `system_server` 单例不生效（仅开机有效）；② 回调中修改目标类的 `HashSet` / `ArrayList`（如 `mNoRestrictAppSet`、`mAllowList`、`SYSTEM_BLACK_LIST`）未持目标类锁，存在理论并发修改风险 | 源码静态审查 |

---

## 三、历史文档与早期认知勘误表

本轮审计推翻了仓库早期文档中的以下误判，统一记录以免后续维护踩坑：

| 早期文档误判 | 实锤纠正结论 |
|---|---|
| `GreezeManagerService.triggerGMSLimitAction` 已删除，`updateGmsNetStatus` 是唯一入口 | `triggerGMSLimitAction()V` 在 D01/D02 中完整存在，被 `case 10 (MSG_GMS_MULTI_USER_LIMIT)`、`handleDumpGMS`、`lambda$updateGmsNetStatus$3` 调用；另熄屏 `thawUid` 后 5s 仍直调 `triggerQuickFreeze(uid, 5000)` |
| `AurogonImmobulusMode.TransfermLocalAllowList` 用于同步 native 白名单 | 纯 Java 方法，仅用 `mPm` 把 `mAllowList` 包名转为 `mAllowUidList` |
| `triggerQuickFreeze` 不检查 `mAllowList`，只查 `mNoRestrictAppSet` | 先查 `mNoRestrictAppSet`，再经 `checkCondition()` 查 `mAllowList`/`mAllowUidList` |
| `NetdExecutor.setGmsDnsBlockerState` 是 GMS 网络放行手段 | D01/D02 全 DEX 扫描确认 0 个调用点（死代码） |
| 凌晨 5~15ms `err:3` 仅由单一条链（普通 Doze 或单一待机链）引起 | 实机存在**两条独立内核防火墙链**：① 云控开启的 `AppStandby` / `STANDBY_MATCH` 链（`1.2.0` 的 `hookStandbyNetworkExemption` 实测有效，但需将 `"f232c"` 修正为 `"c"`）；② **睡眠模式 eBPF 防火墙链（`BpfNetMaps.enableSleepModeChain` `bit 0x4000`）**，在真正入睡且地震预警开启时会拦截非白名单 UID（不含 GMS）。普通 Doze 下 GMS 受 `google.xml` 系统固定白名单保护 |
| 建议移植上游 billtv 的 `InternationalPolicyManager.isPushApp` 与 `ProcessCleanerBase.isForceStopEnable` | 无需移植：国行 `isCnModel()==true` 下 `InternationalPolicyManager` 不实例化；`ProcessCleanerBase` 对 `isPersistent()` 的 GMS 已豁免 |
| 早期 AOSP 17 调研称 `ProcessPolicy` 与 `BroadcastQueueModernStubImpl` 已删除 | 两类属于小米 `miui-services.jar`（非纯 AOSP `services.jar`），实机 HyperOS 4 / Android 17 中完整存在 |

---

## 四、后续版本修复优先级清单

1. **P0（双链完整防断连）**：
   - 保留 `hookStandbyNetworkExemption`，将 `DeviceIdlePolicyHelper` 反射字段 `"f232c"` 修正为真实 DEX 名 `"c"` 并校准注释；
   - 新增睡眠模式网络白名单链 Hook（`MiuiNetworkPolicyManagerService` + `PhoneSleepModeController`），确保真正入睡时 GMS UID 也被 `updateSleepModeUidRule(uid, true)` 放行。
2. **P1（消除 D02 睡眠冻结风险 + 修复明显 Bug）**：
   - D02 适配：Hook `AurogonImmobulusMode.isNoRestrictFreezeable` 对 GMS 返回 `false`（并兼容将 GMS 补入 `NO_RESTRICT_CTRL_WHITE_LIST`）；
   - `GlobalFeatureConfigureHelper.getDozeWhiteListApps` 改为精确匹配 `(Bundle.class)`；
   - `AurogonImmobulusMode` 改在 `init()` 补加并仅在 `mPm != null` 时调用 `TransfermLocalAllowList`，消除开机必报 NPE。
3. **P2（工程健壮性）**：
   - `AutoStartManagerServiceStubImpl.isAllowStartService` 改为 Hook 4 参版（覆盖 `JobServiceContextImpl`）；
   - `hb()` 的 Hook ID 改为 `declaringClass + "#" + name + paramTypes`，杜绝重载/同名冲突；
   - 保持实机验证通过的核心链路（`GreezeManagerService`、`AurogonImmobulusMode`、`DomesticPolicyManager`、`ListAppsManager`、`AwareResourceControl`、`BroadcastQueueModernStubImpl`、`ProcessPolicy`、`AMS.broadcastIntentWithFeature`）精简稳定。

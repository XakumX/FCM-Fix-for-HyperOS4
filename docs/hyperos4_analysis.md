# HyperOS 4 (Android 17) GMS 推送限制与断连全链路分析

> **取证基准**：Redmi K90 Ultra（`warsaw` / SM8750，CN），`OS4.0.0.9.XHPCNXM.D01` 与 `OS4.0.8.0.XHPCNXM.D02`（Android 17 / API 37）。
> **证据来源**：实机提取 `miui-services.jar`、`PowerKeeper.apk`、`PowerInsight.apk`、`services.jar`、`framework-connectivity.jar`、`service-connectivity.jar`、`framework-ext-res.apk` 反编译与 DEX 字节码扫描，并结合实机 `adb dumpsys` 与过夜 FCM Diagnostics 日志交叉核验。

---

## 一、机制全景：HyperOS 4 影响 FCM 的四条核心链路

在国行 HyperOS 4 上，GMS 长连接保活与第三方 App 推送唤醒受以下四条独立链路影响：

1. **Greeze / Aurogon 进程冻结链**（`miui-services.jar`）：决定 GMS 进程是否被冷冻（QuickFreeze / 常规冻结）。
2. **广播投递、解冻与自启动链**（`miui-services.jar` + `services.jar`）：决定 FCM `c2dm.intent.RECEIVE` 能否解冻并拉起处于「智能限制」或已停止的目标应用。
3. **睡眠模式 eBPF 防火墙链**（`PowerKeeper.apk` + `miui-services.jar` + `service-connectivity.jar`）：**实锤为凌晨 ~03:00 断连数小时 + 5~15ms `Failed connection err:3` 的终极根因**（现有 `1.2.0` 模块尚未覆盖）。
4. **PowerKeeper Doze / AppStandby / Netd 链**（`PowerKeeper.apk` + `services.jar`）：多处历史认知存在偏差，实机已逐一核清其真实作用边界。

---

## 二、链路 1：Greeze / Aurogon 进程冻结机制

### 2.1 `GreezeManagerService` 的 GMS 限制入口（纠错：`triggerGMSLimitAction()V` 并未删除）

实机 D01 / D02 DEX 字节码证实，`GreezeManagerService.triggerGMSLimitAction()V`（无参）**依然完整存在**（此前旧文档因 JADX 将桥接合成方法注释为 `renamed from: triggerGMSLimitAction` 而误判其已删除）。

实际触发路径共有三条，统一受 `mGmsLimitEnabled`（构造器默认 `true`，仅构造器与调试命令 `AurogonImmobulusMode.handleDumpGMS` 会写入）及 `PolicyManager.isCnModel()` 控制：

1. **PowerKeeper 不可达上报**：
   `PowerKeeper: GmsObserver.onGoogleReachabilityChanged(false)` → `updateFrameworkGmsNetStatus(true)` → Binder `IGreezeManager.updateGmsNetStatus(true)` → `mHandler.post(lambda$updateGmsNetStatus$3)` → `triggerGMSLimitAction()`。
2. **熄屏定时多用户限制（`MSG_GMS_MULTI_USER_LIMIT = 10`）**：
   熄屏 60 秒后或熄屏期间 GMS 活跃 10 秒后，经 Handler `case 10` 直接调用 `triggerGMSLimitAction()`（**不经过 `updateGmsNetStatus`**）。
3. **熄屏解冻后的 5 秒快速回冻**：
   在 `GreezeManagerService.thawUid` 中，熄屏解冻 GMS 后会直接安排 5 秒延迟调用 `mImmobulusMode.triggerQuickFreeze(uid, 5000)`，此路径**不经过 `triggerGMSLimitAction` 也不经过 `updateGmsNetStatus`**。

`triggerGMSLimitAction()` 执行的核心动作：
```text
if (!PolicyManager.isCnModel() || !mGmsLimitEnabled || mScreenOn) return;
mImmobulusMode.removeAurogonAllowList("com.google.android.gms");
对每个运行中的 GMS uid: mImmobulusMode.triggerQuickFreeze(gmsuid, 0);
```

### 2.2 `AurogonImmobulusMode` 白名单与 QuickFreeze 豁免真相

- **`triggerQuickFreeze` 的真实豁免检查**：
  先检查 `mNoRestrictAppSet`（来自 Settings 键 `MILLET_NO_RESTRICT_APP`，会被 `getNoRestrictApps()` 清空重建），再调用 `checkCondition(app, topUid)` 检查 `mAllowList` / `mAllowUidList`（并非旧文档所称“只查 `mNoRestrictAppSet`”）。
  - 注意 D02（`4.0.8.0`）将 QuickFreeze 异步执行重构为 Handler `MSG_QUICK_FREEZE_ACTION = 201` → `triggerQuickFreezeAction(int)`，上述两重检查语义不变。
- **`TransfermLocalAllowList` 的真实作用**：
  该方法是**纯 Java 方法**，职责是通过 `this.mPm`（`PackageManager`）把 `mAllowList` 中的包名解析为 UID 填入 `mAllowUidList`，**并无任何 native 同步调用**。
  - 早期在 `AurogonImmobulusMode` 构造器中反射调用它之所以报 `NullPointerException`，是因为 `this.mPm` 直到随后的 `init()` 阶段才完成赋值。
- **D02（`4.0.8.0`）新增的睡眠模式豁免回归**：
  `AurogonFilterManager.filter` 在 `policy & 64` 时判断：
  `if (isNoRestrictApp(pkg) && !isNoRestrictFreezeable(pkg, uid)) return false;`
  D02 重写了 `AurogonImmobulusMode.isNoRestrictFreezeable(String name, int uid)`：当 `isCnModel() && isInSleepMode() && !ListAppsManager.getNoRestrictCtrlWhitelist().contains(name)` 时返回 `true`。实机解码确认 `greezer_no_restrict_ctrl_white_list` 仅含 2 个血糖 App（`info.nightscout.androidaps`、`com.ottai.tag`），不含 GMS——因此 D02 睡眠模式下 `NO_RESTRICT_APP` 保护会对 GMS 失效（当前实机依赖 `ListAppsManager.USE_DATA_WHITE_LIST` 兜底才维持 21 天 `frozen=0s`）。

### 2.3 `ListAppsManager` 与 `framework-ext-res.apk` 资源数组实机解码

`ListAppsManager` 在 HyperOS 4 中将所有黑白名单改为 `static` 字段，加载自 MIUI 系统扩展资源包 `/system_ext/framework/framework-ext-res/framework-ext-res.apk`（`0x1103xxxx` 段），且仅在 `!PolicyManager.isCnModel()` 时从 `SYSTEM_BLACK_LIST` 移除 GMS。

实机 `OS4.0.8.0.XHPCNXM` 解码全部关键数组结果：

| 资源 ID（Hex） | 资源名 | 对应字段 | 关键内容（GMS / 推送相关） |
|---|---|---|---|
| `285409591` (`0x11030137`) | `greezer_launch_white_list` | LaunchMode 白名单（83 项） | 含 `com.xiaomi.xmsf`，**不含 GMS** |
| `285409594` (`0x1103013a`) | `greezer_no_restrict_ctrl_list` | D01 `NO_RESTRICT_CTRL_LIST`（3 项） | `com.xtc.watch`, `com.baidu.netdisk`, `com.zeekrlife.mobile` |
| `R.array.greezer_no_restrict_ctrl_white_list` | `greezer_no_restrict_ctrl_white_list` | D02 `NO_RESTRICT_CTRL_WHITE_LIST`（2 项） | `info.nightscout.androidaps`, `com.ottai.tag`（**不含 GMS**） |
| `285409595` (`0x1103013b`) | `greezer_power_black_list` | `SYSTEM_BLACK_LIST`（13 项） | **含 `com.google.android.gms` 与 `com.android.vending`** |
| `285409596` (`0x1103013c`) | `greezer_power_bright_white_list` | `BRIGHT_WHITE_LIST`（7 项） | **含 `com.google.android.gms`**（仅亮屏生效） |
| `285409597` (`0x1103013d`) | `greezer_power_white_list` | `DATA_WHITE_LIST`（44 项） | 含 `com.xiaomi.xmsf`，**不含 GMS** |
| `285409598` (`0x1103013e`) | `greezer_sleep_mode_control_list` | `SLEEP_MODE_CTRL_LIST`（7 项） | 7 个小米系统包（`thememanager`、`notes` 等），不含 GMS |

---

## 三、链路 2：广播投递、解冻与自启动

### 3.1 冻结目标应用收到 FCM 广播的解冻路径

`GreezeManagerService.isRestrictReceiver(Intent, callerUid, callerPkgName, calleeUid, calleePkgName)`：
1. 若 `getFreezeState(calleeUid) != FULLY_FROZEN` → 不限制；
2. 经 `isAllowBroadcast(callerUid, callerPkgName, calleeUid, calleePkgName, action)` 放行后：
   - `!isRunningLaunchMode() || !checkImmobulusModeRestrict(calleePkgName, action)` → **`thawUidAsync(calleeUid, 1000, "broadcast")` 解冻目标**；
   - 否则 → `addLaunchModeQiutList(calleeUid)` 不解冻，表现为 FCM 诊断 `no response to broadcast`。
3. `checkImmobulusModeRestrict` 默认白名单仅含 `com.xiaomi.metoknlp`。必须 Hook `isAllowBroadcast` + `checkImmobulusModeRestrict`（对 FCM action 返回 `false`），**不可直接 Hook 外层 `BroadcastQueueModernStubImpl.checkReceiverIfRestricted` 返回 `false`**，否则会跳过 `thawUidAsync` 解冻逻辑。

### 3.2 广播延迟与自启动检查（含 4 参 `isAllowStartService` 实锤）

- **广播延迟**：`GreezeManagerService.deferBroadcastForMiui(String)` 与 `DomesticPolicyManager.deferBroadcast(String)` 延迟 `CN_DEFER_BROADCAST`（`GCM_RECONNECT`、`DISCONNECTED`、`CONNECTED`、`HEARTBEAT_ALARM`）。
- **广播自启动**：`BroadcastQueueModernStubImpl.checkApplicationAutoStart(BroadcastQueue, BroadcastRecord, ResolveInfo)` 在 HyperOS 4 的 `miui-services.jar` 中完整保留。
- **服务自启动**：`AutoStartManagerServiceStubImpl` 提供 3 参 `(Context, Intent, int)` 和 4 参 `(Context, Intent, int, int)` 两个重载，3 参版内部转发到 4 参版。全量扫描实机 `services.jar` + `miui-services.jar` 确认：
  - 调 3 参版：`AccountManagerServiceImpl`、`ActiveServiceManagementImpl`、`SyncManagerStubImpl`、`TextServicesManagerService`；
  - **直接调 4 参版（绕过 3 参）**：`JobServiceContextImpl.checkIfCancelJob`（`miui-services.jar`）。因此 Hook 4 参版即可覆盖所有路径。
- **AOSP 17 `services.jar` 实机核验**：实机 `OS4.0.8.0` 的 `/system/framework/services.jar` 确认以下符号全部存在且签名未变：
  - `ActivityManagerService.mContext`（`Context`）、`ProcessRecord.info`（`ApplicationInfo`）、`BroadcastRecord.intent` & `callerPackage`；
  - `ActivityManagerService.broadcastIntentWithFeature`（唯一 16 参签名，第 0 参 `IApplicationThread`，第 2 参 `Intent`）；
  - `ActivityManagerService.getRecordForAppLOSP(IApplicationThread)`（另有 `(IBinder)` 重载）；
  - `PowerExemptionManager.addToTemporaryAllowList(String, int, String, long)`（`REASON_PUSH_MESSAGING_OVER_QUOTA = 102` 有效）。

---

## 四、链路 3：睡眠模式 eBPF 防火墙链（凌晨 ~03:00 断连 3h41m 真凶）

> 这是本次审计结合过夜 FCM 诊断截图、全仓反编译与实机 `adb` 取证定位出的**最关键遗漏链路**（上游及本地 `1.2.0` 均未 Hook）。

### 4.1 完整执行路径（已全链路实锤）

```text
[PowerKeeper] PhoneSleepModeController（默认 23:00–07:00，FUNC_SLEEP_MODE_USER 默认 "on"）
  ├─ 息屏延时 CHECK_SCREEN_OFF_DURATION = {30m(23/0点), 15m(1/5点), 10m(2点), 5m(3/4点)}
  ├─ 静置轮询 CHECK_STATIONARY_DURATION = 10m：未充电 + 熄屏 + 暗光 <= 5 lux + 无步数/GPS > 8~9m + 无音频/热点
  └─ 条件全部满足 → applySleepConfig(sleepState)
       ├─ 若地震预警关闭 (key_open_earthquake_warning != 1)：直接关闭 Wi-Fi 与蜂窝数据
       └─ 若地震预警开启 (key_open_earthquake_warning == 1，国行常见/实机已确认 = 1)：
            ├─ 刻意保持 Wi-Fi / 蜂窝在线（因此系统与 GMS 诊断均显示联网正常）
            ├─ handleNetworkForEarthquakeWarning() → whitelistCloudAppsForEarthquakeWarning()
            │    └─ 读取 sleep_mode_network_white_apps（含 com.xiaomi.xmsf，不含 GMS！）
            │         → IMiuiNetworkManager.onSleepModeWhitelistChange(uid, true)
            └─ 广播 com.miui.powerkeeper_sleep_changed (state = 1)
                 │
[system_server] MiuiNetworkPolicyManagerService.mSleepModeReceiver
  ├─ 激活条件：sleepModeEnableControl() == true
  │    (Settings.Secure["key_open_earthquake_warning"] == 1
  │     && Settings.System["cloud_sleepmode_networkpolicy_enabled"] == "on" ← 实机均为真)
  ├─ 收到 state == 1：
  │    ├─ setSleepModeWhitelistUidRules() → ConnectivityManager.updateSleepModeUidRule(uid, true)
  │    └─ enableSleepModeChain(true) → ConnectivityManager.enableSleepModeChain(true)
  └─ 收到 state != 1 或 ACTION_SCREEN_ON：
       └─ clearSleepModeWhitelistUidRules() + enableSleepModeChain(false)
                 │
[Connectivity Mainline] service-connectivity.jar → BpfNetMaps
  ├─ enableSleepModeChain(true)：向 sConfigurationMap[UID_RULES_CONFIGURATION_KEY] 置位 bit 16384 (0x4000)
  └─ updateSleepModeUidRule(uid, true)：向 sUidOwnerMap[uid] 置位 bit 16384 (0x4000) 放行该 UID
```

### 4.2 `sleep_mode_network_white_apps` 完整名单（D01 / D02 一致）

来自 `PowerKeeper.apk` 的 `assets/local.config` 与 `InternationalAdapter.sNetworkAllowApps`：
```text
com.xiaomi.xmsf,
com.miui.securitycore,
com.google.android.networkstack,
com.google.android.networkstack.permissionconfig,
com.google.android.cellbroadcastservice,
com.google.android.networkstack.tethering,
com.android.networkstack,
com.android.networkstack.tethering,
com.android.networkstack.permissionconfig
```
放行了小米推送 `com.xiaomi.xmsf`，**彻底排除了 `com.google.android.gms`**。

### 4.3 现象与内核机制的逐条印证

1. **为何心跳后刚好 ~60s 出现 `Close err:6`**：`BpfNetMaps.enableSleepModeChain(true)` 不像 `updateAurogonUidRule` 那样主动 `destroyLiveTcpSocketsByOwnerUids`，仅开启 eBPF `0x4000` 包过滤。既有长连接发心跳包被拦截收不到回包，约 60s 后超时报 `Close err:6`（09-18 `02:58:30 → 02:59:30`；09-19 `03:12:47 → 03:13:47`）。
2. **为何随后每次重连在 5~15ms 内秒败 `Failed connection err:3`**：GMS（UID `10132`）不在 `0x4000` 白名单中，出站 TCP SYN 在内核 eBPF `cgroup_skb` 层直接返回 `EPERM`，报文未离开设备。
3. **为何持续 3h41m 直到早上亮屏才瞬间恢复**：直到用户点亮屏幕触发 `ACTION_SCREEN_ON`，`MiuiNetworkPolicyManagerService` 才调 `enableSleepModeChain(false)` 清除 `0x4000` 位。
4. **为何白天普通 Doze 完全不出现 `err:3`**：白天不在 23:00–07:00 睡眠窗口，不启用 `sleepModeChain`；实测 09-18 17:15–17:55 Doze 期间 GMS 重连秒成功。

---

## 五、链路 4：PowerKeeper Doze / AppStandby / NetdExecutor 实机真相

| 组件 / 方法 | 历史旧认知 | 实机反编译与字节码真相 |
|---|---|---|
| `GlobalFeatureConfigureHelper.getDozeWhiteListApps` | 认为单靠方法名即可命中、且缺它会导致 Doze 断网 | ① DEX `direct_methods` 固定先 `(Context)` 后 `(Bundle)`，3 处业务调用（`PowerKeeperAppConfigure`）全调 `(Bundle)`，`(Context)` 仅被 `CloudUpdateReceiver` 校验长度 `< 15`；② 实机 `/product/etc/sysconfig/google.xml:8` 已写 `<allow-in-power-save package="com.google.android.gms" />`，且 `services.jar` 中 `DeviceIdleController.removePowerSaveWhitelistAppInternal` 仅移 `mPowerSaveWhitelistUserApps`，**无法将 GMS 踢出系统固定 Doze 白名单**。虽仍应修复按 `Bundle.class` 查找，但它在国行 OS 4.0.8.0 上不是断连根因 |
| `AppStandbyController` & `DeviceIdlePolicyHelper.r` | `1.2.0` 认为熄屏待机靠此链路标记 GMS inactive 导致 `err:3`，且注释称 `r()` 调 `DeviceIdleController.setAppInactive` | ① 虽然 `assets/local.config` 静态默认 `miui_standby=false`/`standby_chain_delay=-1`，但**实机 `PowerKeeperBackgroundService` dump 证实云控已开启 `AppStandbyController`**（持续输出仅在 `mCloudRequiresMiuiStandbyEnable==true` 时打印的 `screen Off`/`screen On` 及 `setUidState` 日志）；② `AppStandbyController.setUidState(uid, false)` 调 `DeviceIdlePolicyHelper.r(uid, true)` → `IUsageStatsManager.setAppInactive`（非 `DeviceIdleController`），经 `NetworkPolicyManagerService` 下发内核 **`STANDBY_MATCH`**（实机 `BpfNetMaps` 确已启用 `STANDBY_MATCH`），息屏超时还经 `NetdExecutor.enableFirewallStandbyChain()` 开启 `miui_standby` 链；③ `1.2.0` 的 `hookStandbyNetworkExemption` 借助父类 `Controller.mContext` 在首次 `updateRuleForUidLocked` 调用时已成功缓存 `sGmsUid = 10132`，实机有效，但 `DeviceIdlePolicyHelper` 侧回退字段名仍应由 JADX 伪名 `"f232c"` 修正为真实 DEX 名 `"c"` |
| `NetdExecutor.setGmsDnsBlockerState` / `doDesSocketForUid` | 旧文档认为其负责 GMS DNS 拦截 | D01/D02 全 DEX `invoke-*` 指令扫描证实均为 **0 个调用点**（死代码）；`NetdExecutor.initGmsChain` 与旧 `GmsObserver` 三个方法已删除 |
| `ForceDozeController` | 夜间 `TimeSpan(23, 7)` 强力 Doze | 默认 `FUNC_SCREEN_OFF_FORCE_IDLE` 关闭（`local.config` 未配）；即使启用，其 `removeWhiteListAppsIfEnterForceIdle` 调 `DeviceIdlePolicyHelper.n` → `removePowerSaveWhitelistApp`，同样踢不掉 `google.xml` 系统白名单中的 GMS |

---

## 六、已排除的非相关 / 无需 Hook 机制

1. **`PowerInsight.apk`**：仅做统计采集，不参与推送/网络拦截。
2. **`InternationalPolicyManager.isPushApp` / `isRestrictNet`**：国行 `PolicyManager.isCnModel() == true` 下该类**根本不实例化**，无需移植。
3. **`ProcessCleanerBase.isForceStopEnable`**：对 `isPersistent()` 的 GMS 进程系统原生已豁免，无需为 GMS 专门 Hook。
4. **`PhoneSleepModeController.restrictAlarm`**：其限制列表 `InternationalAdapter.mRestrictPkgs` 仅含支付宝、QQ、QQLite、微信，**不含 GMS**。
5. **`SmartPowerService.shouldInterceptBroadcast` / `SmartPowerPolicyManager.shouldInterceptService`**：HyperOS 4 中方法已不存在。

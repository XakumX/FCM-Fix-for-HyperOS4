# OS4FCMFix 技术文档索引

本目录维护 HyperOS 4（Android 17）国行版 GMS / FCM 推送限制机制的反编译分析、系统版本差异追踪与历史审计记录。

> **取证基准**：
> - 机型：Redmi K90 Ultra（`warsaw` / SM8750，CN）
> - 系统版本：`OS4.0.0.9.XHPCNXM.D01`（D01）与 `OS4.0.8.0.XHPCNXM.D02`（D02），Android 17（API 37）
> - 证据来源：实机提取的 `miui-services.jar`、`PowerKeeper.apk`、`PowerInsight.apk`、`services.jar`、`framework-connectivity.jar`、`service-connectivity.jar`、`framework-ext-res.apk` 反编译与 DEX 字节码分析，结合实机 `adb` 只读 `dumpsys` 与过夜 FCM 诊断记录。

## 文档列表

| 文档 | 内容说明 |
|---|---|
| [hyperos4_analysis.md](./hyperos4_analysis.md) | **HyperOS 4 (Android 17) GMS 限制与 FCM 断连全链路权威分析**：涵盖 Greeze/Aurogon 冻结、广播投递与自启动、**夜间睡眠模式 eBPF 防火墙链（`sleepModeChain`）**、PowerKeeper Doze/Standby/DNS 真相、`framework-ext-res.apk` 全量资源数组及已排除机制 |
| [4.0.0.9_vs_4.0.8.0_diff.md](./4.0.0.9_vs_4.0.8.0_diff.md) | **D01 (`4.0.0.9`) vs D02 (`4.0.8.0`) 全面对比报告**：关键类 DEX/源码/资源/配置差异、兼容性评估，以及 D02 新增的 `isNoRestrictFreezeable` 睡眠模式冻结回归风险 |
| [code_audit_1.2.0.md](./code_audit_1.2.0.md) | **历史归档：模块 `1.2.0` 代码审计与修复路线图**：记录 `1.2.0` 时期的功能缺口、Bug 与勘误表（所列问题均已在 `2.0.0+` 中解决） |

## 核心结论与 `2.1.0` 实现状态速览

1. **待机 / 夜间 `err:3` 断网的两条独立内核防火墙链（`2.1.0` 已全部适配）**：
   - **`AppStandby` / `STANDBY_MATCH` 链**：实机云控已开启 `AppStandbyController`（`mCloudRequiresMiuiStandbyEnable == true`），经 `setUidState` → `DeviceIdlePolicyHelper.r` → `IUsageStatsManager.setAppInactive` 触发 `STANDBY_MATCH` 与 `miui_standby` 链。`2.1.0` 在唯一上游入口 `AppStandbyController.updateRuleForUidLocked` 按 `appId` 跨用户豁免 GMS（并反优化 4 个 caller），同时移除对下游混淆方法 `DeviceIdlePolicyHelper.r` 的冗余依赖。
   - **睡眠模式 eBPF 防火墙链（`bit 0x4000`）**：国行睡眠模式（23:00–07:00）+ 地震预警开启且静置入睡（`state=1`）时触发（`PhoneSleepModeController` → `MiuiNetworkPolicyManagerService` → `BpfNetMaps.enableSleepModeChain`）。`2.1.0` 仅 Hook `MiuiNetworkPolicyManagerService.setSleepModeWhitelistUidRules`（并反优化其 `BroadcastReceiver.onReceive`），在系统准备启用断网链前为全用户 GMS 补白，既保障不断连又绝不在空名单下反向激活断网链。
2. **D02（`4.0.8.0`）睡眠冻结回归与 Doze 白名单（`2.1.0` 已适配）**：
   - 将 GMS 补入 `ListAppsManager.NO_RESTRICT_CTRL_WHITE_LIST`（冷启动构造器 + 热重载 COW 静态替换），原生覆盖 `isNoRestrictFreezeable`；
   - `GlobalFeatureConfigureHelper.getDozeWhiteListApps` 精确匹配 `(Bundle.class)` 重载，确保 `PowerKeeperAppConfigure.toDeviceIdleAppRuleCheckerParams()` 为默认 `scenario=0` 的 GMS 输出 `POLICY=0`。
3. **当前模块 `2.1.0` 架构与核心优化**：
   - 单文件无 `hiddenapi` / 无 `Utils.java` 依赖，精简至 **13 个零重叠核心 Hook**（`system` 11 + `com.miui.powerkeeper` 2）；
   - AMS 临时电量豁免时长提升至 **10 秒**，并支持 `ComponentName` 回退、跨用户 `createContextAsUser` 与 `Binder.clearCallingIdentity()`；
   - `AurogonImmobulusMode` 同步补入 `mLocalAllowList`（保障云控刷新自动保留 GMS）并统一 `synchronized (allowList)` 锁；
   - LibXposed API 102 原地热重载采用 `Object[]{packageName, classLoader}` 安全状态 + `replaceHook` 原子替换 + 已有单例热修补。

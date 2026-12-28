# OS4FCMFix 技术文档索引

本目录维护 HyperOS 4（Android 17）国行版 GMS / FCM 推送限制机制的反编译分析、系统版本差异追踪与模块代码审计结论。

> **取证基准**：
> - 机型：Redmi K90 Ultra（`warsaw` / SM8750，CN）
> - 系统版本：`OS4.0.0.9.XHPCNXM.D01`（D01）与 `OS4.0.8.0.XHPCNXM.D02`（D02），Android 17（API 37）
> - 证据来源：实机提取的 `miui-services.jar`、`PowerKeeper.apk`、`PowerInsight.apk`、`services.jar`、`framework-connectivity.jar`、`service-connectivity.jar`、`framework-ext-res.apk` 反编译与 DEX 字节码分析，结合实机 `adb` 只读 `dumpsys` 与过夜 FCM 诊断记录。

## 文档列表

| 文档 | 内容说明 |
|---|---|
| [hyperos4_analysis.md](./hyperos4_analysis.md) | **HyperOS 4 (Android 17) GMS 限制与 FCM 断连全链路权威分析**：涵盖 Greeze/Aurogon 冻结、广播投递与自启动、**夜间睡眠模式 eBPF 防火墙链（`sleepModeChain`）**、PowerKeeper Doze/Standby/DNS 真相、`framework-ext-res.apk` 全量资源数组及已排除机制 |
| [4.0.0.9_vs_4.0.8.0_diff.md](./4.0.0.9_vs_4.0.8.0_diff.md) | **D01 (`4.0.0.9`) vs D02 (`4.0.8.0`) 全面对比报告**：关键类 DEX/源码/资源/配置差异、兼容性评估，以及 D02 新增的 `isNoRestrictFreezeable` 睡眠模式冻结回归风险 |
| [code_audit_1.2.0.md](./code_audit_1.2.0.md) | **模块 `1.2.0` 代码审计与修复路线图**：实锤功能缺口、代码 Bug、热重载/并发隐患、早期历史结论勘误表，以及分优先级修复清单 |

## 核心结论速览

1. **待机 / 夜间 `err:3` 断网的两条独立内核防火墙链（已实机核实）**：
   - **`AppStandby` / `STANDBY_MATCH` 链（`1.2.0` 已拦截并验证有效）**：静态 `local.config` 虽为关闭，但实机云控已开启 `AppStandbyController`（`mCloudRequiresMiuiStandbyEnable == true`），通过 `DeviceIdlePolicyHelper.r` → `IUsageStatsManager.setAppInactive` 触发 `STANDBY_MATCH` 与 `miui_standby` 链。`1.2.0` 的 `hookStandbyNetworkExemption` 借助 `AppStandbyController` 父类 `Controller.mContext` 懒缓存了 GMS UID 并在实机有效（仅需把 `DeviceIdlePolicyHelper` 侧回退字段名由 JADX 伪名 `"f232c"` 修正为真实 DEX 名 `"c"`）。
   - **睡眠模式 eBPF 防火墙链（`bit 0x4000`，尚未 Hook）**：国行**睡眠模式（23:00–07:00）+ 地震预警开启**且真正静置入睡（`state=1`）时触发（`PhoneSleepModeController` → `MiuiNetworkPolicyManagerService` → `BpfNetMaps.enableSleepModeChain`）。`sleep_mode_network_white_apps` 放行了 `com.xiaomi.xmsf`，但**不含 `com.google.android.gms`**，直到亮屏 `ACTION_SCREEN_ON` 才关闭该链。
2. **普通 Doze 白名单现状（已实机核实）**：
   国行 `/product/etc/sysconfig/google.xml` 已内置 `<allow-in-power-save package="com.google.android.gms" />`，且 `DeviceIdleController.removePowerSaveWhitelistAppInternal` 无法移除系统固定白名单；GMS 在白天普通 Doze 下默认处于 `DOZABLE_MATCH` 豁免状态。
3. **当前模块 `1.2.0` 实机运行表现与主要待修问题**：
   - Greeze 侧拦截有效，实机 `dumpsys greezer` 显示 GMS 连续 21 天 `frozen=0s`；`AppStandby` 豁免在实机生效；
   - 主要待修项：① 保留 `hookStandbyNetworkExemption` 并修正 `"f232c"` → `"c"`；② 补齐睡眠模式网络白名单链对 GMS 的豁免；③ 适配 D02 `isNoRestrictFreezeable` / `NO_RESTRICT_CTRL_WHITE_LIST`；④ 修复 `getDozeWhiteListApps` 重载命中 `(Context)`、`AutoStartManagerServiceStubImpl.isAllowStartService` 漏 4 参版、`AurogonImmobulusMode` 构造器早期 NPE 及 `hb()` Hook ID 冲突隐患。

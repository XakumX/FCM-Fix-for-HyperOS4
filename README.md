# FCM Fix for HyperOS4

移植自 [Howard20181/HyperOS_FCM_Live](https://github.com/Howard20181/HyperOS_FCM_Live)，
面向国行 HyperOS 4（Android 17）重写与精简适配（当前版本 **`2.1.0`**），已在 Redmi K90 Ultra
（`4.0.0.9.XHPCNXM.D01` / `4.0.8.0.XHPCNXM.D02`，Android 17）实机反编译与测试验证：
应用后台策略保持「智能限制」+ 锁屏静置状态下，谷歌推送即时到达。

## 原理

HyperOS 4 国行版对 GMS / FCM 推送的限制主要涉及四条链路：

```text
1. Greeze / Aurogon 进程冻结链：
   GmsObserver 不可达上报 (updateGmsNetStatus) / 熄屏定时限制 (MSG_GMS_MULTI_USER_LIMIT)
     → triggerGMSLimitAction() → 移出 Aurogon 白名单 + triggerQuickFreeze 冻结 GMS
   熄屏 thawUid 解冻 GMS 后 5s → 直接 triggerQuickFreeze 回冻
   D02 (4.0.8.0) 睡眠模式 isNoRestrictFreezeable → 仅豁免 greezer_no_restrict_ctrl_white_list

2. 冻结目标应用广播唤醒与自启动链：
   isRestrictReceiver → isAllowBroadcast 通过后
     → LaunchMode 下目标不在 mImmobulusModeWhiteList → 不解冻目标 (no response to broadcast)
   BroadcastQueueModernStubImpl / AutoStartManagerServiceStubImpl 拦截后台广播与服务拉起
   Doze 下冷启动目标应用需要临时电量豁免 (10s) 以完成建连与正文拉取

3. PowerKeeper AppStandby 限网链（云控开启时）：
   AppStandbyController.updateRuleForUidLocked(uid, rule=1)
     → DeviceIdlePolicyHelper.r(uid, true) → IUsageStatsManager.setAppInactive
     → 触发内核 STANDBY_MATCH / miui_standby 防火墙链限制后台网络

4. 夜间睡眠模式 eBPF 防火墙链（23:00–07:00，地震预警开启且静置入睡时）：
   PhoneSleepModeController → sleep_mode_network_white_apps（含 xmsf，不含 GMS）
     → MiuiNetworkPolicyManagerService → BpfNetMaps.enableSleepModeChain(true) [bit 0x4000]
     → 内核层拦截 GMS 数据包（心跳 ~60s 超时 Close err:6，随后 5~15ms 本地秒拒 err:3，亮屏解除）
```

本模块采用**单文件零依赖实现**（[Hooker.java](./OS4FCMFix/src/main/java/com/xakumx/os4/fcmfix/Hooker.java)，共 **13 个零重叠核心 Hook**：`system` 11 个 + `com.miui.powerkeeper` 2 个），在保活全用户（含双开/工作资料）GMS 长连接与唤醒目标应用的同时，支持 LibXposed API 102 原地热重载（`replaceHook` 原子替换 + caller 精准反优化）。

> **技术文档**：完整反编译链路分析与 D01/D02 差异报告见 [docs/README.md](./docs/README.md)：
> - [HyperOS 4 (Android 17) GMS 推送限制与断连全链路分析](./docs/hyperos4_analysis.md)
> - [4.0.0.9 D01 vs 4.0.8.0 D02 差异报告](./docs/4.0.0.9_vs_4.0.8.0_diff.md)
> - [历史归档：模块 1.2.0 代码审计报告](./docs/code_audit_1.2.0.md)

## 特性（`2.1.0`）

- **13 个精准核心 Hook**：移除了所有与上游入口或静态白名单重叠的冗余 Hook，热路径预解析参数下标、零反射异常开销；
- **全链路覆盖 D01 / D02**：同步适配 D02 `NO_RESTRICT_CTRL_WHITE_LIST`、`GlobalFeatureConfigureHelper.getDozeWhiteListApps(Bundle)` 与 4 参 `isAllowStartService`；
- **跨用户 / 双开支持**：AppStandby 按 `appId` 跨用户豁免；睡眠模式 eBPF 白名单仅在系统启用断网链前注入全用户 GMS UID（绝不反向触发断网链）；AMS 目标应用临时电量豁免提升至 **10 秒** 并支持 `createContextAsUser` + `Binder.clearCallingIdentity()` 跨用户授权；
- **API 102 原地热重载**：状态安全校验、同 ID 句柄 `replaceHook` 原子替换、冷/热双路径修补已有系统单例，无需重启即可更新；
- **无 GUI / 零权限**：内置 Android Adaptive Icon 自适应矢量图标（含 Android 13+ 单色主题图标）。

## 构建

- JDK 21
- Android SDK：`platforms;android-37.0`、`build-tools;37.0.0`
- `gradlew.bat assembleRelease`（Windows）

## 安装

1. LSPosed / Vector（需支持 LibXposed API 102）→ 启用本模块
2. 作用域勾选：**系统框架（system）** + **com.miui.powerkeeper**
3. 首次启用需重启（后续版本覆盖安装支持自动热重载）；锁屏静置 10~15 分钟后测试推送

启用后系统待机耗电可能增加（GMS 不再被冻结限制）。

## 致谢

- [Howard20181/HyperOS_FCM_Live](https://github.com/Howard20181/HyperOS_FCM_Live)：原始模块
- [dingwen07/hyperos-fcm-fix](https://github.com/dingwen07/hyperos-fcm-fix)

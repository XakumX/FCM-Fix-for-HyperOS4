# FCM Fix for HyperOS4

移植自 [Howard20181/HyperOS_FCM_Live](https://github.com/Howard20181/HyperOS_FCM_Live)，
面向国行 HyperOS 4（Android 17）重做适配，已在 Redmi K90 Ultra
（`4.0.0.9.XHPCNXM.D01` / `4.0.8.0.XHPCNXM.D02`，Android 17）实机分析与验证：
应用后台策略保持「智能限制」+ 锁屏静置状态下，谷歌推送即时到达。

## 原理

HyperOS 4 国行版对 GMS / FCM 推送的限制主要涉及四条链路：

```text
1. Greeze / Aurogon 进程冻结链：
   GmsObserver 不可达上报 (updateGmsNetStatus) / 熄屏定时限制 (MSG_GMS_MULTI_USER_LIMIT)
     → triggerGMSLimitAction() → 移出 Aurogon 白名单 + triggerQuickFreeze 冻结 GMS
   熄屏 thawUid 解冻 GMS 后 5s → 直接 triggerQuickFreeze 回冻

2. 冻结目标应用广播唤醒链：
   isRestrictReceiver → isAllowBroadcast 通过后
     → LaunchMode 下目标不在 mImmobulusModeWhiteList
     → 不解冻目标 → 广播无响应 (no response to broadcast)

3. PowerKeeper AppStandby 限网链（云控开启时）：
   AppStandbyController.updateRuleForUidLocked(uid, rule=1)
     → DeviceIdlePolicyHelper.r(uid, true) → IUsageStatsManager.setAppInactive
     → 触发内核 STANDBY_MATCH / miui_standby 防火墙链限制后台网络

4. 夜间睡眠模式 eBPF 防火墙链（23:00–07:00，地震预警开启且静置入睡时）：
   PhoneSleepModeController → sleep_mode_network_white_apps（含 xmsf，不含 GMS）
     → MiuiNetworkPolicyManagerService → BpfNetMaps.enableSleepModeChain(true) [bit 0x4000]
     → 内核层拦截 GMS 数据包（心跳 ~60s 超时 Close err:6，随后 5~15ms 本地秒拒 err:3，亮屏解除）
```

本模块在 `system_server` 与 `com.miui.powerkeeper` 内 Hook 关键限制点，
保活 GMS 长连接并确保 FCM 广播能够解冻并唤醒目标应用。

> **技术文档**：完整反编译链路分析、4.0.0.9.XHPCNXM.D01 vs 4.0.8.0.XHPCNXM.D02 差异及当前版本（`1.2.0`）审计与待修项见 [docs/README.md](./docs/README.md)：
> - [HyperOS 4 (Android 17) GMS 推送限制与断连全链路分析](./docs/hyperos4_analysis.md)
> - [4.0.0.9 D01 vs 4.0.8.0 D02 差异报告](./docs/4.0.0.9_vs_4.0.8.0_diff.md)
> - [模块 1.2.0 代码审计与修复路线图](./docs/code_audit_1.2.0.md)

## 构建

- JDK 21
- Android SDK：`platforms;android-37.0`、`build-tools;37.0.0`
- `gradlew.bat assembleRelease`（Windows）

## 安装

1. LSPosed / Vector（需支持 LibXposed API 102）→ 启用本模块
2. 作用域勾选：**系统框架（system）** + **com.miui.powerkeeper**
3. 重启；锁屏静置 10~15 分钟后测试推送

启用后系统待机耗电可能增加（GMS 不再被冻结限制）。

## 致谢

- [Howard20181/HyperOS_FCM_Live](https://github.com/Howard20181/HyperOS_FCM_Live)：原始模块
- [dingwen07/hyperos-fcm-fix](https://github.com/dingwen07/hyperos-fcm-fix)

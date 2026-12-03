<div align="center">

# 无障碍管理器

**彻底取代系统无障碍设置页 · 服务保活 · 崩溃自动恢复**

[![最新版本](https://img.shields.io/github/v/release/luqijun9/AccessibilityManager?label=Release)](https://github.com/luqijun9/AccessibilityManager/releases)
[![总下载量](https://img.shields.io/github/downloads/luqijun9/AccessibilityManager/total)](https://github.com/luqijun9/AccessibilityManager/releases)
![Android](https://img.shields.io/badge/Android-5.0%2B-3DDC84?logo=android&logoColor=white)
![LSPosed](https://img.shields.io/badge/LSPosed-API%20102-6E4AFF)

</div>

## 简介

无障碍管理器是一个可以完全替代系统「无障碍」设置页的第三方管理工具。它不仅能直接开启、关闭和锁定任意无障碍服务，还针对各 OEM 系统（ColorOS / HyperOS / OriginOS / MIUI / EMUI 等）的后台查杀行为提供了完整的保活与自动恢复方案。

项目提供两条互相独立、可随时切换的守护路径：

- **普通模式**：应用层前台保活服务 + 事件触发式崩溃检测，适用于未安装 LSPosed 的设备。
- **LSPosed 模块模式**：基于 Modern Xposed API 102 将探针注入 `system_server`，直接监听 AMS 内部连接事件，事件驱动、零轮询，无需 DUMP / Root / Shizuku。

> 本项目 fork 自 [WuDi-ZhanShen/AccessibilityManager](https://github.com/WuDi-ZhanShen/AccessibilityManager)，在原项目基础上持续重构与演进。

## 功能特性

### 服务管理

- 一键开启 / 关闭任意已安装的无障碍服务，无需进入系统设置
- 服务搜索、收藏置顶、侧边栏字母索引、紧凑列表布局
- 「仅显示用户应用」过滤系统服务，避免列表被系统组件淹没
- 查看服务详细信息（组件名、所属进程、描述等）
- 开关状态实时同步：监听 `ENABLED_ACCESSIBILITY_SERVICES` 变化，模块模式下结合命令回执纠正 UI 状态
- 顶部权限状态展示（DUMP / Root / Shizuku）与一键授权引导

### 保活与崩溃检测（普通模式）

- **保活锁**：为单个服务加锁后由管理器持续维持其开启状态，支持同包多服务
- **假死检测**：通过 `dumpsys accessibility` 读取 AMS 实际绑定状态，只有「仍在启用列表但实际未绑定」才判定为崩溃，绝不复活用户主动关闭的服务
- **多种检测时机**：
  - 监听通知消失：所选应用的通知被清除时立即检测（需通知使用权）
  - 亮屏解锁：解锁设备后自动检查一次
  - 定时轮询：默认 10 分钟，建议 ≥ 5 分钟；可选深度休眠时检测
  - 开机 / 重启完成后自动恢复
- **强杀应用后重启**：普通重启无效时，可强制停止应用进程后再恢复服务（需 Root / Shizuku），支持按服务配置强杀范围
- **延迟保活启动**：触发保活后延迟 1 秒执行，提高部分 ROM 上的恢复成功率
- **前台保活服务**：常驻通知可自定义标题与文案，支持开机自启、允许手动关闭保活、Toast 结果提示

### LSPosed 模块模式（推荐）

模块运行在 `system_server` 进程内，直接 Hook `AccessibilityServiceConnection` 的 `binderDied`、`initializeService`、`bindLocked`、`unbindLocked`，从系统视角感知服务生命周期：

- **事件驱动、零轮询**：崩溃发生的瞬间即可感知，不依赖定时器与 `dumpsys`
- **防误修复**：崩溃后先等待 3 秒 settle，给 ROM 自动重绑与瞬态恢复留出时间
- **单服务状态机**：显式生命周期 + 代数（generation）校验，过期定时器回调一律丢弃；修复后做稳定性复查，覆盖 ColorOS 数秒内二次查杀
- **快速失败退避**：短命连接累计失败次数并逐步拉长修复间隔，健康运行 30 秒后自动清零
- **绑定宽限**：应用冷启动中 `bindLocked` 但 `onServiceConnected` 尚未完成的场景不会被误判为崩溃
- **开机 / 解锁冷却**：开机或软重启后大量服务并发冷启动期间跳过修复，冷却结束后自动对账
- **同包批处理**：同应用多服务同时崩溃时只强杀一次进程，配合 10 秒包级冷却避免连环 `forceStop`
- **关闭补回**：已锁定服务被外部关闭时，经 250ms 合并窗口后立即对账补回（未锁定服务不会被复活）
- **目标可用性保护**：已卸载、已冻结的受管服务自动跳过并进入冷却，日志按小时聚合避免刷屏
- **无障碍设置入口接管**：拦截 `ACTION_ACCESSIBILITY_SETTINGS` 跳转并直达管理器，可绕过 ColorOS 的启动确认弹窗
- **无需额外权限**：模块模式下崩溃检测与开关写入均由 `system_server` 代执行，不需要 DUMP / Root / Shizuku / 写安全设置权限

### 局部关闭

在指定应用处于前台时强制关闭选定服务（即使服务已锁定保活），离开该应用后自动恢复。适用于解决部分应用界面异常、游戏掉帧、无障碍检测与额外耗电问题。

> 该功能依赖管理器自身的无障碍服务来识别前台应用。

### 日志与诊断

- 配置下发、崩溃检测、修复决策、失败原因等事件实时写入管理器日志
- 按日期分组、按服务配色、连续重复日志折叠、超长同步日志单行折叠
- 支持一键复制、分享日志文件
- 模块模式下可导出 `system_server` 侧诊断快照，无需 DUMP / Root / Shizuku

### 界面与个性化

- Material 3 卡片式界面，支持日间 / 夜间模式与多套主题色
- 隐藏多任务后台卡片、自定义常驻通知文案
- 自动 / 手动检查更新（GitHub 优先，带代理降级）

## 两种模式对比

| 能力 | 普通模式 | LSPosed 模块模式 |
| :--- | :--- | :--- |
| 服务开关 | 管理器直接写入安全设置 | `system_server` 内模块代写 |
| 崩溃检测 | `dumpsys` + 事件触发 / 定时轮询 | AMS 内部 Hook，事件驱动 |
| 额外权限 | `WRITE_SECURE_SETTINGS` + `DUMP`（ADB / Root / Shizuku） | 仅需 LSPosed 激活 |
| 检测延迟 | 取决于触发时机 | 崩溃瞬间感知，settle 后判定 |
| 定时检测 | 支持 | 不需要，相关选项自动关闭 |
| 强杀重启 | 需 Root / Shizuku | 模块在 `system_server` 内执行 |
| 关闭补回 | — | 支持（仅对已锁定服务） |
| 系统设置入口接管 | — | 支持 |
| 常驻通知 | 前台保活服务 | 无 |

## 快速开始

### 环境要求

- Android 5.0 及以上；5.1 及以下需将应用转为系统应用，Android 6.0+ 可通过 ADB / Root / Shizuku 授权
- LSPosed 模块模式需已安装 LSPosed（模块要求 API 101+，目标 API 102），作用域勾选「系统框架」
- 模块适配 Android 10 ~ 17，兼容主流 OEM 定制系统

### 普通模式

1. 安装并打开应用，按引导授予权限：

```bash
adb shell "pm grant com.accessibilitymanager.pro android.permission.WRITE_SECURE_SETTINGS; pm grant com.accessibilitymanager.pro android.permission.DUMP"
```

2. 在服务列表中打开目标服务开关
3. 点击服务右侧的锁图标加锁保活
4. 如需崩溃检测，在「设置 → 崩溃服务检测」中开启总开关（需要 `DUMP` 权限）
5. 如需强杀恢复，在「强杀应用后重启」中授权 Root / Shizuku

### LSPosed 模块模式

1. 在 LSPosed 管理器中启用本模块，作用域勾选「系统框架」
2. 重启手机使模块生效
3. 打开「设置 → 工作模式 → LSPosed 模块模式」，确认状态为已激活
4. 在服务列表中加锁，锁定列表会自动同步至模块
5. 需要时可随时切回普通模式，原崩溃检测配置会自动恢复

## 权限说明

| 权限 | 用途 |
| :--- | :--- |
| `WRITE_SECURE_SETTINGS` | 读写无障碍服务启用列表，实现应用内开关服务 |
| `DUMP` | 普通模式下执行 `dumpsys accessibility` 检测崩溃服务 |
| 通知使用权 | 监听指定应用通知被清除，触发崩溃检测 |
| 自身无障碍服务 | 解锁检测与「局部关闭」前台应用识别 |
| 自启动 / 前台服务 | 开机后恢复保活与定时检测 |

应用不会在后台静默上传任何数据：网络访问仅用于检查更新；日志上传只有在用户主动触发、且构建时配置了上传通道时才会执行。

## 测试与构建

```powershell
# 运行纯逻辑单元测试
./gradlew testDebugUnitTest

# 构建 Release APK
./gradlew assembleRelease
```

- 构建环境：JDK 17、AGP 8.13.2，Gradle Wrapper 自动下载依赖
- 产物路径：`app/build/outputs/apk/release/v<versionName>.apk`
- 可选：在 `local.properties` 中配置 `GITEE_REPO_URL`、`GITEE_ACCESS_TOKEN` 以启用日志上传通道

## 项目结构

```
app/src/main/java/com/accessibilitymanager/
├── MainActivity.java              # 服务列表、开关与保活锁
├── SettingsActivity.java          # 设置页（工作模式 / 崩溃检测 / 其他）
├── WhitelistActivity.java         # 局部关闭白名单
├── LogActivity.java               # 日志查看与导出
├── daemonService.java             # 普通模式前台保活与崩溃检测
├── ModuleConfig.java              # 管理器 ⇄ system_server 模块通信
└── probe/                         # LSPosed 模块探针
    ├── AutoRepairEntry.java       # Xposed 入口、Hook 挂载与命令路由
    ├── PackageRepairCoordinator.java
    ├── ServiceRepairStateMachine.java
    ├── RepairPolicy.java          # 无系统依赖的纯策略逻辑（可单测）
    ├── SettingsWriter.java        # 启用列表串行读改写
    ├── AmsInspector.java
    ├── ConnectionBindProbe.java   # 跨版本绑定状态探测
    └── EventLogBuffer.java
```

## 常见问题

**Q：系统设置里显示服务「已开启但无法运行」，管理器却显示正常？**

系统设置页对崩溃状态的渲染存在延迟或不刷新，判断服务状态应以管理器列表与 AMS 实际绑定状态为准。

**Q：开启 LSPosed 模块模式时提示「模块未激活」？**

请确认已在 LSPosed 中启用本模块、作用域勾选为「系统框架」，并重启手机后再开启。

**Q：模块模式下崩溃检测、定时检测等选项为什么不可用？**

模块在 `system_server` 内被动监听崩溃事件，无需主动轮询，因此相关设置会自动关闭；切回普通模式后恢复。

**Q：为什么在系统设置里关不掉已锁定的服务？**

模块会对已锁定服务的关闭做对账补回。如需关闭，请先在管理器中解锁，或切换到普通模式。

**Q：会不会复活我主动关闭的服务？**

不会。管理器只接管明确加锁的服务，崩溃与主动关闭是两种状态，不会互相误判。

**Q：必须 Root 或 Shizuku 吗？**

普通模式关闭服务只需 `WRITE_SECURE_SETTINGS`；崩溃检测需要 `DUMP`；仅「强杀应用后重启」需要 Root 或 Shizuku。LSPosed 模块模式不需要这些权限。

## 致谢

- [WuDi-ZhanShen/AccessibilityManager](https://github.com/WuDi-ZhanShen/AccessibilityManager) —— 原项目
- [Shizuku](https://github.com/RikkaApps/Shizuku) —— 免 Root 权限方案
- [LibXposed](https://github.com/LibXposed) —— Modern Xposed API
- 所有提供反馈与测试的用户

## 免责声明

本应用通过修改系统安全设置、并在 LSPosed 模块模式下 Hook `system_server` 实现功能，存在一定风险。请自行评估并在充分了解后果的前提下使用；因使用本应用导致的设备异常、数据丢失或服务中断，开发者不承担责任。

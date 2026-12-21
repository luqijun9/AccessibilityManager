<div align="center">

# 无障碍管理器

**彻底取代系统无障碍设置页 · 服务保活 · 崩溃自动恢复**

[![最新版本](https://img.shields.io/github/v/release/luqijun9/AccessibilityManager?label=Release)](https://github.com/luqijun9/AccessibilityManager/releases)
[![总下载量](https://img.shields.io/github/downloads/luqijun9/AccessibilityManager/total)](https://github.com/luqijun9/AccessibilityManager/releases)
![Android](https://img.shields.io/badge/Android-5.0%2B-3DDC84?logo=android&logoColor=white)
![LSPosed](https://img.shields.io/badge/LSPosed-API%20102-6E4AFF)
[![License](https://img.shields.io/badge/License-Apache--2.0-blue.svg)](LICENSE)

</div>

## 简介

无障碍管理器是一个可以完全替代系统「无障碍」设置页的第三方工具。支持直接开关、锁定无障碍服务，并针对各 OEM 系统的后台查杀提供保活与崩溃自动恢复。

提供两种工作模式，可随时切换：

- **普通模式**：应用内前台保活 + 崩溃检测，无需 LSPosed。
- **LSPosed 模块模式**：模块运行在系统框架内，实时感知崩溃并自动恢复，无需 DUMP / Root / Shizuku。

> 本项目 fork 自 [WuDi-ZhanShen/AccessibilityManager](https://github.com/WuDi-ZhanShen/AccessibilityManager)。

## 功能

### 服务管理

- 一键开启 / 关闭任意无障碍服务，无需进入系统设置
- 服务搜索、收藏置顶、字母索引、紧凑布局、仅显示用户应用
- 查看服务详情，开关状态实时同步
- 权限状态显示（DUMP / Root / Shizuku）与一键授权引导

### 保活与崩溃恢复

- 为服务加锁后持续保活，支持同包多服务
- 自动识别「已开启但无法运行」的假死服务并重启，不会复活用户主动关闭的服务
- 检测时机：通知清除、亮屏解锁、定时检测、开机重启
- 可选「强杀应用后重启」应对顽固崩溃（需 Root / Shizuku）
- 开机自启、延迟保活、手动关闭保活、自定义常驻通知

### LSPosed 模块模式（推荐）

- 模块运行在 `system_server`，实时监听服务崩溃，无需轮询
- 不需要 DUMP / Root / Shizuku，服务开关由模块代为写入
- 已锁定服务被外部关闭时自动补回
- 系统设置中的无障碍入口会重定向到管理器，绕过 OEM 启动确认
- 切回普通模式后自动恢复原有崩溃检测配置

### 局部关闭

在指定应用处于前台时暂时关闭选定服务，离开后自动恢复。适用于解决应用界面异常、游戏掉帧、无障碍检测与额外耗电问题。

> 需开启管理器自身的无障碍服务。

### 日志

- 记录配置、检测与修复等事件
- 按日期分组、服务配色、重复日志折叠
- 一键复制、分享日志文件

## 两种模式对比

| 能力 | 普通模式 | LSPosed 模块模式 |
| :--- | :--- | :--- |
| 崩溃检测 | `dumpsys` + 事件 / 定时触发 | 系统内实时监听 |
| 额外权限 | `WRITE_SECURE_SETTINGS` + `DUMP` | 仅需 LSPosed |
| 强杀重启 | 需 Root / Shizuku | 模块内执行 |
| 关闭补回 | 不支持 | 支持（仅已锁定服务） |
| 常驻通知 | 有 | 无 |

## 快速开始

### 环境要求

- Android 5.0 及以上；5.1 及以下需将应用转为系统应用
- LSPosed 模块模式需在 LSPosed 中启用本模块，作用域勾选「系统框架」

### 普通模式

1. 安装并打开应用，按引导授予权限：

```bash
adb shell "pm grant com.accessibilitymanager.pro android.permission.WRITE_SECURE_SETTINGS; pm grant com.accessibilitymanager.pro android.permission.DUMP"
```

2. 在列表中打开目标服务开关，点击锁图标加锁保活
3. 在「设置 → 崩溃服务检测」中开启崩溃检测
4. 如需强杀恢复，在「强杀应用后重启」中授权 Root / Shizuku

### LSPosed 模块模式

1. 在 LSPosed 中启用本模块，作用域勾选「系统框架」，重启手机
2. 打开「设置 → 工作模式 → LSPosed 模块模式」，确认状态为已激活
3. 在服务列表中加锁，锁定列表会自动同步给模块

## 权限说明

| 权限 | 用途 |
| :--- | :--- |
| `WRITE_SECURE_SETTINGS` | 读写无障碍服务启用列表 |
| `DUMP` | 普通模式下检测崩溃服务 |
| 通知使用权 | 监听通知清除，触发崩溃检测 |
| 自身无障碍服务 | 解锁检测与「局部关闭」前台识别 |

应用不会在后台静默上传任何数据，网络访问仅用于检查更新。

## 构建

```powershell
# 运行单元测试
./gradlew testDebugUnitTest

# 构建 Release APK
./gradlew assembleRelease
```

- 构建环境：JDK 17、AGP 8.13.2
- 产物路径：`app/build/outputs/apk/release/`

## 常见问题

**Q：系统设置显示服务「无法运行」，管理器却显示正常？**

系统设置页对崩溃状态的刷新有延迟，以管理器列表与系统实际绑定状态为准。

**Q：开启模块模式提示「模块未激活」？**

确认已在 LSPosed 中启用本模块、作用域为「系统框架」，并重启手机。

**Q：模块模式下为什么定时检测等选项不可用？**

模块实时监听崩溃事件，无需主动轮询，相关选项会自动关闭。

**Q：必须 Root 或 Shizuku 吗？**

普通模式下仅「强杀应用后重启」需要；LSPosed 模块模式不需要。

## 致谢

- [WuDi-ZhanShen/AccessibilityManager](https://github.com/WuDi-ZhanShen/AccessibilityManager) —— 原项目
- [GKD](https://github.com/gkd-kit/gkd) —— Shizuku 前台监听与多 ROM 兼容思路参考
- [Shizuku](https://github.com/RikkaApps/Shizuku) —— 免 Root 权限方案
- [LibXposed](https://github.com/LibXposed) —— Modern Xposed API

## 开源协议

本项目基于 [Apache License 2.0](LICENSE) 开源。

## 免责声明

本应用会修改系统安全设置，并在 LSPosed 模块模式下运行于系统框架进程，存在一定风险。请自行评估后使用，因使用本应用导致的设备异常或数据丢失，开发者不承担责任。

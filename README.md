# 知隙 Knowrift

知隙是一款本机运行的 Windows 知识检验助手。当前实现到 **M0-01 工程自检**。可以打开桌面窗口检查宿主响应，也可以单独验证 Java 和 Python 入口。此版本尚不能创建学习项目或进行知识检验。

## 开发机快速开始

在 Windows 11 x64 安装 [开发工具](docs/development/开发环境与构建说明.md)，用 PowerShell 在仓库根目录运行以下命令。首次构建需要下载工程依赖，无需模型、服务账号或密钥。

```powershell
.\scripts\doctor.ps1
.\scripts\build.ps1
.\desktop\src-tauri\target\release\knowrift.exe
```

如需指定 JDK，在各脚本后加 `-JavaHome 'D:\java\jdk-17'`。日常检查可直接运行 `.\scripts\check.ps1`。完整构建已包含这些检查。

## 从哪里读代码

| 目录 | 职责 |
|---|---|
| [desktop/src](desktop/src) | Vue 页面、宿主调用、超时及预览状态 |
| [desktop/src-tauri](desktop/src-tauri) | Tauri 主窗口和唯一的只读命令 `host_version` |
| [backend](backend) | Java 17 单 Maven 工程、Spring AI 模拟装配、工作进程消息适配与架构测试 |
| [workers](workers) | Python 离线样例及帧检查，预留独立计算进程入口 |
| [scripts](scripts) | 环境检查、构建、测试、输入摘要和依赖清单 |

[开发说明](docs/development/开发环境与构建说明.md) · [依赖与许可](docs/development/工具链与依赖清单.md) · [M0-01 验证记录](docs/development/M0-01工程初始化与验证记录.md) · [冻结开发计划](docs/plan_docs/知隙软件开发计划_V1.0.md)

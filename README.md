# 知隙 Knowrift

知隙是一款本机运行的 Windows 知识检验助手。当前实现到 **M0-02 工程联调**。打开桌面后，应用会启动本机 Java 核心、检查 SQLite 并打开空工作区。Java 和 Python 仍提供独立自检入口。

## 开发机快速开始

在 Windows 11 x64 安装 [开发工具](docs/development/开发环境与构建说明.md)，用 PowerShell 在仓库根目录运行以下命令。首次构建需要下载工程依赖，无需模型、服务账号或密钥。

```powershell
.\scripts\doctor.ps1
.\scripts\build.ps1
.\desktop\src-tauri\target\release\knowrift.exe
```

如需指定 JDK，在各脚本后加 `-JavaHome 'D:\java\jdk-17'`。日常检查可直接运行 `.\scripts\check.ps1`。完整构建已包含这些检查。

开发机 EXE 依赖同目录的 `knowrift-core.jar` 和 `dev-java.txt`，构建脚本会一起生成。双击后，全新工作区会显示“工作区已就绪，暂无项目”。[M0-02 联调与验证说明](docs/development/M0-02工程联调与验证记录.md)。

## 从哪里读代码

| 目录 | 职责 |
|---|---|
| [desktop/src](desktop/src) | Vue 页面、宿主调用、超时及预览状态 |
| [desktop/src-tauri](desktop/src-tauri) | Tauri 主窗口、工作区状态与重试、Java 核心生命周期 |
| [backend](backend) | Java 17 单 Maven 工程、SQLite、回环 HTTP/SSE、Spring AI 模拟自检、工作进程消息适配与架构测试 |
| [workers](workers) | Python 离线样例及帧检查，预留独立计算进程入口 |
| [scripts](scripts) | 环境检查、构建、测试、输入摘要和依赖清单 |

[精简开发计划 V1.1](docs/plan_docs/知隙软件开发计划_V1.1_精简版.md) · [推进台账](docs/development/M0-M3推进与验收台账.md) · [冻结开发计划 V1.0](docs/plan_docs/知隙软件开发计划_V1.0.md)

[开发说明](docs/development/开发环境与构建说明.md) · [依赖与许可](docs/development/工具链与依赖清单.md) · [M0-01 验证记录](docs/development/M0-01工程初始化与验证记录.md)

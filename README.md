# Claude Code（Android 独立终端）

> **非官方项目。** 与 Anthropic 无关，未获 Anthropic 背书。Claude、Claude Code
> 是 Anthropic 的商标。本项目把 Claude Code CLI 打包进一个独立 Android 应用，
> 方便在手机上直接使用。

一个独立的 Android 终端 App：内置 Android 原生用户态（bionic + glibc 加载器）、
Claude Code CLI 和手机能力桥。不需要安装 Termux，不需要 Root，也不需要 Ubuntu
或 PRoot。

## 功能

- 打开即进入 Claude Code 终端（保留原生 TUI、工具、Skills、Hooks、MCP）
- 内置 bash/coreutils/git/curl 等用户态，ARM64 原生执行
- 手机能力桥 `cc-api`：
  - 设备信息、打开 App/URL、通知、剪贴板、分享、应用列表、音量、振动
  - 定位、录音、系统相机拍照
  - 通讯录、短信、电话（短信/电话每次弹确认）
  - 无障碍读屏、点击、滑动、截屏（需手动开启无障碍）
- 内置 MCP 服务 `cc-mcp`：上述能力同时以 `mcp__cc_android__*` 工具提供
- 支持在文本文件里添加外部 HTTP MCP 服务器
- 统一配置 `/storage/emulated/0/CC/claude配置.txt`
- 软键盘每次启动自动重置为启用

## 安装

从 [Releases](https://github.com/OneSpotgjx/cc-terminal/releases) 下载
`cc-terminal-<版本>-arm64.apk`，允许未知来源安装。仅支持 arm64、Android 8+。

首次启动会解压运行环境并拷贝 Claude Code（约 1 分钟），需要约 1 GB 空间。

## 首次配置

启动后菜单里填：

- Base URL（Anthropic 兼容中转地址，`https://` 开头）
- API Token
- 模型名

配置保存在 `/storage/emulated/0/CC/.claude/settings.json`。

## 统一配置

`/storage/emulated/0/CC/claude配置.txt`，每次启动重新读取：

```txt
# normal = 普通审批；bypass = 跳过所有权限确认（危险）
权限: normal

[mcp]
my-tools | https://example.com/mcp | optional-token
```

- `权限: bypass` 会让 Claude 以 `--permission-mode bypassPermissions` 启动
- `[mcp]` 段一行一个 HTTP MCP 服务器；删掉一行即移除该服务器
- 旧的 `mcp.txt` 会自动迁移

## 权限说明

| 权限 | 用途 |
|---|---|
| 文件和媒体 | 配置、工作区、照片/录音/截屏输出 |
| 麦克风 | `/record` 录音 |
| 定位 | `/location` |
| 通讯录 | `/contacts` |
| 短信/电话 | `/sms` `/call`（每次 App 内确认） |
| 通知 | `/notify` |
| 无障碍（特殊权限） | 读屏、点击、滑动、截屏；需在系统设置手动开启 |

## 安全提醒

- API key 默认放在共享存储的 `claude配置`/`settings.json` 中，文件管理器和其他
  应用可能读到；共享存储上无法可靠设置 600 权限。
- `bypass` 模式会跳过所有工具确认，只应在可信任务中使用。
- 提示注入可以诱导 AI 调用短信、电话、读屏等能力；只运行可信内容。
- 本项目内置的 Claude Code 二进制来自 Anthropic，再分发存在条款风险；仅供个人
  与朋友测试。

## 构建

GitHub Actions：手动运行 `Release APK` workflow，填版本号即可。流水线会：

1. 下载 Termux bootstrap 并重定位到 `com.zzh.cc` 前缀
2. 注入 glibc 子集、启动器、`cc-api`、`cc-mcp`
3. 下载 Claude Code arm64 二进制
4. Gradle 构建 arm64 APK
5. 用仓库 Secrets 里的 keystore 签名并发布 Release

本地构建需要 JDK 17、Android SDK 36、NDK 29、Go 1.22、Python 3、patchelf。

## 贡献者

- **OneSpotgjx** — 项目发起与维护
- **Claude（Anthropic）** — 代码实现、调试与文档协助
- [Termux](https://github.com/termux/termux-app) 上游作者与贡献者 — 终端底座

## 许可证

本项目基于 [Termux](https://github.com/termux/termux-app)（GPLv3）修改，按 GPLv3
发布，源码即本仓库。Claude Code 二进制为 Anthropic 的专有软件，不在 GPL 范围内。

# Pilot

<p align="center">
  <strong>专注移动端远程控制 GitHub Copilot CLI 的原生 Android 客户端</strong>
</p>

<p align="center">
  <img alt="Platform" src="https://img.shields.io/badge/Platform-Android%208.0%2B%20(API%2026%2B)-3DDC84?logo=android&logoColor=white" />
  <img alt="Kotlin" src="https://img.shields.io/badge/Kotlin-Jetpack%20Compose-7F52FF?logo=kotlin&logoColor=white" />
  <img alt="Protocol" src="https://img.shields.io/badge/Protocol-AHP%20v1.1.0%20%2B%20AWPS-0969DA" />
  <img alt="Release APK" src="https://img.shields.io/badge/Release%20APK-~2.8%20MB%20(R8)-2EA043" />
  <img alt="License" src="https://img.shields.io/badge/License-MIT-blue" />
</p>

<p align="center">
  <a href="README.md">English</a> | <strong>简体中文</strong>
</p>

**Pilot** 是一款采用 Kotlin + Jetpack Compose 构建的原生 Android 客户端，专注于**移动端远程控制 GitHub Copilot CLI 会话**。

无需电脑端配置内网穿透或公网 IP，直接通过 GitHub Mission Control + Azure Web PubSub (AWPS) 可靠通道与 **Agent Host Protocol (AHP v1.1.0)** 连接你正在运行 Copilot CLI 的多台电脑，在手机上完成实时监控、远程审批、插队引导、发图交互、代码变更审查与跨主机切换。

---

## 核心特性

### 1. 多宿主机纳管与秒开体验
* **多电脑统一纳管**：自动发现所有在线宿主机，支持云端会话列表与宿主机直连 `listSessions` 实时对账校准（标注「宿主机活跃 / 待唤醒」）。
* **跨主机完成与待处理提醒角标 + 后台系统通知直达**：应用在后台、正在查看其他会话或在生图工作室时，其他宿主机上的后台会话执行完成（`刚完成`）或卡在审批/提问等待输入（`待处理`），不仅会在聊天顶栏与快速切换抽屉亮起角标，还会按会话推送原生 Android 系统通知，点击通知直接深链跳转至目标会话。
* **首页冷启动秒开缓存**：本地持久化最近一次宿主机与会话列表快照（持久化前自动剥离 HPKE 公钥），冷启动先秒出列表，后台静默拉新并刷新。
* **极速切换、置顶与远程新建**：聊天页顶栏点击即可呼出快速会话切换抽屉；支持云端任务置顶及本地持久化置顶；支持从宿主机项目列表（`extensions/listProjects`）或目录浏览（`resourceList`）选择工作目录新建、重命名、归档与销毁会话。

### 2. 端到端加密与弱网高可靠
* **硬件级 Android Keystore 加密存储**：OAuth Token 本地落盘采用 **Google Tink (`AES256_GCM`) + Android Keystore** 加密（支持老版本明文 Token 首次读取无感迁移），并配置 `allowBackup="false"` 与 Android 12+ `dataExtractionRules` / `backup_rules` 禁止云备份及换机传输。
* **HPKE 端到端认证**：基于 Google Tink 实现 `DHKEM_X25519_HKDF_SHA256 + HKDF_SHA256 + AES_256_GCM`（`copilot-sealed.v1`）端到端密封 OAuth Token，支持 `-32007` 认证过期无感重签。
* **网络切换秒级无感重连**：监听 Android `ConnectivityManager.NetworkCallback`，Wi-Fi ↔ 5G 切换或断网恢复时 350ms 内自动通过 AWPS `reconnectionToken` 与 AHP `reconnect` 增量回放恢复会话，无需等待心跳超时。
* **双向 900KB 自动分片 & 送达确认**：
  * 下行 `ChunkReassembler` + 上行 `ChunkEncoder`（超 921,600 字节自动拆分 `kind: "chunk"`，最大 32 MiB），避免多图/长文本/长 Plan 触发 AWPS 1 MiB 帧上限断连；
  * `ackId` 全分片送达校验，超时或被中继拒绝时自动回滚乐观消息并恢复输入框草稿。
* **超 32MB 会话增量接管**：当历史快照超过 AWPS 32 MiB 上限时，自动降级为「云端历史回填 + 增量 `reconnect` 实时接管 + `extensions/readPendingMessages` 排队恢复」。

### 3. 移动远控操作闭环
* **工具调用审批与干预**：支持一键允许/拒绝、审批前在线编辑工具入参（`editedToolInput`）、拒绝并附带结构化引导建议（`userSuggestion`）、一键切换「全部放行」（`extensions/setSessionApproveAll`）、中断与恢复生成（`chat/turnResume`）。
* **富文本 Markdown 与工具结果**：原生渲染 GFM 表格（横向滚动 + 表头/斑马纹）、带语言标签与一键复制的横向滚动代码块、左竖线引用块、可点击的 `[标题](链接)` 与裸 URL、标题/分割线/斜体/删除线及局部划词复制（`SelectionContainer`），并支持行内代码 Diff、子代理摘要与超长输出按需 `resourceRead` 展开。
* **相册发图与交互提问**：支持从手机相册选择图片压缩为 `embeddedResource` 附件发送；完整支持 `ask_user` 表单问答、Plan 拒绝反馈与跨设备草稿同步（`chat/draftChanged` / `chat/inputAnswerChanged`）。
* **Plan 与代码变更审查**：内置 Plan Markdown 在线编辑/清空（`extensions/updatePlan` / `deletePlan`）与 Todo 进度清单；支持查看会话 Changeset 统一 Diff 与执行远端操作（`invokeChangesetOperation`）。
* **宿主机监控与急救**：三段式上下文 Token 分布、压缩检查点列表与正文阅读（`extensions/listCheckpoints` / `readCheckpoint`）、关联 GitHub PR/Issue 直达、MCP 服务实时状态、后台任务/Autopilot 进度查看，以及「一键修复沙箱」（`extensions/repairSandbox`）和「强杀卡死终端」（`extensions/forceDisposeTerminal`）。

### 4. Android 原生通知与超级岛
* **Android 16/17 Live Updates & HyperOS 超级岛**：前台保活服务实时推送当前执行状态、审批等待与上下文占用。
* **锁屏/通知栏极速操控**：需要审批时推送高优提醒并附带原生「允许执行 / 拒绝」按钮；模型提问或等待介入时挂载 Android 原生 `RemoteInput`「直接回复」输入框，不打开 App 即可文字回复。正在 App 里查看该对话时，这类提醒只静默放进通知栏，不弹横幅、不响铃。
* **横竖屏自适应与触感反馈**：支持竖屏与横屏分栏输入体验，关键控制动作接入 `LocalHapticFeedback` 触感反馈。

更多协议握手与状态流转细节见 [docs/ARCHITECTURE.md](docs/ARCHITECTURE.md)。

---

## 环境要求与构建

* **JDK**：17+
* **Android SDK**：`compileSdk 37`（或按需调整为本地已安装版本）、`targetSdk 36`、`minSdk 26`
* **Gradle**：内置 Wrapper（`src/gradlew` / `src/gradlew.bat`），Gradle 9.x

### 本地构建与验证

```bash
cd src
# 设置 Android SDK 路径（或写入 src/local.properties: sdk.dir=/path/to/Android/Sdk）
export ANDROID_HOME=/path/to/Android/Sdk

# 运行 Android Lint 静态检查（Windows 请使用 .\gradlew.bat）
./gradlew lintDebug

# 构建 R8 压缩版 Release APK（约 2.8 MB）
./gradlew assembleRelease
```

本地构建会复用常驻的 Gradle daemon；只有 CI 等一次性构建才需要加 `--no-daemon`。

编译产物位于：`src/app/build/outputs/apk/release/app-release.apk`（未配置自定义正式签名时自动回退至 debug 签名，开箱即可本地编译与覆盖安装）。

### 可选自定义 Release 签名

如需使用自己的签名证书打包正式版，可在本地创建 `src/keystore.properties`（已被 `.gitignore` 忽略）：

```properties
storeFile=/path/to/release.jks
storePassword=your-store-password
keyAlias=your-key-alias
keyPassword=your-key-password
```

或设置对应环境变量：`PILOT_KEYSTORE_PATH`、`PILOT_KEYSTORE_PASSWORD`、`PILOT_KEY_ALIAS`、`PILOT_KEY_PASSWORD`。

---

## 登录与隐私说明

1. **登录方式**：
   * **浏览器设备码授权**：使用 GitHub CLI 公开 OAuth App Client ID（`178c6fc778ccc68e1d6a`，无 `client_secret`）通过标准 OAuth Device Flow 授权登录；
   * **手动粘贴 Token**：也可在已登录的电脑端运行 `gh auth token` 并直接粘贴 OAuth Token。
2. **数据与安全**：
   * 所有网络请求仅直连 GitHub 官方端点（`github.com` / `api.github.com`）及由 GitHub 签发的 Azure Web PubSub 中继地址，无任何第三方服务器；
   * OAuth Token 经 Android Keystore + Tink AES-256-GCM 加密后存储于本机私有 `SharedPreferences`，禁止云备份与换机迁移，并在发往宿主机鉴权前通过 HPKE 二次密封。

---

## 贡献者

感谢所有为 Pilot 做出贡献的开发者！欢迎提交 Issue 与 Pull Request。

<a href="https://github.com/rinceyuan/Pilot/graphs/contributors">
  <img src="https://contrib.rocks/image?repo=rinceyuan/Pilot" alt="Contributors" />
</a>

---

## 免责声明

本项目为个人开源社区作品，用于提升个人在移动端远程协作 Copilot CLI 的体验，与 GitHub 或任何公司无官方关联。使用请遵循相关服务条款与组织安全规范。

## License

[MIT](LICENSE)

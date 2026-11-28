# AI Studio 反代助手（正式版 2.21）

> 把手机变成一台随身 Gemini 反代服务器：在 Android 上联动 Termux，完成 Google AI Studio 反代服务的部署、启动、账号导入、额度监控和酒馆连接。

本项目是 [DeconstructedCube/aistudio-api](https://github.com/DeconstructedCube/aistudio-api) 的 Android 图形化封装。它不修改上游协议，只把原本零散的教程步骤、工具下载、网页跳转等集成到App和悬浮窗中。

**当前版本：2.21（versionCode 73）**\
**适用平台：Android 8.0 及以上，arm64 手机**

---

## 它是怎么工作的

- App 本身不是反代服务器。真正的反代服务运行在 **Termux** 里。
- App 通过 Termux 的 `RUN_COMMAND` 派发安装、启动及停止命令。
- App 轮询本机反代接口，把服务状态、账号数、模型数、额度和错误显示在界面与悬浮窗里。
- 部署完成、Cookie 导入后，**App 可以直接关闭**；只要 Termux 和 VPN 还在后台运行，反代就继续工作。

> 反代走的是 Google AI Studio 的网页登录态（Cookie），并非Gemini 官方 API Key。

---

## 四个页签

App 有 **4 个页签**：**反代 / 账号 / 导入 / 解疑**。App 默认打开「反代」页。

### 1. 反代

这是部署和运行的主页面，围绕「把服务跑起来」这一件事。

- **服务状态卡**：显示反代是否在线、签名引擎是否运行、已导入账号数、可用模型数。
- **地址区**：显示本机代理地址，支持一键复制地址、复制 `/v1beta` 地址、在浏览器打开管理面板。
- **首次部署**　按首次权限引导授权 Termux，然后点击「一键部署反代」。在 Termux 查看进度，部署完成后返回反代助手。
- **日常维护**（测试功能，未经测试，谨慎使用）：服务运行中显示「停止反代服务」；已经部署过但服务掉线时，会单独出现「重启反代」卡片；需要更新上游或修复环境时，使用「更新并重新编译修复」。
- **首次准备**　可直接下载 Termux，打开它完成初始化，并单独授权悬浮窗。
- **高级设置**（测试功能，未经测试，谨慎使用；默认折叠）：
  - 端口，默认 `8080`，可用范围 `1024~65535`
  - 网络代理，例如 `http://127.0.0.1:7890`，留空自动探测
  - 管理后台密码
  - 安装目录
  - 安全密钥：API 访问密钥 + 管理后台密码
  - 授予 Termux 后台静默调用权限
  - 设置 Termux 电池无限制
  - 开启唤醒锁
  - 复制部署命令、复制启动命令
- **公共网络安全提醒**：反代默认监听 `0.0.0.0:端口`，同网段设备可以访问。App 会常驻安全提醒，并在检测到公共/企业网络时弹窗，建议设置 API 访问密钥和管理密码，或直接关闭反代改用手机流量。

### 2. 账号

这是账号和实时额度管理中心。

- **实时额度检测**：不用跳转管理台，直接查看今日调用次数、今日 Token、可用账号、当前激活账号、每日配额剩余和重置倒计时。
- **账号操作**：支持启用/停用、切换下一账号、探测账号等级与邮箱、删除账号。
- **单账号明细**：展开后可以看到该账号可用模型、今日调用、Token 消耗、429 冷却、每日配额进度。
- **每日额度对照表**：按账号等级展示每日次数/Token 规则，包含单模型精确覆盖和模型订阅准入说明。
- **Cookie 失效入口**：账号 Cookie 失效时提供「前往导入页」快捷跳转。

### 3. 导入

这是账号登录与 Cookie 导入中心。

- **内置全屏登录**：点击「登录 AI Studio」开启独立全屏浏览器会话（基于 GeckoView 与随 APK 打包的内置扩展），按顶部步骤提示亲自完成 Google 登录、安全验证并进入 Playground 后，点击「导入到本机反代」即可直接发送到本机 Termux 反代，无需安装外部浏览器或 Cookie-Editor。
- **多账号导入**：每次打开「登录 AI Studio」都会开启独立会话，可逐个导入多个账号。
- **手动导入备用入口**：已有 Cookie JSON 时，可使用「粘贴 Cookie」或「从文件导入」，并保留本地导入前预检（检查链接误粘、游客 Cookie、缺少核心字段或域名异常）。

> 导入账号前需要先启动反代服务。服务未启动时，导入页会直接提示。

### 4. 解疑

这是教程、报错解释和 AI 排障的集中页。

页面顶部有常驻黄色提示：

> 报错翻译和 AI 排障助手为测试功能，未经完整测试，谨慎使用。
>
> 解疑页部分教程由 AI 生成，内容不一定准确。此前优化重点放在反代部署和 App 使用上，这部分教程尚未逐条校对修改，后续会继续更正、润色。

包含：

- **报错翻译器**（测试功能，未经测试，谨慎使用）：把 Termux 里的报错粘贴进来，点「帮我看看」，用大白话解释原因和修复方向。Termux 的普通报错通常就是白色普通文本，直接复制你看到的那段即可。覆盖端口权限、端口占用、网络下载失败、403/429、内存不足等常见问题。
- **AI 排障助手**（测试功能，未经测试，谨慎使用；默认折叠，点开才展开）：
  - 来源一：**本地反代**。直接调用你自己搭的反代模型，不需要填地址和 Key；反代服务必须先启动。
  - 来源二：**自定义（外接模型）**。支持 `Gemini（官方 Key）` 和自定义 OpenAI 兼容地址，填入地址、API Key、模型后使用。
  - 两种模式：**搭建排障** 和 **酒馆问答**。
  - AI 使用 App 提供的受限工具：`get_status` 查状态、`get_log` 读日志、`run` 执行命令、`install` 重新安装、`start`/`stop` 启停服务、`set_port` 改端口、`wait` 等待、`finish` 给结论。
  - 每一步「判断 / 执行 / 结果」都在界面上可见；明确禁止删除用户数据、`rm -rf`、格式化、修改系统设置等危险操作。
  - 酒馆问答提供常见问题快捷提问。
- **连接客户端（酒馆）**：复制本机地址，按步骤填入酒馆。
- **常见问题**：模型列表为空、403/429、App 能不能关、Termux 没装、服务掉线等。

配套的日志回传：Termux 里安装/执行命令的输出会通过 `127.0.0.1:8099` 送回 App，AI 排障助手和报错翻译器都能读到。

---

## 悬浮窗引导与状态

在「反代」页开启悬浮窗权限后，Termux 或酒馆上方会出现一个可拖动的小窗：

1. **部署**　点击「一键部署反代」，在 Termux 部署会话查看安装输出。
2. **前往导入**　反代服务上线且尚无账号时，提示前往「导入」页登录 AI Studio 或导入 Cookie；确认导入成功后自动结束悬浮窗引导。

其他能力：

- 常驻显示本机地址，点地址即可复制，并弹出「已复制地址」提示。
- 支持收起成长条：`反代：端口  地址  −  ×`。
- **排障**　悬浮窗「报错」使用已回传的日志和服务状态。暂无可用日志时，请打开 Termux 查看命令输出。
- 服务掉线时显示「反代断线了」，提供「启动反代 / 诊断」。
- 频繁掉线时会提示把 Termux 拉成小窗/分屏、关闭电池优化。

---

## 快速开始

1. **安装 Termux**  
   点击「下载 Termux」，下载完成后手动安装。首次打开时等待初始化完成。

2. **准备网络**  
   打开 VPN，确认手机能正常访问 Google。部署和运行反代都需要它，装好之后也不要关。

3. **安装并授权 App**  
   在首次权限引导中授权 Termux。需要悬浮窗时点击「去授权悬浮窗」。

4. **部署反代**  
   在「反代」页或悬浮窗点击「一键部署反代」。如果缺少 Python 或 uv，请按界面顺序点击更新和补装命令，在 Termux 查看输出。全部通过检查后，再点「一键部署反代」，在 Termux 的部署会话查看进度。
   首次部署通常需要 **5~15 分钟**，编译签名引擎时长时间没有输出属于正常现象。

5. **导入账号**
   服务状态变绿后，前往「导入」页点击「登录 AI Studio」，按顶部步骤在全屏页完成 Google 登录并进入 Playground，再点击「导入到本机反代」；已有 Cookie JSON 时也可点击「粘贴 Cookie」或「从文件导入」。
   导入成功后会自动刷新账号列表，并刷出可用模型与额度。

6. **连接酒馆**  
   在「反代」页或悬浮窗复制本机地址，打开酒馆配置。

---

## 已有 Termux 反代如何升级

请从本仓库的 Releases 下载 APK。App 标记的上一固定版维护目录在来源、提交及已跟踪文件核验通过后，可通过「一键部署反代」或「更新并重新编译修复」接续到新版。已有的上游目录可在备份后按以下步骤另装维护版，并切换 App 的部署目录。

维护版会检查项目虚拟环境的运行依赖。损坏的环境会在备份后尝试重建一次。重建失败时会尝试恢复原环境，Termux 输出会显示诊断日志和保留目录的位置。

正式 APK 在[本仓库的 Releases](https://github.com/Arigels/AIStudioProxyHelper-Stable-Release/releases)。维护版来自本仓库的 [termux-server 分支](https://github.com/Arigels/AIStudioProxyHelper-Stable-Release/tree/termux-server)，固定提交为 [853eff28ada5aea1ecb331268c71e023d99dee86](https://github.com/Arigels/AIStudioProxyHelper-Stable-Release/commit/853eff28ada5aea1ecb331268c71e023d99dee86)。

1. **备份旧实例。** 记下实际运行目录、启动命令和端口，按原有方式停止旧服务。将整个反代目录及实际生效的 `.env`、`config.yaml` 和 `data/` 备份到 Termux 私有目录。`data/` 可能包含 `accounts/`、`registry.json`、`presets.json`、`stats.json` 和 `rotator_state.json`。如设置过 `AISTUDIO_CONFIG_FILE`、`AISTUDIO_DATA_DIR`、`AISTUDIO_ACCOUNTS_DIR`、`AISTUDIO_AUTH_FILE`、`AISTUDIO_STATS_FILE` 或 `AISTUDIO_ROTATOR_STATE_FILE`，也备份它们实际指向的文件或目录。
2. **在新目录安装维护版。** 以下命令使用 Termux HOME 下的 `aistudio-api-v2-test`。如果该目录已经存在，请先选择另一个未使用的目录并相应调整命令。

   ```bash
   commit=853eff28ada5aea1ecb331268c71e023d99dee86
   target="$HOME/aistudio-api-v2-test"
   [ ! -e "$target" ] && [ ! -L "$target" ] &&
     git clone --single-branch --branch termux-server https://github.com/Arigels/AIStudioProxyHelper-Stable-Release.git "$target" &&
     cd "$target" &&
     git merge-base --is-ancestor "$commit" refs/remotes/origin/termux-server &&
     git checkout --detach "$commit" &&
     [ "$(git rev-parse HEAD)" = "$commit" ] &&
     [ "$(git config --local --get remote.origin.url)" = "https://github.com/Arigels/AIStudioProxyHelper-Stable-Release.git" ] &&
     git config --local aistudio.fixed-deploy true &&
     bash install.sh
   ```

3. **用独立数据和端口试跑。** 从备份复制兼容的 `config.yaml`、`.env` 和数据到新目录。检查配置以及环境变量中的外置路径，使测试实例只读写自己的账号及统计文件。在新目录以空闲端口启动，例如 `bash start.sh --port 18080`。确认该端口的 `GET /health` 返回 `{"status":"ok"}`。使用原有鉴权方式查看 `GET /rotation`，核对账号和配额。发出普通及流式 Gemini 请求后，再确认相应账号出现 `last_request`。
4. **切换到原端口。** 试跑通过后停止测试实例，确认旧实例也已停止。在新目录按原端口启动，把 App「高级设置」的安装目录和自用启动脚本都指向新目录。用原客户端发一条请求，在「账号」页查看对应账号的最近请求。
5. **需要时回退。** 停止新实例。如切换期间曾写入旧实例使用的外置文件，先从备份恢复这些文件。将 App 安装目录和自用启动脚本切回旧目录，按原命令和端口启动，并复核 `GET /health` 和 `GET /rotation`。

---

## 酒馆（SillyTavern）配置

1. 打开酒馆，点左上角插头图标。
2. API 类型选择 **Chat Completion**。
3. 聊天补全来源选择 **Google AI Studio**。
4. 反向代理地址填 App 复制的本机地址。
5. 代理密码：
   - 如果 App 里设置了 API 访问密钥，填那个密钥；
   - 如果没设置，随便填一个非空值即可。
6. 连接后拉取模型列表并选择模型。

> 协议必须选 Google Gemini / Google AI Studio。本项目没有 `/v1/chat/completions`，不要选 OpenAI 格式。

---

## 后台保活与恢复

- 下拉 Termux 通知，点 `Acquire Wakelock`。
- 系统电池设置里把 Termux 设为「无限制」，避免被厂商杀后台。
- App 里也提供「设置 Termux 电池无限制」和「开启唤醒锁」按钮。
- 手机重启或服务掉线后，打开 App →「反代」页点「重启反代」即可，不需要重新安装。
- App 本身可以不挂后台；反代跑在 Termux 里，保持 Termux 和 VPN 在后台即可。

---

## 常见问题

**Q：模型列表是空的？**
先确认反代服务在线，再前往「导入」页重新登录 AI Studio 或导入 Cookie；Cookie 过期、账号被风控或 VPN 不通都会导致空列表。

**Q：客户端报 403？**
多数是 Cookie 失效、账号被风控，或 VPN 节点被 Google 拦截。前往「导入」页重新登录 AI Studio 或导入 Cookie，换一个干净节点再试。

**Q：报 429？**
账号额度用完或触发限流。系统会按模型冷却并自动切换账号；也可以等冷却结束、切换下一账号或在「导入」页导入更多备用账号。每日配额按美西 00:00（PST）重置。

**Q：App 可以关掉吗？**
可以。反代服务实际运行在 Termux 里，App 只是部署和管理工具。部署、导入账号完成后可以直接划掉 App，只要 Termux 和 VPN 在后台运行。

**Q：手动粘贴 Cookie 被截断？**
不要点进输入框用输入法剪贴板粘贴。在「导入」页点击「粘贴 Cookie」按钮，或把 JSON 存成文件后点击「从文件导入」。

**Q：Termux 检测不到？**
安装后先打开一次 Termux 完成初始化，再回 App 刷新状态。

**Q：没有 Gemini 官方 API Key 能用吗？**
可以。反代主链路用的是 AI Studio Cookie，不需要官方 API Key。官方 Key 只用于「AI 排障助手 → 自定义（外接模型）」这条可选路径。

**Q：必须安装外部浏览器和扩展吗？**
不需要。App 的「导入」页已内置全屏 AI Studio 登录组件；仅在需要使用已有 Cookie JSON 备用导入时才需手动粘贴或从文件导入。

---

## 从源码构建

仓库已带 GitHub Actions 工作流，推送到 `main` 后会自动构建 APK：

1. 把源码推送到 GitHub 仓库的 `main` 分支。
2. 打开仓库 **Actions** → `Build Android APK`。
3. 等待工作流完成。
4. 在运行记录的 **Artifacts** 中下载 APK，传到安卓手机安装。

本地构建：用 Android Studio 打开项目，执行 `Build → Build APK(s)`。

---

## 安全与隐私

- Cookie、API Key、管理密码只保存在本机，请不要把包含这些内容的截图、日志或配置文件发到公开仓库。
- 反代默认监听 `0.0.0.0`，同一 Wi-Fi 下的设备可以访问。**不要在公共 Wi-Fi、公司网络、校园网直接裸奔使用**。
- 建议同时设置：
  - **API 访问密钥**：客户端调用 `/v1beta` 时必须携带；
  - **管理后台密码**：保护网页管理面板。
- App 会在检测到公共/企业网络时弹窗提醒，可一键设置密钥，或立即关闭反代。
- 使用外部 AI 模型排障时，App 会把排障所需的服务状态和日志发送到你填写的接口。

---

## 声明

- 本项目与 Google 无关联，仅是一个本地部署与管理工具。
- 上游反代内核归 [DeconstructedCube/aistudio-api](https://github.com/DeconstructedCube/aistudio-api) 作者所有。
- 请使用你自己的 Google 账号，并自行遵守 Google 服务条款。账号风控、额度限制、网络环境等风险由使用者自行承担。
- 本项目不提供、不售卖账号、Cookie 或 API Key，也不保证“无限免费”。

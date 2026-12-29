<div align="center">

# MuseMux

> **非官方声明**：MuseMux 是非官方第三方工具，与 Meta / Muse 官方无关，未获其背书。
> 本项目 fork 自 [lucaisgrowing/muse-switcher](https://github.com/lucaisgrowing/muse-switcher)（MIT），
> 原生协议层源自[叠号](https://github.com/ldjx7/multi-agent-account-manager)（Apache-2.0），许可证与版权声明见 LICENSE / LICENSE-APACHE-2.0 / NOTICE。
>
> **风险提示**：多账号与原生协议通道为非官方用法，可能触发平台风控（限流、验证乃至封号），请自行评估、后果自负。确认卡永不自动批准。
>
> **安装（macOS）**：当前为 ad-hoc 签名、未公证，首次打开请右键 App →「打开」，或在系统设置中允许。Mac 版为 arm64（Apple Silicon），需 macOS 14+。


**专为 Meta Muse（[muse.ai](https://muse.ai)）与 Muse Code 打造的超轻量原生桌面工作台**

macOS 14+ 原生（~4 MB · Swift 6 + WebKit） · Windows 10/11 原生（~4.5 MB · Rust + Tauri v2） · Android 原生（~5 MB · Kotlin + Compose） · 零 Electron

<p>
  <a href="https://github.com/zgyi9023/musemux/releases/latest"><img src="https://img.shields.io/github/v/release/zgyi9023/musemux?style=flat-square&color=0058d6&label=Release" alt="Latest Release" /></a>
  <a href="https://github.com/zgyi9023/musemux/stargazers"><img src="https://img.shields.io/github/stars/zgyi9023/musemux?style=flat-square&color=f59e0b" alt="GitHub Stars" /></a>
  <a href="https://github.com/zgyi9023/musemux/releases"><img src="https://img.shields.io/github/downloads/zgyi9023/musemux/total?style=flat-square&color=10b981&label=Downloads" alt="Downloads" /></a>
  <a href="./LICENSE"><img src="https://img.shields.io/badge/License-MIT-64748b?style=flat-square" alt="MIT License" /></a>
</p>

<p>
  <a href="./README.md">English</a> ·
  <strong>简体中文</strong> ·
  <a href="./docs/remote-relay.md">手机远程协议文档</a> ·
  <a href="https://github.com/zgyi9023/musemux/releases/latest">下载最新版</a> ·
  <a href="https://github.com/zgyi9023/musemux/issues">问题反馈</a>
</p>


</div>

---

## 账号管理
- 多账号隔离登录：每个账号独立的 WebKit 数据存储，互不串号；一键切换
- 额度看板：所有账号周用量、重置时间、额外额度一屏看清；用量 ≥90%（可调）的账号自动标注「派活避开」并在派活时真正避开

## 群聊派活（核心）
- 把多个账号拉进一个群，一条任务并行派给全体或指定成员（@成员 / @全体），支持指挥官、评审等角色模式
- **原生协议通道**：群派活走协议直连，每个群在每个账号里对应一个带名专属会话（「Switcher群聊·群名」），服务端会话隔离，**不串话、不重复发送**；发送结果不明时先对账历史，绝不盲目重发
- 协议失败自动重试一次，仍失败回退 DOM 通道，群里带「协议/DOM」徽标明示走的哪条路
- 确认卡挂起：成员遇到需要授权的确认卡时任务挂起、卡片进群等你点选，**绝不自动批准**；10 分钟超时明确失败
- 额度感知派活：成员额度耗尽或待授权时自动换人并标注；普通失败不乱换人
- 团队共享简报：群级简报带版本号，只投递变更段，成员回 ack 版本
- 增量上下文：只把成员没见过的新回复投递给它，不重复灌历史

## 附件与产物
- 图片/大文件附件进群：>2MB 走协议分片上传
- 成员生成的图片、视频、大文件自动回群，预览、播放、保存，落盘校验大小与哈希
- 产物本体增量同步（可选，默认关）：加密分片、哈希去重、容量上限可调

## 语音输入（语音转文字）
- Mac：账号页 muse.ai 输入框的「开始听写」可用（首次使用系统会询问麦克风权限；仅 muse.ai/meta.com 页面可直接请求麦克风/摄像头，其余站点默认询问）。听写结果填入输入框、由你确认发送，不是实时语音对话。
- Android：远程模式与本机群聊/单聊输入框旁有麦克风按钮，系统语音识别转文字填入输入框（追加到已有内容、可编辑、不自动发送）；首次使用需授予录音权限，拒绝后有设置引导，本机无识别服务时请改用输入法语音。本机账号页听写仅对 muse.ai/meta.com 授音频，摄像头默认拒绝。

## 单聊与外部成员
- 工作台单聊：Muse 账号与 API/CLI 外部成员并列可选，复用群里配好的外部成员配置
- API 成员流式回复、历史持久化并双端同步；可停止生成、失败明确重试
- 模型选择器：单聊和群聊输入框旁可选模型，按对话/成员记住并同步，消息标注实际模型；API 成员自动拉取模型列表可搜索（Muse 账号协议不支持指定模型，显示「默认模型」禁用，不做假选择）

## 记忆备份
- 每账号定时自动备份记忆（默认每天，可调 6 小时/每周/关，错过自动补跑），加密存储，每账号保留最近 10 个版本
- 恢复到新账号：合并去重或覆盖两种模式，恢复后自动抽查 3 个问题验证继承效果
- 快照不含密码/Cookie 等凭据，不完整快照不入库

## 双端同步（Mac + Android）
- 自备 WebDAV（NAS 即可）端到端加密增量同步：账号元数据、群配置、消息、会话绑定、设置
- Cookie 登录态不同步，每台设备各自登录；同步口令 ≥12 位，加密包无明文
- 冲突保留副本可查看清理；删除传播不复活；自动同步默认关，手动开启后每 5 分钟增量

## 搜索与归档
- 跨群全文搜索并跳转定位；按群导出 Markdown/JSON
- 归档修剪：保留天数+条数双条件，修剪前强制备份确认

## 自动化接口
- 本机派活 API（仅 127.0.0.1，token 鉴权）：外部程序可查成员额度、建群、派活、查状态、催办，还可只读拉各账号单聊会话列表与消息（`GET /sessions`、`GET /messages`，limit 钳制，不发送不批准）——主账号调度、成员干活的全自动流水线
- 审批通知接口（Mac）：群聊/单聊/记忆备份的确认卡汇聚后经企业微信群机器人 / QQ 通用 webhook 通知（分别配置/启停/发送测试，摘要脱敏，每张卡只通知一次+超时提醒一次；地址与密钥只存本机 0600 文件，通知绝不自动批准）
- **账号页审批监控（v1.13.9，Mac，默认开）**：同时轮询每个已登录账号自己的页面（休眠页面周期唤醒探测；已释放冷账号轮流短暂唤醒、不占预热名额），不在任何群聊/单聊里的账号出现确认卡也会推 QQ/企业微信并显示在手机审批页（标注「账号页面」）；与同账号群聊/单聊/记忆备份卡去重只推一次。账号页卡无协议 approvalId，手机仅显示、按钮禁用，不能代批，需回 Mac 账号页处理，绝不自动批准。开关：设置 → 审批通知接口 →「监控账号页审批」；不改变自动审批策略。
- **手机远程附件（v1.13.9，v1.13.11 通道感知限额）**：远程单聊/群聊/派活可发照片与附件（相册多选 + 文件选择，预览/移除、大图压缩开关、传输进度）。限额按通道区分：**局域网直连——最多 10 个，单文件与总大小不限制**（超大文件只提示传输可能耗时，不拦截）；**公网中继——最多 10 个，单文件 ≤50MB、总计 ≤100MB**，超限明确提示并建议切局域网直连。Mac 按帧实际来源通道（局域网 E2E 会话 / 中继）套限额，不信客户端声明，限额经 hostInfo 按当前通道下发。附件经绑定设备加密通道（中继 E2E / 局域网 E2E，绝不走明文局域网）分片传到 Mac，校验类型/大小/sha256/文件头后随消息发出，失败重试断点续传且不重复发送。仅绑定设备可用。手机本机独立端（本机群聊/单聊）附件：最多 4 个、不限制大小（官方页面自身上限除外，超限由平台拒绝并如实报错）。Mac 本机附件不变。

## 安全默认值
- 本地代理、Relay、Shared Vault、第三方插件、Cookie 导入导出等高风险功能全部保留但**默认关闭**，开启有风险提示
- 确认卡永不自动批准；凭据只经内存管道传递，不落盘、不进日志
- 自动更新只查本仓库 Release，下载校验 sha256

## 安装（Mac）
- 免费 ad-hoc 签名：首次打开请右键 App →「打开」，或在系统设置→隐私与安全性里点「仍要打开」
- 目前提供 Apple Silicon（arm64）版

## 风险提示
- 多账号与原生协议通道为非官方用法，存在账号风控风险，请自行评估；建议小号先行、重要账号勿入
- 本工具不收集任何数据；所有登录态与数据只存在你自己的设备和你自备的 WebDAV 上

> 验证状态：协议派活、附件/产物回群、记忆备份闭环已用真实小号验证；真实确认卡、真 NAS WebDAV 同步、Android 真机全链路尚在真机验证中，欢迎反馈。


---

## 核心能力一览

| 模块 | 核心特性 |
| :--- | :--- |
| **多账号容器隔离** | OS 级独立沙箱（macOS `WKWebsiteDataStore` / Windows `WebView2 Profile`），零串号、`⌘1–9` / `Ctrl+1–9` 秒切、自动休眠省内存 |
| **独立代理与认证中继** | 单账号独立 HTTP / SOCKS5 代理与自定义时区；Windows 内置本地回环认证中继（支持 `user:pass` 与 `?front=host:port` 前置链式代理）并自动脱敏 |
| **Muse Code 供应商热切** | 安全管理 `~/.config/muse/settings.json`，内置 7 大预设 + 本机回环热切代理（API Key 不落盘、免改终端环境变量） |
| **全景用量统计看板** | Muse 站内分账号额度增量 / 轮次 / 估算 Token + 站外 BYOK 精确 Token 统计，支持 14 天趋势图与 CSV / JSON 导出 |
| **手机远程（Muse Relay，v1.12）** | Android App 以原版 Switcher 界面实时同步 Mac 的账号/额度/单聊/群聊：自建 Cloudflare Workers 端到端加密中继或局域网/Tailscale 直连，设备绑定配对、手机审批（中继与局域网直连均可；仅已绑定设备，确认卡详情与决定端到端加密、设备签名防重放，一次点选即提交，签名留痕，绝不自动批准）、审批状态同步进历史、手动忽略、通知、保活引导 |
| **多账号共享库与限额接力（`v1.9.1`）** | 每日按号备份任务/Agent/Skills/`soul.md` 至 Google Drive / iCloud / OneDrive 或 WebDAV，支持指定账号互读与限额自动紧急接力链 |
| **原生安卓客户端（`v1.9.1`）** | Kotlin + Jetpack Compose 原生多 Profile WebView 隔离切换，支持 `.musebackup` / WebDAV 跨端互通（工具权限自动审批为可选项，默认关闭） |
| **多账号群聊室（`v1.9.0`）** | 指挥官派活模式 + 4 套场景模板、发图与 Mermaid 流程图渲染、一键高清分享长图（自动脱敏）、2–5 轮自主讨论、随时停止与引用追问 |
| **Skill、插件与加密同步** | `SKILL.md` 技能库、可选工具权限自动审批（默认关闭；关闭时确认卡一律挂起等你点选）、`.musebackup` / WebDAV 跨端加密同步 |

---

## 主要功能详解

### 1. 多账号硬隔离、独立代理与跨号续聊
- **系统级会话隔离**：每个账号独占独立 UUID 容器，Cookie、`localStorage` 与 `IndexedDB` 完全隔离；支持多格式 Cookie 导入（JSON / `cookies.txt` / HTTP Header）、分组标签与置顶。
- **单账号独立代理（含 Windows 认证回环中继）**：支持 `http://`、`socks5://` 以及带用户名密码的 `socks5://user:pass@host:port` 住宅代理，内置延迟测速与密码脱敏显示。
- **智能额度路由 & 无缝续聊**：自动追踪各号基础额度、重置时间与额外额度；一键跳转「⚡ 最充裕号」，额度耗尽时点「↪ 续聊」自动提取对话上下文带入新账号继续对话。

### 2. Muse Code 供应商切换与本机回环热切代理（`v1.8.0`）
- **安全读写配置**：可视化管理本机 `~/.config/muse/settings.json`（首次编辑自动生成 `.muse-switcher.bak` 备份，保留原有 `mcp_servers` 等配置，随时一键恢复 Meta 官方默认）。
- **内置 7 大开箱预设**：本地 **Magpie**（`http://127.0.0.1:3425/v1`，`auth: none`）、**OpenRouter**、**Gemini（OpenAI 兼容端点）**、**OpenAI / GPT**、**Claude（兼容网关）**、**DeepSeek** 与 **自定义中转 / 本地网关**。
- **本机回环热切代理（`127.0.0.1:18421/v1`）**：明文 API Key 不落盘写入配置文件；客户端切换供应商立即生效，无需重设终端 `META_API_KEY` 环境变量，零缓冲透传流式响应并自动统计用量。

### 3. 全景用量统计看板（`v1.8.0`）
- 支持按 **今日 / 近 7 天 / 近 30 天 / 全部累计** 筛选与 14 天趋势图，一键复制 **CSV / JSON** 报表。
- **站内 Muse 分账号统计**：实测记录各账号官方额度百分比增量（`+X%`）、对话轮次与估算 Token（`≈`）。
- **站外 BYOK 精确统计**：按供应商与模型汇总 **Muse Code 回环代理** 与 **群聊室外部 API** 的请求数和输入 / 输出 / 总 Token。

### 4. 手机互联（Muse Relay）
无需在手机浏览器反复登录切号，扫码 3 秒把电脑端全部 Muse 账号装进口袋（支持「添加到主屏幕」全屏运行）：

| 连接模式 | 适用场景 | 部署与加密 |
| :--- | :--- | :--- |
| **局域网 / Tailscale 直连** | 同一 Wi-Fi 或 Tailscale 内网 | 零配置扫码即用 · 本地直连 + 随机 Bearer Token |
| **4G/5G 端到端加密中继** | 出门通勤跨网络远程使用 | 1 分钟免费部署个人 [`relay-worker/`](./relay-worker/README.md) · 256 位 `AES-256-GCM` 端到端加密，中继零存储 |

- 同步电脑端真实对话历史与图片，iOS 风格单手底部抽屉切号，支持远程群聊与一键批准工具授权；内置「三步中继体检」与「终端报错排障助手」。
- Android 原生 App 可改为「设备绑定」模式（一次性配对码+校验码核对+本机确认、单设备可撤销、P-256 ECDH 会话密钥）：手机只能远程派活/查状态/催办，确认卡只看不批。协议见 [`docs/remote-relay.md`](./docs/remote-relay.md)。旧版网页配对码等同密码，勿截图外传。
- **同步登录态到手机（v1.13.7，手动 · 仅局域网）**：默认关闭、不会自动同步。Mac「手机互联 → 同步登录态到手机」逐个勾选账号（默认不全选）并确认风险后，手机在同一局域网/Tailscale 内点「接收」，经绑定设备端到端加密通道（P-256 ECDH + AES-256-GCM，签名 nonce 防重放）一次性交付，手机本机模式免重登独立运行。**公网中继禁止传输 Cookie**；只传 muse.ai/meta.com 必要登录 Cookie，不传密码/其他站点。手机端以 Android Keystore 加密存储、标注「同步登录」、可逐账号清除。风险：同步后手机持有登录钥匙，双设备在线可能触发平台风控，手机丢失可能被直接进入账号——请只同步需要的账号。
- **对话隔离（v1.13.8）**：单聊/群聊每对话两个开关「同步到其他设备」（默认开）与「记忆隔离」（默认关；关同步时自动开、可手动关）。仅本机对话另一端不可见、不进跨端快照/简报投递/记忆备份同步，标注「仅本机·已隔离」；记忆隔离开则不注入共享上下文/简报/技能并使用独立协议会话。边界：Mux 保证不跨设备同步、不串上下文，但平台账号自身记忆是否学习由平台决定，Mux 无法保证零污染——强隔离请用专用账号。
- **手机登录态管理（v1.13.7）**：Mac 列出已同步到绑定手机的账号（同步时间/设备/状态），可逐账号「让手机登出」或全部登出。指令经主机签名下发（中继/局域网均可，不含 Cookie），手机收到立即清除同步 Cookie 与 WebView 登录态并回报；离线排队、下次连接先执行。边界：这只是让手机本地登出失效，不注销账号本身、不影响 Mac 登录；服务端会话彻底失效需改密码或平台「登出所有设备」，Mux 不代做。

### 5. 多账号群聊室大升级（`v1.9.0`）、`SKILL.md` 与加密同步
- **协议通道 + DOM 回退（macOS）**：群派活优先走内置 Rust 协议 sidecar（protocol-sidecar/，抽自 ldjx7/multi-agent-account-manager，Apache-2.0，见 NOTICE），发送到带名会话「Switcher群聊·<群名>」；Cookie 与提示词只走 stdin。发送前失败重试一次后回退 WebView DOM，发送后未确认走 history 对账不重发，确认卡在群 UI 挂起等你决策（绝不自动批准）。可在设置全局开关或按账号关闭。
- **指挥官派活模式 & 4 套场景模板**：将多个 Muse 账号、OpenAI 兼容 API（可从 Muse Code 一键同步）与本地 CLI（Claude Code / Codex CLI）拉入同一群聊；支持 **指挥官模式**（总指挥拆解派活 → 专家并行执行 → 终局汇总拍板）、并行讨论、评审流与 A2A 接力，内置代码审计/产品头脑风暴/深度研报/文案策划 4 套开箱模板，按勾选顺序指定 `#1 指挥官`。
- **富媒体发图、Mermaid 图表与一键高清分享长图**：支持粘贴/拖拽/上传图片（最多 4 张，带 Lightbox 大图预览与保存）、原生 Markdown + 纯 SVG **Mermaid 流程图/时序图/状态图/饼图**渲染，以及一键生成 **2x Retina 高清分享长图 PNG**（支持深浅色卡片与自动隐藏邮箱/API Key）。
- **精细化交互控制**：支持随时 **一键停止生成**（即时中止 WebView / API / 本地 CLI）、**2–5 轮自主多轮讨论** 与 **引用追问**。
- **Skill、自动审批与跨端同步**：支持 `SKILL.md` 技能库、页内 `/slash` 补全、工具权限自动审批（支持优先点击「总是允许」与全量工具/联网权限自动放行），以及 macOS ↔ Windows 通过 `.musebackup`（`PBKDF2-SHA256` + `AES-256-GCM`）或 WebDAV 无损互通。

---

## 下载安装与源码构建

前往 **[GitHub Releases](https://github.com/zgyi9023/musemux/releases/latest)** 下载最新版：

- **macOS 14+（Apple Silicon）**：`MuseMux-1.13.11-macos-arm64.zip`（附 `.sha256` 校验文件，解压前先核对）
  > ad-hoc 签名、未公证：首次打开请右键 App →「打开」，或在系统设置中允许；如仍提示「已损坏」，在终端执行 `xattr -cr "/Applications/MuseMux.app"`。
- **Android 8.0+（APK）**：`MuseMux-1.13.11.apk`
  > 与旧版同签名/同 applicationId，覆盖安装不丢配对与数据。远程模式需与 Mac 配对（自建中继或局域网直连，见上）；本机登录模式可独立使用。
- **Windows**：本版无预编译安装包，可按下方从源码构建。

<details>
<summary>从源码本地构建与运行测试</summary>

```bash
# macOS (macOS 14+, Swift 6, Node.js 20+)
npm install
npm run build:app   # 生成 dist/MuseMux.app
npm start           # 构建并启动

# Windows (Rust stable, Node.js 20+)
npm install
npm run build:win   # 生成 NSIS 安装包

# 类型检查与单元测试
npm run typecheck
npm test
```

</details>

---

<a id="community"></a>
## 社区

- **仓库与文档**：[github.com/zgyi9023/musemux](https://github.com/zgyi9023/musemux) · [手机远程协议](./docs/remote-relay.md)
- **问题反馈与功能建议**：[GitHub Issues](https://github.com/zgyi9023/musemux/issues)

---

## License & Star 趋势

本项目基于 **MIT** 协议开源，protocol-sidecar/ 为 Apache-2.0（见 NOTICE 与 LICENSE-APACHE-2.0）。

<a href="https://star-history.com/#zgyi9023/musemux&Date">
 <picture>
   <source media="(prefers-color-scheme: dark)" srcset="https://api.star-history.com/svg?repos=zgyi9023/musemux&type=Date&theme=dark" />
   <source media="(prefers-color-scheme: light)" srcset="https://api.star-history.com/svg?repos=zgyi9023/musemux&type=Date" />
   <img alt="Star History Chart" src="https://api.star-history.com/svg?repos=zgyi9023/musemux&type=Date" />
 </picture>
</a>

## 全自动派活 API（v1.9.9，Mac）
设置 → 常规与保活 →「全自动派活 API（本机）」开启后，本机 127.0.0.1:18422 提供带令牌接口（令牌在应用数据目录 dispatch-api-token，0600；请求头 X-Dispatch-Token）：GET /health、GET /members、GET /groups、POST /groups、POST /dispatch {member?, group?, text, attachments?[Mac 本地图片路径]}、GET /dispatch/:id（状态含 waiting_confirmation，确认卡仍挂起不自动批准）、POST /dispatch/:id/nudge；只读单聊：GET /sessions?account=<账号名>&limit=（上限 100）、GET /messages?account=<账号名>&session=<会话id|direct:id>&limit=（上限 50，不填 session 为当前会话；账号忙碌时只读当前会话）。派活复用群聊协议通道带名会话。默认关闭。审批通知接口在同一设置区配置（企业微信/QQ webhook，见上）。

## 打赏支持

如果 MuseMux 对你有帮助，欢迎微信打赏支持开发（自愿，不影响任何功能）：

<img src="./assets/wechat-donate.png" alt="微信打赏" width="220" />

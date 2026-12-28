# MuseMux 远程中继与 Android 设备绑定设计（M1）

状态：设计定稿待 Mac/Android 两端按本文实现；中继 Worker v3 已部署验证（M2，见 §9）。
中继代码开源，随 MuseMux 发布（仓库 `relay-worker/`，本文同步至 `docs/remote-relay.md`）。
本文不含任何账号邮箱、accountId、token。

## 0. 结论先行

- **不重造中继**。复用现有通道：Mac `RelayService.swift`（URLSessionWebSocketTask、心跳 15s、
  看门狗 34s、断线 3s 重连、睡眠关 WS/唤醒重连、NWPathMonitor）、`relay-worker`（DO 按 room 分片、
  host Bearer 首连绑定、512 KiB 帧、180 帧/10s 频控、presence/pong/host_offline）、
  PWA `src/mobile/transport.ts`。默认关闭（`RelayConfig.enabled=false`，且 relayUrl 为空不连公网）。
- **配对模型增量升级**：现有对称 `e2eeKey` 直嵌二维码保留给旧 PWA（legacy 模式）；
  Android 原生走新增 **bound-device 模式**：一次性配对令牌 + 设备 P-256 身份密钥 +
  Mac 侧校验码确认登记 + 每会话 ECDH 派生独立会话密钥 + 可单设备撤销。Android 永远拿不到
  房间对称 key。
- **不做 P-256 全量替换**（理由 §3）：收益主要是前向保密与单设备撤销，叠加方案对 Android
  已全部拿到；全量替换要同时改 Mac/PWA/LAN 三条路径并使所有已配对设备失效，成本与风险不成比例。
- 手机权限仅派活类：新增 `relay.dispatch*` 方法集（§7），bound 设备白名单强制；
  终端、文件系统、Cookie、任意 RPC、Mac 本地路径附件一律禁止。
- 确认卡：**1.11.0 起已绑定手机可远程审批**（§7.3 二期）：结构化卡片 + Mac opt-in 开关（默认关）+ 设备密钥签名决定 + 60 分钟远程窗口 + Mac 审计留痕；绝不自动批准、超时不默认批准。

## 1. 现状与短板（摸底结论）

| 项 | 现状 | 短板 |
|---|---|---|
| 帧 | `{v:1,type:"e2ee",id,iv,ct}`，AES-256-GCM，iv/ct 标准 base64，ct=密文‖16B tag；内层 `{id,method,params,ts,dir:"c2h"/"h2c",roomId}`，90s 时钟窗 + `id:iv` 重放缓存 120s | 无 AAD（帧头可被中继改 id 串话到别的 pending 请求，靠内层 id 兜底）；随机 iv 共用长期 key |
| 配对 | 二维码 `#relay=&room=&key=` 直嵌 32B 对称 key；host token = hex(SHA256("muse-relay-host:"‖key)) | 拿到二维码照片 = 永久全权（现有 RPC 含 sendChat/approvePending 等）；不可单设备撤销；无设备身份 |
| roomId | `generateRandomHex(12)` = 24 hex（96 bit） | client 无鉴权时 roomId 即门票，96 bit 在线猜测不可行但余量偏小；新房间升 128 bit（§5.4） |
| client 鉴权 | 无，知道 roomId 即可连入发帧（解密失败被 Mac 丢弃） | 可刷帧耗额度/骚扰；host 回帧广播给房间内所有 client（密文，泄漏流量元数据） |
| RPC | `relay.snapshot/getChat/sendChat/sendGroup/approvePending/...`，无 dispatch 系列；`rpcHandler(method,params)` 无调用者身份 | 需新增 dispatch 方法 + 调用者作用域 |
| 二维码 | `mobileBaseUrl` 为空时 `buildRemotePairUrlLocked()` 返回 nil，公网二维码不生成 | Android 需裸参数载荷，不依赖自托管 PWA 页面（§5.1） |

## 2. 失败预演（半年后失败倒推）

| # | 失败模式 | 概率/影响 | 预防与止损 |
|---|---|---|---|
| 1 | workers.dev 域名 WS 被 Cloudflare 安全策略拦截（**已实测发生**，§9）：HTTP 健康检查正常、WS 升级 403 "WebSocket Connection Blocked"，VM/Mac 住宅网络均如此 | 已发生/高 | 中继绑自有 zone 自定义域名（zone 的 websockets 设置可控）；workers.dev 仅作备用。Mac 探活除 `/health` 外应加一次 WS 升级自检，403 时明确提示换自定义域名而非无限重连 |
| 2 | 免费额度耗尽：心跳 15s×2 端 + 刷帧攻击 | 低/中 | DO hibernation 下空闲不计 duration；WS 消息按 20:1 计 DO 请求（§8 估算日耗 <2%）。超限时免费计划是**报错停服而非扣费**；中继已有频控/房间上限。止损：关中继开关即停 |
| 3 | 配对中间人：恶意中继/二维码被拍 | 中/高 | 一次性令牌 5 分钟、5 次尝试上限；二维码含 Mac 身份公钥指纹，手机 pin 公钥；双方 6 位 SAS 校验码人工核对 + Mac 侧点确认才登记。legacy 二维码被拍仍是全权——UI 须提示 legacy 码等同密码，建议逐步停用 |
| 4 | 配对码/令牌爆破 | 低/高 | 令牌 128 bit；手输短码 40 bit + 5 次失败即作废 + 中继 pending 上限 2 条/180s；Mac 侧尝试计数持久化，重启不清零 |
| 5 | 重放：录制帧重发触发重复派活 | 中/高 | legacy 已有 ts 窗+重放缓存；bound 帧加单调 seq + 会话密钥每连接更换，旧会话帧无法解密；`dispatch` 带 `clientRequestId` 幂等去重 24h，重试不重复派活 |
| 6 | Mac 睡眠/合盖断连，手机派活丢失 | 高/中 | 现有睡眠关 WS + presence hostOnline=false + host_offline 明确错误；手机本地排队（带 clientRequestId），Mac 唤醒重连后自动补发，UI 显示"已排队/电脑离线"，不假装已发送。中继不做存储转发（一期） |
| 7 | Android 后台保活被杀（Doze/国产 ROM） | 高/中 | 不承诺后台常连：可选保活前台服务（默认关、通知栏明示、说明耗电）+ 保活引导（通知权限/电池优化白名单/自启动跳转）；无 FCM 等第三方推送，App 被彻底杀且保活未开时收不到审批通知，打开 App 补拉待审批列表——UI 明说 |
| 8 | Relay 滥用/DoS：知道 roomId 刷连接刷帧 | 中/中 | bound 设备需 per-device token 才算 paired；pending 隔离（只能发 pair 帧、2 条、180s）；legacy 连接仍无鉴权但帧解密失败即弃 + 频控 180/10s + 房间 16 连接上限。roomId 升 128 bit |
| 9 | 密钥丢失/设备丢失 | 中/高 | 手机丢：Mac 设备列表一键撤销（中继 revoke 踢线 + 删登记），旧 token/身份立即失效。Mac 身份私钥丢：生成新身份+新 room，全部设备重新配对（legacy key 同步轮换）。身份私钥存 Keychain/Keystore 不可导出，一期不做云备份 |
| 10 | DO hibernation 后内存状态丢失 | 中/低 | 中继状态只放 DO storage（hostTokenHash、allow 表）与 socket attachment（device/paired）；频控计数在内存，休眠重置可接受。Mac/Android 不假设中继记得会话 |
| 11 | 协议双端实现不一致（签名编码、ECDH 共享秘密填充） | 中/中 | 本文固定编码（§6）+ 测试向量（§6.6）；两端先过向量再联调 |
| 12 | 确认卡远程批准被滥用/所见非所批 | 低/高 | 1.11.0 二期（§7.3）：仅 bound 设备 + Mac opt-in（默认关）+ 结构化摘要/选项所见即所批 + 设备密钥签名 + 60 分钟窗口过期回 Mac + 手机一次点选即提交（1.13.4 起无二次确认弹窗）+ 审计留痕；legacy/令牌-only LAN 明确拒绝决定；1.13.5 起已绑定设备可经 LAN E2E 会话审批（§7.3） |

## 3. 加密选型

| 方案 | Swift (CryptoKit) | Android (minSdk 26, OkHttp 已有) | 结论 |
|---|---|---|---|
| **P-256 ECDH + HKDF-SHA256 + AES-256-GCM；P-256 ECDSA 身份签名** | `P256.KeyAgreement` / `P256.Signing` 原生；私钥可入 Keychain | Keystore 原生 EC secp256r1（签名可硬件-backed）；`KeyAgreement.getInstance("ECDH")`、`Cipher("AES/GCM/NoPadding")` 原生，零新依赖 | **选定** |
| X25519 + ChaCha20-Poly1305 | CryptoKit 原生 | Keystore 无 X25519（需 Tink/BouncyCastle 额外库，且身份私钥无法硬件-backed）；ChaChaPoly Cipher API 28+ 才有，minSdk 26 需回退 | 否决：Android 需引库、身份密钥降级 |
| 全量替换现有对称 key（PWA 也改 ECDH） | 改 RelayService 全部加解密 | WebCrypto 支持 P-256，但 PWA 配对/存储/迁移全改；已配对设备全失效；LAN 模式另有一套 token | 否决：叠加方案已满足设备绑定/撤销/前向保密（Android 侧），legacy 保留兼容并明确标注风险，迁移路径见 §5.5 |

## 4. 中继层（Worker v3，向后兼容小改）

部署名 `musemux-relay`，DO 类 `RelayRoom`（SQLite 后端，免费计划必需），
绑定名 `RELAY_ROOM` 不变。相对仓库现有 v2 的改动（旧 PWA/Mac 零改动兼容）：

1. `GET /healthz` 别名（响应同 `/health`：`{ok,service:"muse-switcher-relay",version:3,authHeader:true,deviceBinding:true}`；
   Mac 现有探活认 service 名 + version≥2，保持不变）。
2. client 连接可选 `&device=<deviceId>`（16–64 位 `[A-Za-z0-9_-]`）：
   - 已登记设备（host 经 relay-control allow 注册 token 哈希）：必须带
     `Authorization: Bearer <deviceRelayToken>`（OkHttp 可设头；浏览器场景可用
     `Sec-WebSocket-Protocol: musemux.auth.<token>`），否则升级 403。
   - 未登记设备 = pending：只能向 host 发 `{type:"pair"}` 帧，其余帧回
     `{type:"error",id,message:"unpaired_forbidden"}`；每房间最多 2 条 pending；
     连接 180s 后发帧回 `pairing_timeout` 并以 4008 关闭。
   - 无 `device` 参数 = legacy PWA，行为与 v2 完全一致。
3. 单播：host 帧带 `"to":"<deviceId>"` 时只投递该设备 socket；无 `to` 仍广播（兼容）。
   目标不在线回 `{type:"error",id,message:"peer_offline"}`。
4. host-only 控制帧（不转发）：`{type:"relay-control",op,device,tokenHash?,id?}`，
   op ∈ `allow|revoke|promote|kick`；中继回 `{type:"relay-ack",id,op,device}`。
   `promote` 把当前 pending socket 就地升为 paired（配对在同一连接完成时用）；
   `revoke` 删 allow 记录 + 踢线（先发 `{type:"error",message:"kicked"}` 再 4003 关闭）。
5. 同 device 重连替换旧 socket（4001 `replaced`）；host 重连替换旧 host（沿用 v2）。
   device/paired 状态存 socket attachment，hibernation 后不丢。
6. 不变：host 首连绑定 token 哈希（TOFU）、512 KiB 帧上限、180 帧/10s/连接频控、
   房间 16 client 上限、presence/pong/host_offline 形状。

中继可见的只有：roomId、deviceId、帧类型/大小/时序、pair 握手中的公钥与设备名。
RPC 内容、派活文本、回复全部在密文内。

## 5. 配对与设备绑定

### 5.1 二维码裸参数载荷（Mac 侧改法）

现有 `buildRemotePairUrlLocked()` 在 `mobileBaseUrl` 为空时返回 nil——那是 PWA 页面地址，
Android 原生不需要。Mac 新增独立函数（不改旧函数）：

```swift
func buildAndroidPairPayloadLocked() -> String? {
  // 前置：config.enabled && !config.relayUrl.isEmpty；不查 mobileBaseUrl
  // 生成一次性配对会话（见 5.2）后拼 musemux://pair?... 供二维码渲染
}
```

载荷（URL query，值 percent-encode）：

```
musemux://pair?v=2&relay=https://relay.example.com&room=<roomId>
  &host=<hostDeviceId>&hfp=<host身份公钥指纹前16hex>
  &pt=<一次性配对令牌 base64url 22字符>&exp=<unix秒>
```

- `pt`：128 bit 随机，Mac 内存保存 `{ptHash, exp=now+300s, attempts=0}`，用后/过期/5 次失败即焚。
- `hfp`：SHA256(host 身份公钥 SPKI DER) 的 hex 前 16 位；完整公钥在握手时由 Mac 出示，
  手机校验指纹一致后 pin（防中继换钥）。
- 手输备选：Mac 同时显示 8 位短码（Crockford base32，40 bit，由
  `HMAC-SHA256(pt,"musemux-manual")` 前 5 字节编码）+ relay 地址/roomId 分组显示；
  手机手输时以短码代替 pt 证明（Mac 比对，同样 5 次上限）。短码路径安全性弱于扫码，UI 标注。

### 5.2 配对流程（时序）

```
Mac: 开启中继(手动) → 连 /ws?room&role=host (Bearer hostToken)
Mac: 点「添加设备」→ 生成 pt/exp → 显示二维码 + 短码
Android: 扫码 → 生成/读取 Keystore P-256 身份密钥 → deviceId(§6.1)
Android: 连 /ws?room&role=client&device=<deviceId>   (pending, 无 token)
Android→Mac  {v:2,type:"pair",id,phase:"hello",deviceId,deviceName,platform:"android",
              idPub,ephPub,nonceC,ptMac|manualCode,ts,sig}        (§6.3 签名)
Mac: 校验 ptMac=HMAC-SHA256(pt, transcript) 或短码；attempts++，失败>5 焚 pt
     校验 sig、ts 窗 90s、deviceId 与 idPub 绑定关系
Mac→Android  {v:2,type:"pair",id,phase:"welcome",hostDeviceId,hostIdPub,ephPub,nonceH,ts,sig}
双方: ECDH→会话密钥(§6.2)；计算 SAS 6 位码(§6.4)并各自显示
用户: 核对两端 SAS 一致 → 在 Mac 点「确认绑定」（手机可点「一致」仅作提示，不替代 Mac 确认）
Mac: 登记设备 {deviceId,idPub,deviceName,createdAt,lastSeenAt,scope:"dispatch"}
     生成 deviceRelayToken(256 bit)，经 relay-control allow 注册其 SHA256 hex，
     再 relay-control promote 当前 socket
Mac→Android  e2ee2 帧内 {kind:"pair.accepted",deviceRelayToken,hostName,appVersion}
Android: 存 {relay,room,hostDeviceId,hostIdPub,deviceRelayToken}（Keystore 加密存储）
之后: 断开重连走 §5.3 已绑定握手；pt 已焚，二维码不可复用
```

任一步失败/超时（pending 180s）：Mac 显示原因，pt 作废需重新生成二维码。不存在免确认直连：
没有 Mac 点确认，设备不登记、拿不到 relay token、发不了 e2ee2 帧（中继隔离 + Mac 无会话密钥双重拒绝）。

### 5.3 已绑定会话握手（每次连接）

```
Android: 连 /ws?room&role=client&device=<deviceId>，头 Authorization: Bearer <deviceRelayToken>
Android→Mac  {v:2,type:"pair",phase:"hs.hello",deviceId,idPub,ephPub(新临时),nonceC,ts,sig}
Mac: 查登记表：deviceId 存在且 idPub 与登记一致、sig 有效、ts 窗内 → 否则回 pair 错误并断开
Mac→Android  {v:2,type:"pair",phase:"hs.welcome",hostIdPub,ephPub(新临时),nonceH,ts,sig}
双方派生会话密钥 → 后续全部 e2ee2 帧；seq 从 1 单调递增
```

每连接新临时密钥 = 前向保密；会话超 1 小时或 seq 达 10000 必须重连重握手。
Mac 重启/睡眠唤醒后会话失效，手机重连重握手即可，登记表持久化在 Mac 本地。

### 5.4 roomId 升级

新装/重置时 `generateRandomHex(16)`（32 hex，128 bit）；已有 24 hex 房间不强制迁移
（改 roomId 会使已配对 PWA 失效），但重置中继配置时自然升级。`RelayConfig` 解码下限保持 ≥12 兼容旧值。

### 5.5 撤销与迁移

- 撤销单设备：Mac 设备列表删除 → relay-control revoke（踢线+删 allow）+ 删登记表条目。
  旧 token 再连只能落 pending 隔离，hs.hello 因无登记被拒。手机端删配对 = 抹 token 与 host 公钥。
- legacy 迁移：PWA 保持可用；UI 在 legacy 二维码旁标注「此码等同密码，勿截图外传」。
  后续版本可加「停用 legacy」开关（Mac 拒收 v1 e2ee 帧），一期不做，避免断现有使用。
- 轮换房间 key（重置中继）：legacy 全失效需重扫；bound 设备因 room 变更也需重新配对，UI 提前警告。

## 6. 帧格式与密码学细节（照此编码）

### 6.1 标识与编码

- 身份公钥：P-256，SPKI DER 编码，base64url 无填充传输（字段 `idPub`/`hostIdPub`）。
  Swift：`P256.Signing.PublicKey.derRepresentation`；Android：`publicKey.encoded`（X.509 SPKI）。
- 临时公钥：未压缩点 X9.63（65 B，0x04‖X‖Y），base64url 无填充（字段 `ephPub`）。
  Swift：`P256.KeyAgreement.PublicKey.x963Representation`；Android：由 ECPoint 手工拼 0x04‖X‖Y（各 32 B 左补零）。
- `deviceId` = base64url(SHA256(idPub SPKI DER)[0..16))（22 字符）；host 同理 `hostDeviceId`。
- 签名：ECDSA-P256-SHA256，ASN.1 DER，base64url 无填充。
  Swift：`signature.derRepresentation`；Android：`Signature("SHA256withECDSA")` 输出即 DER。
- nonce：16 B 随机 base64url。`ts`：毫秒 Unix 时间。`id`：UUID 或 `m_<base36>`，与现有 PWA 风格一致即可，全局唯一。

### 6.2 会话密钥派生

```
shared = ECDH(本方临时私钥, 对方临时公钥) 的 X 坐标，左补零至 32 B
  Swift: sharedSecretFromKeyAgreement(with:) 后 withUnsafeBytes 取 32 B
  Android: KeyAgreement("ECDH").generateSecret()，长度<32 左补零、>32 取后 32 B
transcript = "musemux-remote/v2" ‖ roomId ‖ deviceId ‖ hostDeviceId
             ‖ idPub ‖ hostIdPub ‖ ephPubC ‖ ephPubH ‖ nonceC ‖ nonceH   (均为传输字符串, 以 \n 连接)
salt = SHA256(transcript)
kC2H = HKDF-SHA256(ikm=shared, salt, info="musemux-remote/v2/c2h", 32)
kH2C = HKDF-SHA256(ikm=shared, salt, info="musemux-remote/v2/h2c", 32)
```

### 6.3 握手签名串（UTF-8，\n 连接，无尾随换行）

```
hello:   musemux-remote/v2/hello\n{roomId}\n{deviceId}\n{idPub}\n{ephPub}\n{nonceC}\n{ts}
welcome: musemux-remote/v2/welcome\n{roomId}\n{hostDeviceId}\n{hostIdPub}\n{ephPub}\n{nonceH}\n{ts}
ptMac = base64url(HMAC-SHA256(ptBytes, "musemux-remote/v2/pt\n{roomId}\n{deviceId}\n{ephPub}\n{nonceC}"))
```

hs.hello/hs.welcome 复用 hello/welcome 签名串（phase 字段区分，签名串不变）。

### 6.4 SAS 校验码

```
sas = (uint32BE(SHA256("musemux-remote/v2/sas\n" + transcript)[0..4]) mod 1000000) 补零 6 位
```

### 6.5 e2ee2 数据帧

外层（中继可见）：`{v:2,type:"e2ee2",id,from,to,iv,ct}`
- `from`=发送方 deviceId（host 发时为 hostDeviceId），`to`=接收方 deviceId（中继单播依据）。
- `iv`：12 B = 4 B 零 ‖ uint64BE(seq)，seq 每方向每会话从 1 单调递增；标准 base64（与 v1 一致）。
  会话密钥每连接更换 + seq 不复用 ⇒ GCM nonce 永不重用。
- `ct`：AES-256-GCM 密文‖16 B tag，标准 base64；AAD = UTF-8 `2|{roomId}|{from}|{to}|{id}`。
- 内层明文 JSON：请求 `{id,method,params,ts,dir:"c2h",roomId,seq}`；
  响应 `{id,ok,data?,error?,dir:"h2c",roomId,seq}`；事件推送 `{kind:"event",event,data,dir:"h2c",roomId,seq,ts}`。
- 接收方校验：dir/roomId 匹配、|now-ts|≤90s、seq 严格大于上次（WS 有序，不设乱序窗）、
  解密失败直接丢弃并计数，连续 5 次断开会话要求重握手。
- 帧上限沿用中继 512 KiB；单条 RPC 文本参数上限见 §7。

pair 帧错误回包：`{v:2,type:"pair",phase:"error",code,message}`，code 见 §7.4。

### 6.6 测试向量（HKDF+AES-GCM，固定输入）

```
ikm  = 00112233445566778899aabbccddeeff00112233445566778899aabbccddeeff
salt = SHA256("musemux-test-transcript")
     = 6804202583e50dde64a47b6885aff6a72c1e9c2f0ced472edd77c8951f2dca3f
kC2H = HKDF-SHA256(ikm,salt,"musemux-remote/v2/c2h",32)
     = 6e3b052624b6c7024f113e320ba7eba202ab09f896276462fb5f3207a755e4d2
iv   = 000000000000000000000001   (seq=1)
aad  = 2|roomtest|devtest|host|msg1
明文 = {"id":"msg1","method":"relay.dispatchMembers","params":{},"ts":1700000000000,"dir":"c2h","roomId":"roomtest","seq":1}
ct   = ieLzls7Z/tT250h4hqiDiY4HGJgUx/8mEYPsyE0Q4n5u/ZpDiMG2pSkD4rtwclIy7y+PkoJJtzoFRwTq6g9EuyQaSO6oaYjTGtmwAeZ6dJJDDz9+8wr+d2yvIz2m+QQEA8jJ5fNLlZni7uCVRV+dgqtxRGrM
tag  = +RwuQ7kuGyq8tFay/nTxPg==
```

## 7. 手机可调接口（bound 设备白名单）

Mac 侧改造点：`RelayService.RpcHandler` 增加调用者参数
`enum RelayCaller { lan, legacyRelay, boundDevice(id: String) }`；
`handleRelayRpc(method:params:caller:)` 对 boundDevice 只放行下表，其余回
`method_not_allowed`。**不转发到 127.0.0.1:18422 HTTP**（dispatch token 永不离开 Mac），
直接进程内调用 `DispatchApiController` 的内部函数。

### 7.1 方法清单

| 方法 | params | 返回 | 内部实现 |
|---|---|---|---|
| `relay.hostInfo` | `{}` | `{hostName,appVersion,protocol:2,capabilities:["dispatch","confirmations-list","confirmations-approve","remote-ui"],remoteApprovalAllowed}` | 新增小函数 |
| `relay.dispatchMembers` | `{}` | `{members:[{name,kind,authState,quotaRemainingPercent?,quotaText?}],groups:[{name,memberCount}]}` | `dispatchMembersPayload()` |
| `relay.dispatchGroups` | `{}` | `{groups:[{id,name,memberCount,members:[name]}]}` | `dispatchGroupsPayload()` |
| `relay.dispatchCreateGroup` | `{name,members?:[name]}` | group payload + `created` | `dispatchApiCreateGroup` |
| `relay.dispatch` | `{text,group?,member?,clientRequestId}` | `{dispatchId,group,member,status:"running"}` | `dispatchApiDispatch`（**剥离 attachments**，见下） |
| `relay.dispatchStatus` | `{dispatchId}` | `{dispatchId,group,status,nudges,replies:[{sender,status,content,error,files:[{kind,name,sizeBytes,url?}]}]}` | `dispatchStatusPayload` 后**删除 files[].localPath** |
| `relay.dispatchReplies` | `{dispatchId,sinceMs?}` | `{dispatchId,replies:[同上]}` | status 的 replies 子集 |
| `relay.dispatchNudge` | `{dispatchId,text?}` | `{dispatchId,nudges,status:"nudged"}` | `dispatchApiNudge` |
| `relay.confirmations` | `{}` | `{confirmations:[{cardId,kind,dispatchId?,member,group,status,sinceMs,expiresAtMs,expired,summary,displayHint?,options:[{label,decision,destructive}]}],remoteApprovalAllowed,serverNowMs}` | 群聊/单聊/记忆备份三类 waiting_approval 结构化汇总 |
| `relay.decideConfirmation` | `{cardId,decision,clientRequestId,ts,sig}` | `{accepted,deduped?,cardId,decision}`（立即受理，后台续跑） | 仅 bound 设备；验签+opt-in+窗口+选项校验后调对应 decide 路径，审计留痕（§7.3） |

约束：`text` ≤8000 字符；`name` ≤32；每设备只读 RPC ≤240/分钟、写 RPC ≤60/分钟、
发送类（dispatch/sendChat/sendGroup）合计 ≤20/分钟（Mac 侧限流，1.12.0 按远程界面
轮询节奏调整）；`clientRequestId` 必填（UUID），Mac 以 `deviceId+clientRequestId`
去重 24h，重复请求返回同一 dispatchId；status 枚举沿用现有
`running|waiting_confirmation|done|error`。
事件推送（host→手机 e2ee2 event）：`dispatch.updated`（节流 2s）、`confirmation.pending`、
`confirmation.decided`、`ui.updated`（1.12.0：账号状态/额度、群消息、当前账号变化时推，
手机据此补拉 snapshot/聊天/群聊）；手机断线重连后以 snapshot + dispatchStatus 对账，
不依赖事件不丢。

#### 1.12.0 远程主机界面（原版骨架 + 中继实时数据）

手机默认进入远程主机模式：顶栏/抽屉账号卡/底部账号条/欢迎页与原版 Switcher 一致，
但账号、额度、单聊、群聊全部经中继从已配对 Mac 实时获取，手机不逐个登录；
本机登录模式保留为次要入口，两边数据明确分开。bound 白名单因此新增与 legacy PWA
同 payload 的界面方法：`relay.snapshot`（账号/额度/群列表）、`relay.getChat` /
`relay.loadEarlierChat` / `relay.sendChat` / `relay.newChat` / `relay.listThreads` /
`relay.selectThread`（单账号聊天与会话切换）、`relay.getGroup` / `relay.sendGroup`
（群成员/消息/发任务，`targets:[成员名]` 可 @ 单人）、`relay.refreshQuota`。
聊天回复靠生成期短轮询 getChat（2.5s）+ `ui.updated` 推送呈现流式效果；
群聊处理期轮询 getGroup（3s）。Mac 对聊天 payload 做帧大小防护（最近 80 条、
单条正文截 12000 字、内联 data: 图片 >180KB 丢弃）；群文件只下发
`{kind,name,sizeBytes,url?,imageDataUrl?（小图）}`，永不下发 `localPath`。
`hostInfo.capabilities` 新增 `remote-ui`。这意味着**已绑定手机可查看 Mac 上账号的
聊天/群聊内容并发送消息**——绑定即授予该权限，撤销设备即收回；配对流程
（一次性码 + SAS 核对 + Mac 点确认）与 E2E 加密不变，远程开关/审批开关默认关不变。

**明确禁止**（bound 设备）：`relay.approvePending`（审批只走签名 decide）、
`navigateSection/interactSpace/openSpace/switchBest/mobileMirror` 等任意导航/控制方法；
终端、文件系统读写、Cookie/账号凭据、任意 URL 抓取、Mac 本地路径附件
（`attachments` 参数出现即 `invalid_params`）、dispatch HTTP token 的任何形式的下发。

### 7.2 与 legacy 的权限差异（须知）

legacy PWA 现有方法集含 `relay.approvePending` 与 sendChat，权限显著大于 bound Android。
这不是本设计引入的，但 UI/文档须明示；建议后续给 legacy 也加作用域或停用开关。

### 7.3 确认卡远程审批（1.11.0 二期已实现）

一期只展示、不批准；二期前置（结构化卡片 + 签名决定 + 过期）已在 1.11.0 落地：

- **结构化卡片**：`relay.confirmations` 覆盖群聊派活/单聊/记忆备份三类
  `waiting_approval`，每卡含 `cardId`（kind+容器+消息+approvalId，防陈旧卡批新卡）、
  账号、群/类型、操作摘要、displayHint、卡片自身选项、到达时间与远程窗口过期时间。
- **Mac opt-in**：`RelayConfig.allowRemoteApproval` 默认关，手机互联设置里手动开启；
  配对当时承诺手机不能批准，升级不会让已绑定设备静默获得审批权。
- **仅 bound 设备**：`relay.decideConfirmation` 只接受 boundDevice 调用者
  （中继 e2ee2 会话，或 1.13.5 起的局域网 E2E 会话 `boundDeviceLan`）；
  legacy PWA / 令牌-only LAN 明确拒绝（`method_not_allowed`），即使它们保留历史方法集。
- **局域网直连审批（1.13.5）**：LAN HTTP 本身是令牌鉴权的明文通道，确认卡详情与
  决定不走明文：已绑定手机先以 `relay.lanHandshake` 做与中继同套的签名
  hs.hello/hs.welcome（transcript/签名串/AAD 中的 roomId 换为通道 id `lan`，
  与中继会话域分离），派生 P-256 ECDH + HKDF + AES-256-GCM 会话密钥后，
  `relay.confirmations` / `relay.decideConfirmation` 只以 e2ee2 帧传输
  （seq 派生 nonce、严格递增防帧重放、AAD 绑定、ts ±90s）。LAN 决定签名串为
  `musemux-remote/v2/decide-lan\n{deviceId}\n{cardId}\n{decision}\n{clientRequestId}\n{nonce}\n{ts}`，
  nonce 16 字节随机、Mac 缓存 10 分钟防决定重放；Mac 开关
  `allowRemoteApproval` 仍总控，审计来源记 `phone-lan`。未绑定设备握手被拒
  （`device_revoked` + 引导先扫中继码绑定），其卡列表仍可经令牌通道只读查看
  （与 1.13.5 前一致），但决定永不明文发送。残余风险：非审批的 LAN 流量
  （snapshot/聊天/群聊）仍是令牌鉴权的明文 HTTP，同局域网嗅探可见；审批
  详情/决定已加密，不在此列。
- **审批状态同步与手动忽略（1.13.5）**：`relay.confirmations` 的 history
  带 `cardId/result/atMs/source`（`mac`/`phone-relay`/`phone-lan`），含 Mac
  本地决定与远程窗口过期合成记录；Mac 待批集合变化时经中继推
  `confirmation.pending`/`confirmation.decided`，LAN 靠轮询/下拉刷新，手机
  每次刷新以 Mac 为准按待批差集对账（已批/已拒/已过期/消失卡移入历史）。
  手机卡片「忽略」仅本机移除并记 `manual_ignored`，不向 Mac 发送决定；
  Mac 真实结果到达后按 cardId 覆盖手动忽略记录。
- **签名决定**：手机以设备身份私钥（Keystore 不可导出）对
  `musemux-remote/v2/decide\n{deviceId}\n{cardId}\n{decision}\n{clientRequestId}\n{ts}`
  做 ECDSA-SHA256 签名，Mac 用登记公钥验签，ts ±90s，决定必须在卡片选项内。
- **60 分钟远程窗口**：超时手机端显示已过期、Mac 拒绝远程决定（`card_expired`）；
  **超时不默认批准也不默认拒绝**，卡仍留在 Mac 等人工处理。绝不自动批准。
- **防双批/幂等**：Mac 点击与手机决定竞态由 waiting_approval 状态守卫 + 在途集合拦截；
  同设备同 `clientRequestId` 重复提交返回原受理结果，不重复决定。
- **审计留痕**：受理即写 Mac 本地审计（时间、设备 id/名、类型、账号、群、决定、
  摘要、clientRequestId），后台续跑完成后回填结果（resumed/waiting_again/error）；
  上限 200 条，设备本地存储、不同步、不进 .musebackup。手机互联弹窗显示最近 10 条。
- **手机端**：选项一次点选即提交（1.13.4 起去掉二次确认弹窗；允许实心/拒绝红框区分，执行中禁用防连点，仍需手动点选 + 设备签名）；新卡经中继长连接事件 +
  15s 轮询补拉，逐卡弹系统通知（专用高优先级渠道，声音/振动按系统默认），
  点通知直达远程审批列表；已处理卡的通知自动取消。通知去重按 cardId 持久化。
- **无第三方推送的取舍**：不接 FCM。App 后台靠可选保活前台服务（默认关、用户开启
  才常驻、通知栏明示、设置说明耗电）；App 被彻底杀且保活未开时收不到通知，
  打开 App 后补拉待审批列表。保活引导在打开 App 检测到未设置时弹一次（可跳过
  7 天/不再提醒，设置里可重新打开），逐项跳转：通知权限、忽略电池优化、
  前台服务开关、自启动设置页（按厂商适配）。自启动无标准 Android 检测接口，
  状态恒显示「无法检测」，厂商页路径为未公开组件名、随 ROM 版本变化，
  不可达时回退应用详情页——不猜测、不假装已开启。

### 7.4 错误码

中继层（明文 error 帧 `message`）：`host_offline`、`peer_offline`、`frame_too_large`、
`rate_limited`、`unpaired_forbidden`、`pairing_timeout`、`kicked`、`forbidden`、`bad_frame`；
升级 HTTP：400 room/role/device 不合法、403 token 不对、426 非 WS、429 房间满/pending 满。
pair 层（`phase:"error"` 的 `code`）：`pair_expired`、`pair_attempts_exceeded`、`pair_bad_proof`、
`pair_rejected`（Mac 用户拒绝）、`device_revoked`、`identity_mismatch`、`clock_skew`。
RPC 层（内层 `error` 字符串，格式 `code: 说明`）：`method_not_allowed`、`invalid_params`、
`not_found`、`rate_limited`、`host_busy`、`internal`。手机按 code 前缀分支，说明仅展示。

## 8. 免费额度估算（官方文档查证，2026-12-23）

依据 Cloudflare 官方文档（Durable Objects Pricing / Workers limits）：
Workers Free 100,000 请求/天；DO Free 100,000 请求/天、13,000 GB-s/天、仅 SQLite 后端、
总存储 5 GB；DO 的 WebSocket 消息按 **20:1** 计入请求数；hibernation 空闲不计 duration；
免费计划超限后操作报错（不产生账单）；WS 单消息上限 32 MiB（本设计自限 512 KiB）。

本场景日耗估算（host+1 手机在线 16h）：心跳 ping/pong 15s×2 端 ≈ 7,680 条 WS 消息
→ DO 请求 ≈384；RPC/事件按 1,000 帧计 → 50；连接/presence 忽略。
合计 **<500 DO 请求/天（免费额度的 0.5%）**；duration 仅帧处理毫秒级，远低于 13,000 GB-s。
结论：免费计划足够，无需付费升级；若将来多设备+高频事件，先把心跳放宽到 30–45s
（看门狗同步放宽）或用 `setWebSocketAutoResponse` 免唤醒应答，再考虑付费。

## 9. M2 部署与验证记录

- 部署方式：Cloudflare 连接器 `execute` API（multipart 上传脚本 + DO SQLite 迁移 +
  启用 workers.dev 子域名 + 绑自定义域名），未用 wrangler、未付费。
  仓库内 `relay-worker/wrangler.toml` 模板同步为 name=`musemux-relay`、`workers_dev=true`
  （自部署用户 `npx wrangler deploy` 即可，无 accountId/密钥硬编码）。
- 部署前状态：账号已有 workers.dev 子域名；已有脚本 1 个（与本项目无关，未动）；
  无既有 relay 部署。
- **关键发现**：`musemux-relay.<子域名>.workers.dev` 的 HTTP 健康检查正常，但 WS 升级被
  Cloudflare 安全策略 403 拦截（"WebSocket Connection Blocked"；VM、Mac 住宅网络、
  换脚本名、探针 Worker 均复现，属账号 workers.dev 层策略，非代码问题）。
  绕行：绑自有 zone 自定义域名 `relay.<zone>`（zone websockets 设置为 on），WS 正常。
  workers.dev 地址保留启用，策略解除后可直接用；Mac 配置应优先填自定义域名。
- 验证（双 WS 客户端，自定义域名，19/19 通过）：/healthz、presence hostOnline 真/假、
  host_offline、legacy 双向转发、不同 room 隔离、pending pair 放行/e2ee2 拒绝、
  allow+promote 后 e2ee2 放行、单播不广播、revoke 踢线且旧 token 降为 pending、
  错误 host token 403。验证脚本：`relay-worker/test/relay-test.mjs`（普通网络可用；
  本次因 VM 代理限制用等价的原始 WS 客户端跑通同一用例集）。
- 未验证：Mac/Android 真机联调（两端按本文实现后做）、workers.dev WS 策略何时解除、
  长时间 hibernation 后 attachment 保持（代码按官方 API 写，需真机长连观察）、
  多设备并发派活、国产 ROM 后台保活表现。

## 10. 两端实现清单（供 Mac/Android 负责人）

Mac：① RelayConfig 加 `devices:[BoundDevice]`、host 身份私钥入 Keychain（首次开启中继时生成）；
② `buildAndroidPairPayloadLocked()` + 配对会话状态机 + SAS 确认 UI + 设备列表/撤销 UI；
③ RelayService 处理 pair/e2ee2 帧、relay-control 发送、会话密钥表（deviceId→keys/seq）；
④ RpcHandler 调用者作用域 + §7 方法 + localPath 剥离 + clientRequestId 去重；
⑤ 新房间 roomId 128 bit；⑥ 探活加 WS 升级自检与 403 明确提示。
Android：① Keystore P-256 身份密钥 + deviceId；② 扫码解析 `musemux://pair` + 手输短码；
③ OkHttp WS（Authorization 头、ping 15s、重连退避 1/2/4…30s 带抖动、回前台重连）；
④ pair/hs 握手 + SAS 显示 + e2ee2 编解码（先过 §6.6 向量）；⑤ 派活 UI + 本地排队 +
status 对账 + 确认卡审批（一次点选/签名/通知/保活引导）；⑥ 前台服务仅在用户开启保活时。

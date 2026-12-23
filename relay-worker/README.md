# MuseMux 远程中继（Cloudflare Worker + Durable Objects）

开源，随 MuseMux 发布（仓库 `relay-worker/`）。中继只转发端到端加密后的不透明帧，
看不到对话、账号信息或 Cookie。协议与配对模型见 `docs/remote-relay.md`。

这是现有 `relay-worker` 的 v3：完全兼容旧版 PWA 客户端（无 `device` 参数的连接行为不变），
新增 bound-device 支持：host 注册的设备需带 per-device relay token、未注册设备只能发配对握手帧、
host 可用帧内 `to` 字段单播给指定设备、`/healthz` 健康检查别名。

## 部署（自己的 Cloudflare 账号，免费额度足够）

```bash
cd relay-worker
npx wrangler login
npx wrangler deploy
# 输出形如 https://musemux-relay.<your-subdomain>.workers.dev
curl https://musemux-relay.<your-subdomain>.workers.dev/healthz
```

把该地址填入 MuseMux 桌面端「手机互联 → 公网加密中继」即可。
不要把 account id、token 写进本目录任何文件。

## 验证

```bash
node test/relay-test.mjs https://musemux-relay.<your-subdomain>.workers.dev
```

覆盖：健康检查、同 room 转发、不同 room 隔离、host 离线错误、pending 设备隔离、
allow/promote/单播/revoke 后 token 失效。

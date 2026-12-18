# 局域网同步协议（PC ↔ Android）· v1（含 §11 v1.1 扩展）

仅限局域网。PC 为权威数据源。安卓在 PC 不可用时自动切回直连打印机。

## 1. 传输与端口

- 默认端口：`8765`（PC 可在设置里改）
- HTTP/1.1 JSON：配对、快照、已读操作
- WebSocket `ws://<pc-ip>:8765/ws`：实时推送（状态、警报、已读广播）
- 全部报文为 UTF-8 JSON；时间统一用 ISO-8601 UTC（`2026-12-15T12:00:00Z`）
- 仅局域网：PC 只监听私有网段地址（10/8、172.16/12、192.168/16），拒绝公网来源

## 2. 配对（PC 点击确认）

流程：
1. 安卓 `POST /pair`，body 含 `deviceName`、`deviceId`（安卓本地生成的 UUID）。
2. PC 弹出确认窗，显示请求方设备名与 IP。用户点「允许」或「拒绝」。
3. 允许 → 响应 `token`（长期随机令牌，256 位）；拒绝 → `403`。
4. 之后所有请求带 `Authorization: Bearer <token>`。

```
POST /pair
{ "deviceName": "Pixel 8", "deviceId": "7f3c...-uuid", "appVersion": "1.0.0" }

200 { "token": "base64url-256bit", "pcName": "书房电脑", "protocolVersion": 1 }
403 { "error": "rejected" }
408 { "error": "timeout" }    // 用户 60 秒内未操作
```

规则：
- 同一 `deviceId` 重复配对会替换旧令牌（旧令牌立即失效）。
- PC 设置里可以查看并撤销已配对设备（撤销后该令牌失效）。
- 令牌不写入日志，不出现在任何 URL 中。

## 3. 快照

```
GET /snapshot
Authorization: Bearer <token>

200 {
  "protocolVersion": 1,
  "generatedAt": "2026-12-15T12:00:00Z",
  "devices": [ DeviceDto ],
  "accessCodes": { "<deviceId>": "<code>" },   // 仅拓竹；只通过已鉴权通道下发
  "alerts": [ AlertDto ]
}
401 { "error": "unauthorized" }
```

`DeviceDto`：
```
{
  "id": "AA:BB:CC:DD:EE:FF",     // 主键（MAC，大写带冒号）
  "brand": "bambu|creality|snapmaker",
  "displayName": "书房 P1S",
  "host": "192.168.1.50",
  "port": 8883,
  "serial": "01P00C...",         // 可为 null
  "enabled": true,
  "state": "Idle|Preparing|Printing|Paused|Finished|Failed|Cancelled|Offline|Unknown",
  "progressPercent": 45.2,       // 可为 null
  "remainingMinutes": 30,        // 可为 null
  "fileName": "benchy.3mf",      // 可为 null
  "layer": 12, "totalLayers": 200,
  "nozzleTemp": 240.1, "bedTemp": 60.0,
  "errorCode": null,
  "updatedAt": "2026-12-15T12:00:00Z"
}
```

`AlertDto`：
```
{
  "alertId": "c1f0a9...",        // 全局唯一，PC 生成，即已读的唯一键
  "deviceId": "AA:BB:...",
  "kind": "Offline|Failed|Cancelled|Recovered",
  "title": "设备离线",
  "detail": "书房 P1S · 连接超时",
  "createdAt": "2026-12-15T12:00:00Z",
  "acknowledged": false,
  "acknowledgedBy": null,        // "pc" | "android" | null
  "acknowledgedAt": null
}
```

## 4. 已读（双端同步，任一端生效）

```
POST /alerts/{alertId}/ack
Authorization: Bearer <token>
{ "source": "android" }

200 { "alertId": "...", "acknowledged": true, "acknowledgedBy": "android", "acknowledgedAt": "..." }
404 { "error": "not_found" }      // 已不存在（可能已被另一端清理）
409 { "error": "already_acked" }   // 已被另一端确认，视为成功，客户端照常移除
```

规则（核心）：
- **任一端点已读，即双端生效。** PC 是权威：收到 ack 后标记并向所有在线客户端广播 `alert.acked`。
- 已读是幂等的：重复 ack 返回 `409 already_acked`，客户端应按成功处理（移除该警报）。
- 离线端的已读：离线时本地先标记，重连后用 `POST /alerts/sync` 批量补交（见 §5）。
- 已读后警报从列表移除，但 PC 保留历史记录（不删除）。

## 5. 离线已读补交

```
POST /alerts/sync
Authorization: Bearer <token>
{ "acked": [ { "alertId": "...", "ackedAt": "2026-12-15T11:59:00Z" } ] }

200 { "applied": ["..."], "alreadyAcked": ["..."], "unknown": ["..."] }
```

以 PC 收到的时间与客户端 `ackedAt` 取较早者为准。

## 6. WebSocket 推送

连接：`ws://<pc-ip>:8765/ws` 首帧带鉴权：
```
{ "type": "auth", "token": "<token>" }
```
PC 校验失败则关闭连接（code 4001）。

服务端 → 客户端事件：
```
{ "type": "device.state", "device": { DeviceDto } }
{ "type": "alert.raised", "alert": { AlertDto } }
{ "type": "alert.acked",  "alertId": "...", "acknowledgedBy": "pc|android", "acknowledgedAt": "..." }
{ "type": "device.removed", "deviceId": "..." }
{ "type": "pc.shutdown" }
```

客户端 → 服务端：
```
{ "type": "ping" }        // 每 20 秒，服务端回 { "type": "pong" }
```

心跳超过 60 秒无 pong 视为断开，客户端退避重连（1s → 2s → 4s … 上限 30s）。

## 7. 提示音与双端确认

- 新警报到达时，PC 与安卓**两端都播放提示音**（PC 用系统声音 + 弹窗，安卓用通知 + 提示音）。
- 任一端确认后：确认端发 `POST /alerts/{id}/ack`，PC 广播 `alert.acked`，**两端都停止提示音并移除警报**。
- 同一警报只会被确认一次（幂等规则见 §4）。

## 8. 访问码与安全

- 访问码只在 `/snapshot` 的 `accessCodes` 字段与已鉴权 WebSocket 中出现，绝不写入日志、URL、错误信息。
- 安卓端访问码用 Android Keystore 加密后存本地（复用现有 `KeystoreCredentialStore`）。
- 令牌撤销：PC 撤销后，下一次请求返回 `401`，客户端须清除令牌并回到"未配对"状态。
- 所有写操作（ack、pair）只接受私有网段来源。

## 9. 模式切换（安卓）

| 状态 | 数据来源 | 访问码 |
|---|---|---|
| PC 在线且已配对 | PC 快照 + WebSocket | 来自 PC，无需输入 |
| PC 离线 / 未配对 | 安卓直连打印机 | 需本地保存（用户输入过的） |

切换规则：PC 连续 2 次心跳失败（约 40 秒）→ 切直连；PC 恢复 → 切回 PC 数据源并停止直连。

## 10. 版本

`protocolVersion: 1`。任何破坏性变更须升版本；客户端遇到更高版本应提示"请更新 App"，不崩溃。

## 11. v1.1 扩展（双端已实现，向后兼容）

本节把 PC 与安卓已经对齐实现的扩展正式写入规范。原有 §1–§10 的字段与事件名不变；客户端忽略未知事件即可兼容。

### 11.1 WebSocket 首帧快照

WS 鉴权（§6 首帧 `auth`）成功后，服务端**第一帧**推送完整快照，字段与 `GET /snapshot` 相同：

```
{ "type": "snapshot", "protocolVersion": 1, "generatedAt": "...",
  "devices": [ DeviceDto ], "accessCodes": { "<deviceId>": "<code>" }, "alerts": [ AlertDto ] }
```

- 只发给已鉴权连接；鉴权失败不推任何数据帧。
- 鉴权成功**不**返回 `auth.ok`。
- 首帧等待超时 10 秒（超时视为鉴权失败，关闭 4001）。

### 11.2 访问码变化帧

访问码（拓竹）变化时，服务端推送全量访问码：

```
{ "type": "accessCodes", "accessCodes": { "<deviceId>": "<code>" } }
```

`device.state` **不**携带访问码（§6 原事件保持不变）。

### 11.3 `alert.raised` 同 id 更新（upsert）

协议不新增 `alert.updated` 事件。同一 `alertId` 再次发送 `alert.raised` 视为**原地更新**（upsert）：

- 离线原因补全、`detail` 变化：同 id 重发，`kind` 不变，不重复响铃。
- 恢复在线：同 id 重发，`kind:"Recovered"`，`title:"设备恢复在线"`，`detail` 保留。
- 已恢复后再次异常：同 id 从 `Recovered` 回到原异常 kind（如 `Offline`），`title` 恢复为对应异常标题。
- 接收方规则：**仅当 `alertId` 首次出现且 `kind` 非 `Recovered` 时响铃**；已见过的 id 只更新内容不重响；快照中 `acknowledged=true` 的条目直接移除。

### 11.4 §5 补交的 `alert.acked` 广播

§5 `POST /alerts/sync` 中 `applied` 的每一条，服务端按首次生效时间向所有在线客户端广播 `alert.acked`（`acknowledgedBy:"android"`，`acknowledgedAt` 取较早者）。`alreadyAcked` 与 `unknown` 不广播。

### 11.5 服务端心跳清理

§6 规定客户端侧心跳。服务端对等实现：60 秒内未收到客户端任何帧（含 `ping`）则以 WebSocket 关闭码 **1001**（`heartbeat_timeout`）断开。

### 11.6 HTTP 状态码补充

防御性状态码（正常流程不会出现）：

- `400 {"error":"bad_request"}`：缺字段或非法 JSON
- `403 {"error":"forbidden"}`：非私有网段来源
- `404 {"error":"not_found"}`：未知路径
- `405 {"error":"method_not_allowed"}`：方法不符
- `500 {"error":"internal_error"}`：内部错误（响应与日志均不含异常消息、令牌或访问码）

### 11.7 ack 的 source 字段

`POST /alerts/{id}/ack` 的 HTTP 通道来源**固定记为 `"android"`**，不信任请求体自称的 `source`（防伪造）。PC 本地确认在进程内以 `"pc"` 记录。

### 11.8 已读历史的作用域

PC 的已读历史保存在**本次运行内存**中，与现有异常列表不持久化的行为一致。重启后旧 `alertId` 不保留：安卓离线补交的旧 id 归入 `unknown`，客户端按"已处理"对待；重启后仍异常的设备由快照重建**新的** `alertId`。

### 11.9 传输安全

协议为明文 HTTP/WebSocket，依赖局域网边界与令牌鉴权，不提供 TLS。令牌与访问码在局域网内理论上可被嗅探，这是协议本身的设计取舍；如需加密须升级协议版本。

### 11.10 版本号

本扩展仍为 `protocolVersion: 1`，因为全部变更均为向后兼容的增量；客户端应忽略未知事件类型与未知字段。

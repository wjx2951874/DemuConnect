# SMSForwarder 转发实现原理

> 参考项目：https://github.com/pppscn/SmsForwarder
> 许可：BSD-2-Clause（允许闭源商用，保留版权与免责声明即可；与 Kitea 的 GPL-3.0 完全不同）
> 分析日期：2026-11-13

---

## 一、一句话总结

SMSForwarder 不是“收到短信就直接发出去”，而是一条**五段式流水线**：

```
短信广播 → 解析成 MsgInfo → WorkManager 入队
→ 规则树匹配 → 多发送通道依次发送 → 写日志/失败重试
```

它的可靠性来自三个设计：**广播只做解析、WorkManager 解耦重试、发送通道抽象成可插拔的 Sender**。

---

## 二、总体结构

```
Telephony.Sms.Intents.SMS_RECEIVED / SMS_DELIVER / WAP_PUSH
        │
        ▼
SmsReceiver（receiver/SmsReceiver.kt）
  ├─ 多段短信拼接
  ├─ 解析 slot / simId / subscription
  ├─ 映射 SIM1 / SIM2
  ├─ 构造 MsgInfo(type="sms", from, content, time, simInfo, simSlot, subId)
  └─ WorkManager.enqueue(SendWorker)
        │
        ▼
SendWorker（workers/SendWorker.kt）
  ├─ 自动任务（Task）
  ├─ 全局免打扰 / 去重
  ├─ RuleDao.getRuleList(type, status=1, simSlot)
  ├─ 逐条 rule.checkMsg(msgInfo)
  ├─ 命中则插入 Msg + Logs
  └─ SendUtils.sendMsgSender(...)
        │
        ▼
SendUtils（utils/SendUtils.kt）
  ├─ Sender 是否启用
  ├─ 规则级免打扰
  ├─ 按 sender.type 分发：SMS / Webhook / 邮件 / Bark / Telegram / 飞书...
  ├─ 模板替换 + 正则替换
  ├─ 成功 status=2 / 失败 status=0
  ├─ 更新日志
  └─ senderLogic 决定是否继续下一个通道
```

---

## 三、短信接收：解析与双卡

`SmsReceiver` 处理四类广播：

- `SMS_RECEIVED_ACTION`
- `SMS_DELIVER_ACTION`
- `WAP_PUSH_RECEIVED_ACTION`（MMS）
- `WAP_PUSH_DELIVER_ACTION`（MMS）

关键点：

1. **多段短信拼接**：`Telephony.Sms.Intents.getMessagesFromIntent(intent)` 返回多段，逐段累加 `messageBody`，否则长短信会被截断。
2. **卡槽识别**：从 intent extras 取 `slot`、`simId`、`subscription`，再用 `SubscriptionManager.activeSubscriptionInfoList` 把 `subscriptionId` 映射到 `simSlotIndex`。取不到时允许在设置里手动指定 subId。
3. **SIM 标识**：拼成 `SIM1_备注` / `SIM2_备注`，透传给规则和模板。
4. **短信指令**：内容以 `smsf#` 开头时走远程指令通道（查询、发短信、查电量等），不再转发。
5. **纯客户端模式**：如果是“客户端”角色，直接 return，避免和服务端重复转发。
6. **只解析，不发送**：Receiver 里不做网络请求，全部丢给 WorkManager，避免广播超时（10 秒）。

`MsgInfo` 是后续所有环节的统一消息体：类型、来源、内容、时间、卡槽、subId、通话类型等。

---

## 四、规则匹配：单条件 + 规则树

`Rule` 的关键字段：

| 字段 | 含义 |
|---|---|
| `type` | sms / call / app |
| `filed` | 匹配字段：全部、手机号、短信内容、包名、UID、通话类型、多条件 |
| `check` | 等于、不等于、包含、不包含、开头、结尾、正则 |
| `value` | 匹配值，支持 `&&` / `||` 组合 |
| `simSlot` | ALL / SIM1 / SIM2 |
| `status` | 启用/停用 |
| `senderList` | 这条规则要发到哪些通道（可多个） |
| `senderLogic` | ALL / UntilFail / UntilSuccess |
| `smsTemplate` | 该规则的自定义模板 |
| `regexReplace` | 发送前对内容做正则替换 |
| `silentPeriod*` | 规则级免打扰时段/星期 |
| `title` | 规则名，模板里可引用 |

匹配逻辑：

1. 先按 `type + status=1 + simSlot` 从数据库筛出候选规则。
2. 对每条规则调用 `checkMsg`：
   - `transpond_all`：直接命中；
   - 单字段：按 `check` 比较；
   - `multi_match`：把 `value` 当成多行规则树，用 `RuleLineUtils` 递归求值。
3. 多行规则树支持缩进表达层级，`and/or` 连接；单行也支持 `a && b || c` 的简化写法。
4. 一条短信可以命中多条规则，每条规则独立发送、独立记日志。

---

## 五、发送通道：可插拔 Sender

`Sender` 只有五个字段：`type`、`name`、`jsonSetting`（该通道的配置 JSON）、`status`、`time`。

内置类型（`Constants.kt`）：

| type | 通道 |
|---|---|
| 0 | 钉钉群机器人 |
| 1 | 邮件 |
| 2 | Bark |
| 3 | Webhook |
| 4 | 企业微信机器人 |
| 5 | 企业微信应用 |
| 6 | ServerChan |
| 7 | Telegram |
| 8 | 短信 |
| 9 | 飞书 |
| 10 | PushPlus |
| 11 | Gotify |
| 12 | 钉钉内部机器人 |
| 13 | 飞书应用 |
| 14 | URL Scheme |
| 15 | Socket |

发送流程（`SendUtils.sendMsgSender`）：

1. 取 `rule.senderList[senderIndex]`；停用则记失败并走 `senderLogic`。
2. 规则级免打扰：星期 + 时段同时命中才拦截。
3. 按 `sender.type` 分发到对应 `XxxUtils.sendMsg`。
4. 每个通道把结果回传：`status=2` 成功、`status=0` 失败，附响应文本。
5. `updateLogs` 异步写日志；`senderLogic` 根据策略决定是否继续下一个通道：
   - `ALL`：全部发；
   - `UntilFail`：遇到失败停止；
   - `UntilSuccess`：遇到成功停止；
   - `Retry`：只重试当前通道。

**双卡短信发送**（`PhoneUtils.sendSms`）：

- `subId > -1` 用 `SmsManager.getSmsManagerForSubscriptionId(subId)`；否则 `getDefault()`。
- 收件人支持 `;`/`,`/`，逐个校验号码。
- 内容 ≥70 字自动 `sendMultipartTextMessage`。
- `PendingIntent` 分别接 `sent` / `delivered` 回执；`FLAG_IMMUTABLE` 适配 Android 11+。
- 卡槽策略：原进原出 / 固定 SIM1 / 固定 SIM2。

---

## 六、模板与占位符

`MsgInfo.getContentForSend` 的优先级：

```
规则自定义模板 > 全局自定义模板 > 默认模板
```

默认模板包含：来源号码、短信内容、卡槽、SubId、接收时间、设备名称。

替换流程：

1. 用 `replaceTag` 替换 `[from]`、`[content]`、`[card_slot]`、`[time]`、`[device_name]` 等标签。
2. 可选正则替换 `regexReplace`。
3. 不同通道可再做编码（JSON/URL/Base64 等）。

---

## 七、可靠性与保活

1. **WorkManager**：接收、规则匹配、发送、日志更新、重试全部是 Worker，失败可重试，不阻塞广播。
2. **去重**：`md5(type + from + content)`，在设置的时间窗内重复消息直接丢弃（`HistoryUtils`）。
3. **免打扰**：全局 + 规则级，支持星期与时段。
4. **前台服务 + 保活**：`ForegroundService` 常驻通知；Cactus 守护、开机自启、电池白名单、通知权限。
5. **日志**：每次发送一条 Logs，记录规则、通道、状态、响应；UI 可按状态筛选、重发。
6. **回执**：短信通道有 sent/delivered 两种 PendingIntent；网络通道以 HTTP 响应码/业务码为准。
7. **限制**：短信是否真正到达取决于运营商，App 只能保证“已提交给 SmsManager”；MMS/RCS 覆盖不完整。

---

## 八、自动任务与远程控制（扩展能力，不是核心）

- `Task` 引擎：条件（定时、电量、Wi-Fi、位置、短信、通话、通知、蓝牙、锁屏）+ 动作（发短信、通知、HTTP、WOL、清理、改设置、执行规则/通道）。
- 服务端/客户端模式：HTTP Server + FRPC 内网穿透，支持远程查短信、发短信、查联系人、查通话、查位置、查电量、WOL。
- 这部分对 DemuConnect 不是必需，但“远程发短信/查状态”的思路可以复用。

---

## 九、映射到 DemuConnect

| SMSForwarder | DemuConnect |
|---|---|
| `SmsReceiver` | 同样的 `RECEIVE_SMS` 广播 + 权限 |
| `MsgInfo` | 复用字段模型，增加 `deviceId`、`sessionId` |
| `Rule` | 保留匹配模型；`senderList` 改成“目标设备列表” |
| `Sender` | 改成一种特殊通道：`PairedDeviceSender`（走加密会话） |
| 15 种外部通道 | 首版不需要；保留 Webhook 作为可选扩展 |
| `WorkManager` | 继续用；增加持久化 Outbox，离线排队 |
| `Logs` | 增加 ACK（对端已收到/已展示/已执行） |
| `senderLogic` | 保留 ALL / UntilFail / UntilSuccess |
| 双卡 `subId` | 完全复用 |
| 模板/正则/免打扰/去重 | 完全复用 |
| 全局 `App` 单例 | 改成 Repository + DI，避免多进程状态不一致 |

**首版最小链路**：

1. 申请 `RECEIVE_SMS` + `READ_PHONE_STATE` + 通知权限。
2. 收短信 → 解析双卡 → 入队。
3. 规则：全部转发 / 按来源号 / 按关键词 / 按卡槽。
4. 目标设备：已配对且在线；离线进 Outbox，上线后补发。
5. 对端收到后回 ACK；失败重试 3 次。
6. 日志页可看状态、可重发。
7. 反向短信：对端发起 `SMS_SEND` 指令，本机 `SmsManager` 发送并回执。

**不要照抄的地方**：

- 15 种通道的配置页面和 JSON 结构：我们只需要“设备”一种。
- 全局可变单例、XUI/OkHttp/Gson 依赖：换成 Kotlin 协程 + Ktor + kotlinx.serialization。
- 旧 XML UI：全部用 Miuix 重写。
- 服务端/FRPC/自动任务：首版不做，避免范围膨胀。

---

## 十、结论

SMSForwarder 值得学的是**流水线拆分**和**规则/通道/日志三件套**，不是它的 UI 和 15 种通道配置。搬到 DemuConnect 后，核心变成：

```
短信广播 → 规则匹配 → 目标设备（加密会话）→ ACK/重试 → 日志
```

这也是为什么“短信转发看起来简单，做稳并不简单”：难在双卡、权限、后台保活、离线补发、去重和回执，而不是“把文字发出去”这一行。

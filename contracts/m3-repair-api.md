# M3-B 维修与验收 API（内部实现，外部待评审）

2026-11-03；以 Format v1 为工单事实。基于 A 8a5fdb2，未修改上报/派单请求。D 权限、M1 契约及 V4 schema 尚待受影响方评审，默认 maintenance.lifecycle-enabled=false 时所有本页接口返回 503/LIFECYCLE_NOT_ENABLED。

## 身份、权限和查询

CF_SESSION 由服务端交 D authorization 校验，必须 allowed=true。GET /api/v1/maintenance/repair/work-orders?page=0&size=20 和 GET /api/v1/maintenance/repair/work-orders/{id} 要求 maintenance.repair，只查询 assignee_id=当前身份；ADMIN 不绕过本人过滤。列表 items/page/size/total、page 0–100000、size 1–100，createdAt/id 倒序；详情有历史，列表无历史。未知/重复查询参数拒绝。非本人详情 404。

工单字段遵循 Format；授权被派人可见本工单内部事实，附 maintenanceSync。当前只有 NOT_REQUESTED（ASSIGNED）和 UNCONFIRMED（维修后阶段），没有真实 M1 回执，不出现虚构确认状态。报修人现有本人详情仍返回原 Format，页面对维修后阶段同样展示未确认提示。

## 写入

统一前缀 /api/v1/maintenance；POST 均需要独立 M3 CSRF、Idempotency-Key，载荷为 {expectedVersion: 正整数, remark?: 字符串}。未知字段拒绝，不接受客户端操作者/状态/房间。版本比较的是工单业务版本。

| 路径 | 权限与对象限制 | 前后状态 | 说明 |
| --- | --- | --- | --- |
| /repair/work-orders/{id}/start | maintenance.repair + 当前被派人 | ASSIGNED → IN_PROGRESS | remark 可空 |
| /repair/work-orders/{id}/completion | 同上 | IN_PROGRESS → PENDING_ACCEPTANCE | 完工说明必填 |
| /work-orders/{id}/acceptance/pass | maintenance.accept + 报修人，且非该工单维修人 | PENDING_ACCEPTANCE → COMPLETED | remark 可空 |
| /work-orders/{id}/acceptance/reject | 同上 | PENDING_ACCEPTANCE → IN_PROGRESS | 驳回原因必填 |

remark 使用 Java strip 去首尾空白，最多 1000 Unicode 码点，必填动作最少 1；纯文本。成功 200 返回当前业务快照含历史、maintenanceSync。增加版本、设置服务端 updatedAt、追加真实操作者/时间及派单人快照的历史。

幂等键遵循 A 的 ASCII 字母数字与 ._:-，1–128 字符；作用域为 actor+action+workOrderId+key，规范化内容含 expectedVersion 和 strip 后 remark。同键同内容返回原成功快照，即使后来版本变化也不重复业务写入；同键异内容 409。新键的旧版本/非法状态 409。重放仍先验证当前权限、对象归属和职责冲突；本轮不清理记录。

工单更新、历史、审计 outbox、动作幂等结果和必要 M1 意图同一事务。START 追加 BLOCKED，PASS 追加 RELEASED，来源为 workOrderId，操作版本为成功后的工单版本；COMPLETE/REJECT 不解除限制。maintenance_intents 仅是提案格式，未实现发送/回执；不能声称符合尚未批准的 M1 HTTP 载荷。

401 无有效身份；403 无业务权限/CSRF失败/自验收；404 非本人对象；409 状态/版本/幂等冲突；400 输入/说明错误；503 入口关闭或 D 不可用。失败不追加成功历史或事件。保留既有 code/message/requestId 错误体。

## 外部评审与后续

D 确认 maintenance.repair 和 maintenance.accept 角色映射；A 共同评审 V4 和查询/界面扩展；M1 共同确定来源版本、即时下架窗口、重试查询及免违约。管理员代验、改派、取消、超时和评价不隐式加入本轮。

## CF-M3-007 · 评价后端 1A（本地实现边界，待评审）

前文为首次 Review 记录。当前主干联动见[接入契约](local-integration.md)。本节为评价增量，未修改既有五状态与 Format v1。真实存储和 D 独立授权未就绪，不能成功创建评价。

- `POST /api/v1/maintenance/work-orders/{id}/evaluation`。禁止查询参数。M3 独立 CSRF、CF_SESSION、Idempotency-Key 和 JSON 规则沿用上文。必须由 D 明确允许 `maintenance.evaluate`。仅真实报修人可以评价已完成工单，禁止自评。
- 请求示例 `{"expectedVersion":5,"rating":5,"comment":"及时修复"}`。版本为正整数，评分为 1 至 5 的 JSON 整数，不接受小数或数字字符串。文字可省略，null 和去首尾空白后的空串等价，最多 500 个 Unicode 码点。按纯文本处理。拒绝额外字段。
- 401 会话无效，403 权限、CSRF 或自评失败，404 非本人或不存在，400 请求无效，409 未完成、版本冲突、不同内容复用幂等键或重复评价。D 不可用时拒绝请求。授权有效且工单可评但存储未接入时返回 503 `EVALUATION_STORAGE_NOT_READY`。现有详情无存储时不返回评价字段，不能由此推断允许提交。
- 仅在存储接口的测试替身下验证成功响应。200 返回 `id/status/version/updatedAt/evaluation`，评价包含 `rating/comment/createdAt`。同一报修人、工单、动作和键重试先复核权限与归属，再比较含原版本号的规范化请求，原样重放首次响应。不同键不能重复评价。
- 详情沿用原接口。本人详情和范围内兼具调度权限的管理详情可见全文。维修详情只返回评分，调度员兼任该单维修人时管理详情同样只返回评分。缺少调度权限证明的管理详情不展示评价。现有列表、历史备注和审计不返回评价文字。
- 待 M3 评审的扩展包括 `EVALUATED` 历史、可选 `evaluation` 详情及新表。评价成功时主状态保持 COMPLETED，版本加一，更新服务端时间，历史的前后状态相同，复用 lifecycle_results、audit_outbox。无新增座位同步意图或通知。新表实现需使用同一个 M3 数据源和本地事务。

## CF-M3-006 · 管理查询 2C（M3 内部只读扩展，待评审）

`GET /api/v1/maintenance/management/work-orders` 的列表项与 `GET /api/v1/maintenance/management/work-orders/{id}` 的详情可含 `escalation`。保持原分页、状态筛选与授权范围。当前内部实现要求 D 对 `maintenance.read.scope` 明确允许且身份具备 `maintenance.dispatch`，仅管理查询权时省略此字段。派单回执、独立操作历史、报修人和维修人接口均不新增此字段。

| 字段 | 含义 |
| --- | --- |
| `state` | `ON_TIME` 时限内，`OVERDUE` 达到或超过本轮截止时间，`UNCONFIGURED` 未配置时限，`INVALID_HISTORY` 无法确认阶段起点，`CLOSED` 工单已完成 |
| `startedAt`、`dueAt` | 已核实的阶段起点和截止时间。未配置时仅返回起点，异常或完成时均省略。以服务端时间判定，客户端不自行套用阈值 |
| `records` | 仅详情可含。省略表示记录来源不可用，空数组表示已查询且无记录。按升级发生时间、阶段入口历史 ID 升序，每项只含 `stage`、`dueAt`、`occurredAt`、`current`。本轮以历史 ID 区分返工，已完成后所有记录为过去轮次 |
| `retry` | 仅详情在本轮超时且无成功记录、存在重试信息时返回 `attempts`、`retryAt`。不包含内部错误原因，也不代表通知重试 |

时间使用 UTC ISO-8601，按上海时间展示。升级记录只代表 M3 的本地事实。越范围详情仍返回 404。存储返回其他工单或重复轮次时拒绝该详情，返回 503 `ESCALATION_RECORDS_INVALID`。正式时限与记录读取适配器尚未配置，当前无手动升级操作。

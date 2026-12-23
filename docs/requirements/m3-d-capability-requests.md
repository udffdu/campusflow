# M3 → D｜完工评价与超时升级开发确认单

**请 D 确认下列三项，评审通过后开发，在文末回填结果。** 依据本地 `9bac04d` 和 M3 未提交增量。角色、接收范围及系统身份方案均待确认。

| 编号 | D 需要交付 | M3 已完成的隔离验证 |
| --- | --- | --- |
| D-M3-09 · 完工评价 CF-M3-007 | 增加评价权限，确认角色映射 | 评价页面、提交鉴权、详情展示 |
| D-M3-10 · 超时升级 CF-M3-006 | 提供接收人查询，确定撤权处理 | 扫描、处理、管理展示及调度，已预留 `Recipients` |
| D-M3-11 · 自动审计 CF-M3-006 | 提供系统操作者标识，确认两种审计动作 | 审计事件入队，已预留 `AuditIdentity` |

M3 负责工单规则、业务表、定时扫描、事件入队及重试。1A、1B、2A～2D 已通过隔离范围验收。M3 迁移待评审，评价提交入口和正式调度默认关闭，真实 D 联调未完成。D 可先独立自测。

## D-M3-09　谁能评价

- **新增权限**　建议用新迁移登记 `maintenance.evaluate`，授予 `REPORTER`，保留 `maintenance.read.own`。不改已应用的 V7。仅有验收权、管理员、调度员或维修人身份均不自动获得评价权。
- **复用鉴权**　`POST /internal/v1/authorization` 接收 `sessionToken` 和 `permission=maintenance.evaluate`。权限应与 `POST /api/v1/auth/login`、`GET /api/v1/auth/me` 一致。M3 仅接受 `allowed=true` 和有效身份，自行校验本人、已完成、禁止自评和一单一次。
- **管理查看**　请保留 `identity.permissions`、角色和院系。M3 暂要求范围内兼有 `maintenance.read.scope` 和 `maintenance.dispatch` 才展示管理端评价和升级信息。该单维修人只见评分。

**自测**　有权报修人通过。仅有 `maintenance.accept` 或已撤权时返回 `allowed=false` 和当前身份。停用或会话过期时拒绝且不返回身份。

## D-M3-10　超时提醒发给谁

现有维修目录只筛选维修人员。请提供仅限 M3 服务的接收人查询，使用服务凭据，无浏览器会话。下表是数据需求，路径和字段名待 D 确认。

| 项目 | 建议约定 |
| --- | --- |
| 输入 | 工单所属 `departmentId`、`roomId`，均为 UUID |
| 筛选 | 账号启用，同时具备上述两项管理权限，服务范围覆盖工单。请明确全局调度员、房间停用及归属变更的处理 |
| 输出 | 回传查询范围、去重的接收人 UUID 集合及完整性标志。若分页，约定稳定顺序和结束条件。M3 仅使用范围一致、完整且非空的结果 |
| 异常 | 区分无人符合、无权访问、分页失效、限流及服务故障。请提供错误码、调用上限及重试建议 |

**撤权需要双方决定。** 现有 `POST /internal/v1/notifications` 的 202 仅表示受理，投递时检查账号启用状态，载荷缺少院系和房间。请确认由 D 扩展通知契约并复核资格，或由 M3 在发送和重试前重新查询。两种方案均需明确受理后撤权如何处理。M3 只发通用提醒，详情另行鉴权。

**自测**　覆盖越范围、停用、撤权、空结果、跨页及中途失败。两人中一人已受理、另一人超时后重试，已受理者不重复收到通知。

## D-M3-11　后台审计用谁的身份

`AuditEvent.actorId` 必填，`audit_events.actor_id` 引用 `app_users.id`。建议 D 登记不可交互登录的 M3 系统身份，提供取得 UUID 的方式，限制仅 M3 来源可使用。请说明身份失效、轮换和旧事件重放规则。后台不借用个人账号。

请确认 `POST /internal/v1/audit` 支持以下动作。两者均使用 `WORK_ORDER`、工单 ID、工单所属院系、服务端时间和稳定事件 ID，不传评分、评语、故障描述或接收人名单。

| 建议动作 | `actorId` |
| --- | --- |
| `MAINTENANCE.EVALUATED` | 实际提交评价的报修人 UUID |
| `MAINTENANCE.ESCALATED` | D 确认的 M3 系统身份 UUID |

**自测**　合法来源可写入，错误来源、空或伪造身份被拒绝。沿用已有去重规则，审计按 `source + eventId`，通知再加 `recipientId`。同键同内容返回原记录，载荷冲突返回 409。请标明哪些错误应停止重试。

## 请 D 回复

| 编号 | 请填写确认结论或调整方案 | D 自测 / 真实联调 |
| --- | --- | --- |
| D-M3-09 | 权限迁移版本、角色映射 | 待验证 / 未完成 |
| D-M3-10 | 方法与路径、脱敏请求响应、分页与错误码、撤权方案 | 待验证 / 未完成 |
| D-M3-11 | 系统身份取得方式、来源校验、审计动作与重放约定 | 待验证 / 未完成 |

请附负责人、版本和脱敏证据，不填写密钥、令牌或密码。请同步更新 [D 接口契约](../../contracts/platform-api.md)，包括 [V7 已登记的六项 M3 权限](../../services/platform/src/main/resources/db/migration/V7__maintenance_permissions.sql)。

M3 侧参考　[业务与迁移评审](m3-evaluation-escalation-review.md) · [接收人与系统身份适配口](../../services/maintenance/src/main/java/io/campusflow/maintenance/EscalationPreparation.java) · [验收记录](../process/M3/m3-final-validation.md)

# 本地联调接口草案

2026-12-20，本地开发分支可执行，待 D、M1、M2、M3 负责人合并前评审。未启用本地集成配置时，既有隔离入口继续单独运行。

## 认证和可见范围

网页只走同源 /api 路径。D 签发 CF_SESSION。各业务服务通过 D 的授权接口确认 allowed、身份和院系，再限制到具体用户和业务记录。浏览器不持有服务密钥。直接访问内部接口也必须认证。

| 调用方向 | 内部入口 | 凭据 |
|---|---|---|
| M2 → M1 | GET、PUT /internal/v1/room-occupancies/{applicationId} | M2_OCCUPANCY_KEY |
| M3 → M1 | PUT /internal/v1/maintenance-blocks/{workOrderId} | M3_OCCUPANCY_KEY |
| M3 → D | POST /internal/v1/repair-directory/search 或 /check | M3_SERVICE_KEY |

三者均为不同的 Bearer 密钥。M1 拒绝未配置、长度不足或来源不匹配的密钥。M3 对 D 的业务查询使用独立于占用接口的凭据。

## 教室占用与维修

M2 请求与响应沿用[整教室占用契约](m2-occupancy-api.md)。M2 在终审和处理占用前核对 D 的教室、容量与开放时间，M1 写入前复核房间和开放时间。以半开区间判定冲突。

M3 请求体示例

```json
{"roomId":"00000000-0000-0000-0000-000000000042","desiredState":"BLOCKED","operationVersion":3}
```

M3 只接受 BLOCKED、RELEASED，不接收时段。使用工单状态变更后的版本。复用 M1 回执结构，applicationId 此处表示工单编号，startAt、endAt 均为空。返回 EXISTING_BOOKINGS 表示已下架且发现未结束的个人预约或整室占用，旧记录保持不变。

- M1 先按来源和编号串行化，再获取与个人预约共用的房间锁。对同一来源保存最高版本。重复投递返回原回执，较旧版本返回当前回执，禁止重用已释放编号。
- 参数不合法返回 400，同版本变更目标或更换房间、时段返回 409，M2 查询未知编号返回 404。业务冲突是 200 和 CONFLICT。旧版本、重复释放与重试不能解除其他来源。
- M3 的维修开始、验收通过在原事务内保存同步意图。发送器只处理各工单最新版本，超时后再投，核对回执编号、房间、版本和状态后才确认。详情中的 maintenanceSync 为 UNCONFIRMED 或 CONFIRMED，existingBookings 记录维修限制生效当时的冲突。
- 查询受限返回 ROOM_BLOCKED。直接提交与占用冲突返回 409 和 SEAT_TIME_CONFLICT。本地集成的 uncheckedSources 为空，表示纳入已到达的来源，不能据此推定消息零延迟。productionReady 保持 false。

## 派单和消息

M3 根据会话和工单生成 actorId、roomId、departmentId。D 只接受来自 M3 的请求，再查派单权限、教室有效性、院系。search 还接收 query、page、size，只返回同院系、启用且具备 maintenance.repair 权限的人员，按显示名、编号排序。check 接收 assigneeId，返回相同人员、教室、院系编号和 allowed。M3 在派单时重新检查，失败关闭。

工单状态、历史、审计、待发通知和适用的同步意图在本地事务内写入。消息使用同一事件编号重试，D 按来源、事件编号及接收者去重。通知队列 accepted_at 表示 D 接收，不代表用户已读或外部邮件已送达。

## 待评审事项

D 空间停用与跨服务写入无法用本地房间锁形成全局事务。维修冲突后的改签、违约豁免、异常积压告警和人工重放策略仍需决策。服务间明文 HTTP 只用于本机回环，外部环境须独立评审。

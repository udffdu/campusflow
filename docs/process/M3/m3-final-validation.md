# M3 后续任务验证记录

## CF-M3-007 · 评价后端 1A（2026-12-23，不依赖新迁移的部分已获用户验收）

基线为 GitHub main `9bac04d`，独立分支 `feat/CF-M3-007-work-order-evaluation`。仅本地执行。[用户决定与评审边界](../../requirements/m3-joint-decisions.md) · [接口及错误语义](../../../contracts/m3-repair-api.md) · [D 交接清单](../../requirements/m3-d-capability-requests.md)

### 复现和结果

在仓库根目录用 Maven 3.9.11、JDK 27（Java 21 目标）离线运行。下列命令中的 mvn 指本机 Maven，使用已缓存的仓库。两组集成测试分别启动本机独立 PostgreSQL 17.11 进程和回环 HTTP 替身，不需要业务账号或云端数据库。

~~~powershell
mvn -o "-Dmaven.repo.local=D:/CampusFlow-Tools/m2/repository" "-DargLine=-Djava.io.tmpdir=D:/CampusFlow-Tools/tmp" -B -ntp -f services/maintenance/pom.xml verify
python -B scripts/check_repository.py
git diff --check
~~~

| 检查 | 实际观察 |
| --- | --- |
| 基线 verify | 40 项通过 |
| 首轮 verify | 51 项中 1 项失败。用例同时把版本和评分改成 6，返回 400。修正测试构造器，仅更换版本，保留 409 及错误码断言 |
| 破坏实验 | 暂时去掉评价锁定查询的 reporter_id 条件及对应参数，执行相同 Maven 前缀加 `"-Dtest=EvaluationTest#onlyActualReporterCanEvaluateOrReplay" test`。1 项失败，预期 404，实际 409。第二道更新归属校验仍生效，未观察到越权成功 |
| 恢复后 verify | 恢复文件并比对 SHA-256 一致。EligibilityGuardTest 3、ReportingTest 38、EvaluationTest 10，共 51 项通过，失败、错误和跳过均为 0，构建成功 |

### 人工核对

1. 执行 `mvn -f services/maintenance/pom.xml "-Dtest=ReportingTest#evaluationWithoutReviewedStorageFailsClosedAfterRealLifecycle" test`。检查真实 V1–V5 上报、派单、维修、完工和验收后的请求。有验收权但无评价权得到 403，有评价权但未接入存储得到 503。工单版本仍为 5，历史和审计各 5 条，原 M1 意图仍为 2 条。
2. 执行 `mvn -f services/maintenance/pom.xml -Dtest=EvaluationTest test`。检查未登录、停用、撤权、D 故障、CSRF、伪造字段、Unicode 边界、自评和他人访问，随后核对重试、不同键并发、权限裁剪、M1 回执和最后一步失败回滚。
3. 在隔离环境按接口契约发送 POST，真实 D 未授予评价权时不得成功。无生产存储时禁止返回虚构评价。本轮没有页面演示或真实 D 连接。

### 证据边界

- 真实 PostgreSQL 覆盖现有工单、历史、审计 outbox、幂等结果、M1 意图与 V1–V5 迁移。测试故障注入只在临时库执行。
- D 授权为 HTTP 替身，成功路径的评价存储为测试类内的提交后观察器。只验证业务逻辑和已有表事务，不能证明未来评价表唯一性、重启持久性或跨表原子性。生产代码没有内存替代或绕行权限。
- 待 M3 同伴评审后再实现新表和真实适配器，补测 V5 升级、空库重放、唯一约束、重启读取和全事务回滚。1A 验收不含 D-M3-09 联调、页面、GitHub CI 或发布。页面进度见下节。

## CF-M3-007 · 评价前端 1B（2026-12-24，用户已验收当前隔离范围）

[用户授权和实现选择](../../requirements/m3-joint-decisions.md) · [D-M3-09](../../requirements/m3-d-capability-requests.md) · [评价组件](../../../apps/web/src/components/WorkOrderEvaluation.vue) · [页面测试](../../../apps/web/src/components/WorkOrderEvaluation.test.ts)

沿用 1A 工作目录和接口。页面复用标签页会话、M3 独立 CSRF 和详情刷新。`VITE_M3_EVALUATION_ENABLED` 仅控制提交入口，默认关闭。当前 Docker 构建未传入该参数。本轮没有改动构建流水线、服务、迁移或服务器。

### 本地复现与观察

Node 24.22.1、npm 11.19.1。依赖按锁文件安装，最终均使用当前工作目录的依赖。在 `apps/web` 运行以下命令。

~~~powershell
npm.cmd test -- src/components/WorkOrderEvaluation.test.ts
npm.cmd test
npm.cmd run build
~~~

| 检查 | 实际结果 |
| --- | --- |
| 评价专项 | 20/20 通过。覆盖三种详情、开关与权限、评分和 500/501 码点、纯文本、连点、同键重试、令牌更新、撤权和账号切换、过期、版本冲突、存储未开放以及重新读取历史 |
| 全量测试 | 26 个文件、145/145 通过，包含上述 20 项 |
| 生产构建 | `vue-tsc --noEmit` 和 `vite build` 成功，转换 115 个模块 |
| 隐私反证 | 临时让维修人可见评语，运行 `npm.cmd test -- src/components/WorkOrderEvaluation.test.ts -t 'restricts worker detail'`。1 项按预期失败，页面包含测试评语。恢复后 SHA-256 与实验前一致，专项和全量均通过 |
| 测试修正 | 新增令牌失效重试用例时，未挂到文档的按钮模拟点击未发出重试，首次 19/20。挂到测试文档并调用按钮原生点击，验证按钮可用、共四次请求、新令牌与原幂等键，保留原断言后通过 |

### 人工核对步骤

1. 当前可复跑上述测试。默认关闭时，已有 M3 接入的本人报修详情 `/maintenance/:id` 对本人已完成且无评价的工单显示“评价功能暂未开放”，无提交按钮。未完成工单不显示评价表单。列表不根据主状态推断是否评价。
2. **以下步骤待联调**。V6、格式及 D-M3-09 经评审、实现并具备授权测试环境后，再核对 `VITE_M3_INTEGRATION_APPROVED=true` 和 `VITE_M3_EVALUATION_ENABLED=true` 的前端构建。使用具有独立评价权的原报修人打开已完成工单，选择星级，可选填写文字。未评分或超过 500 码点不能提交。
3. 核对先取 M3 `/csrf`，再向 `/api/v1/maintenance/work-orders/{id}/evaluation` 提交版本、评分及文字。连点只发一次。模拟断网后点击“重试原评价”，请求体和幂等键不变，重新获取令牌。成功后详情重读，状态仍为已完成，版本加一，只有一条评价历史，无修改入口。
4. 用范围内有派单权的调度员打开 `/maintenance-management/:id` 查看全文。无派单权的管理人员不展示评价。实际维修人打开 `/repairs/:id` 只能看评分，兼任调度员也不能看到评语。核对响应字段和页面，历史备注不含评语。
5. 核对仅有验收权、他人、撤权、过期和重复评价等路径。存储未就绪时禁止显示提交成功。切换用户或工单后旧请求不得更新当前页面。

本轮测试在 Vitest 和 happy-dom 中挂载真实 Vue 页面和客户端，使用测试身份、路由与 HTTP 替身。未执行真实浏览器、真实 D 登录授权、前后端联调、评价落库、远程 CI 或部署。CF-M3-007 保持 `in_progress`。

## CF-M3-006 · 超时识别与升级准备 2A（2026-12-24，用户已验收当前隔离范围）

继续使用上述 1A、1B 工作目录。仅新增[只读扫描](../../../services/maintenance/src/main/java/io/campusflow/maintenance/EscalationScan.java)、[升级准备与 D 适配口](../../../services/maintenance/src/main/java/io/campusflow/maintenance/EscalationPreparation.java)及[专项测试](../../../services/maintenance/src/test/java/io/campusflow/maintenance/EscalationTest.java)。[规则和待决项](../../requirements/m3-joint-decisions.md) · [D 交接](../../requirements/m3-d-capability-requests.md)

### 本地复现

从仓库根目录使用前述 Maven、JDK 与缓存。只启动本机回环临时库。

~~~powershell
mvn -o "-Dmaven.repo.local=D:/CampusFlow-Tools/m2/repository" "-DargLine=-Djava.io.tmpdir=D:/CampusFlow-Tools/tmp" -B -ntp -f services/maintenance/pom.xml "-Dtest=EscalationTest" test
mvn -o "-Dmaven.repo.local=D:/CampusFlow-Tools/m2/repository" "-DargLine=-Djava.io.tmpdir=D:/CampusFlow-Tools/tmp" -B -ntp -f services/maintenance/pom.xml verify
~~~

| 检查 | 观察结果 |
| --- | --- |
| 首轮专项 | 7 项中 1 项报 IDEMPOTENCY_CONFLICT。不同测试工单复用了派单键，独立的 dispatch_results 不随工单级联清空。修正临时库隔离，每单使用独立键，保留断言并增加已超时工单返工测试 |
| 专项复测 | 8/8 通过。PostgreSQL 17.11 临时空库成功应用 V1–V5，未新增迁移 |
| 轮次反证 | 临时将进入阶段的真实历史 ID 替换为每次随机的 UUID。使用同一 Maven 前缀运行 `"-Dtest=EscalationTest#rescanPreservesRoundAcrossNewScannerAndNonTransitionUpdates" test`。1 项按预期失败，候选轮次 ID 与数据库历史不符。恢复后 SHA-256 与实验前一致 |
| 恢复后全量 | EligibilityGuardTest 3、EscalationTest 8、EvaluationTest 10、ReportingTest 38，共 59 项通过，失败、错误、跳过均为 0，构建成功 |

### 人工验收要点

1. 运行专项命令，在 `services/maintenance/target/surefire-reports` 核对 8 项结果。检查到期前、恰好到期和到期后边界，四阶段起点和限时独立。测试短时限与时间移动只存在于测试代码。
2. 在 `lifecycleStartsNewRoundsWithoutChangingTheOrder` 和 `reworkDoesNotInheritAnOverdueRepairDeadline` 中核对真实业务服务的创建、派单、开始、完工、驳回、再次完工、验收。返工不继承旧逾期，验收通过后不再入选。七步后版本为 7、历史 7 条、座位意图 2 条。
3. 核对新扫描器复扫相同轮次、非状态更新、缺少或错误历史、空页游标。`planUsesStoredScopeAndHasNoBusinessSideEffects` 重复准备仍只有创建历史与创建审计各一条，没有新增通知或座位意图。
4. 核对未配置适配器、空结果、部分结果、错误范围、未授权、D 故障、缺少系统身份及目录查询期间发生派单。均未产生可用升级计划，伪造范围在查目录前被拒绝。

### 证据边界

数据库与内部业务服务真实运行，身份上下文、派单资格和 D 目录、系统身份由测试提供。无新增 HTTP 入口或页面。重建扫描器只能验证稳定标识，无法证明跨进程重启或并发执行时只落一次库。未评审或未验证的部分包括最终时限、D 真实接入、升级存储与事务去重、失败留痕、调度、投递和重试。本次没有执行真实升级，CF-M3-006 保持 `in_progress`。

## CF-M3-006 · 超时升级处理 2B（2026-12-24，用户已验收当前隔离范围）

[单轮处理器](../../../services/maintenance/src/main/java/io/campusflow/maintenance/EscalationProcessor.java) · [存储接口](../../../services/maintenance/src/main/java/io/campusflow/maintenance/EscalationStore.java) · [专项测试](../../../services/maintenance/src/test/java/io/campusflow/maintenance/EscalationProcessorTest.java) · [用户授权及处理规则](../../requirements/m3-joint-decisions.md) · [D-M3-10/11](../../requirements/m3-d-capability-requests.md)

### 本地复现

沿用前述 JDK 27、Maven 3.9.11 及本机依赖缓存。在仓库根目录执行。

~~~powershell
mvn -o "-Dmaven.repo.local=D:/CampusFlow-Tools/m2/repository" "-DargLine=-Djava.io.tmpdir=D:/CampusFlow-Tools/tmp" -B -ntp -f services/maintenance/pom.xml "-Dtest=EscalationProcessorTest" test
mvn -o "-Dmaven.repo.local=D:/CampusFlow-Tools/m2/repository" "-DargLine=-Djava.io.tmpdir=D:/CampusFlow-Tools/tmp" -B -ntp -f services/maintenance/pom.xml verify
~~~

| 检查 | 实际结果 |
| --- | --- |
| 初次专项 | 10/10 通过，随后增加通知重试和存储冲突两个场景 |
| 故意破坏并发去重 | 临时移除处理器中的 `store.recorded` 判断，使用同一 Maven 前缀运行 `"-Dtest=EscalationProcessorTest#concurrentPreparationsCommitOnlyOneRound" test`。1 项失败，两个线程均返回 RECORDED，预期其中一个为 ALREADY_RECORDED。恢复后处理器 SHA-256 与实验前一致 |
| 恢复后专项 | 12/12 通过。PostgreSQL 17.11 临时空库应用 V1–V5，未引入新表或迁移 |
| 全量 verify | EligibilityGuardTest 3、EscalationProcessorTest 12、EscalationTest 8、EvaluationTest 10、ReportingTest 38。共 71 项通过，失败、错误和跳过均为 0，构建成功 |

### 人工核对步骤

1. 复跑专项命令，检查 `services/maintenance/target/surefire-reports` 的 EscalationProcessorTest 报告。本阶段没有页面、公开 API 或定时触发入口。未提供存储时 `process` 抛出 `ESCALATION_STORAGE_NOT_READY`，无业务副作用。
2. 核对同轮重扫和双线程同时准备，一次记录、一次已记录。成功轮次只增加一条审计、每位接收人一条独立通知。伪造范围、时限变化、已派出或已验收的过期候选不产生升级。返工允许识别新轮次，原工单状态、版本、历史、座位意图不由升级处理器修改。
3. 在 `secondNoticeFailureRollsBackAuditAndFirstNoticeThenRetriesWithFreshScope` 中，临时库触发器使第二条通知失败。升级审计及第一条通知全部回滚。重试重新解析接收人，只为仍获授权的接收人入队。确认失败原因采用受限代码、重试时间前不再查询 D、迟到的失败不覆盖成功。
4. 审计传输替身首次失败后观察 RETRY、错误码及次数，恢复后同一载荷重发。通知使用本机回环 HTTP 替身，一人 202、一人 503，重试只发送后者并沿用 ID 与载荷。202 代表受理，未验证送达或已读。

### 证据边界

- 真实 PostgreSQL 覆盖现有工单行锁、状态转换、审计与通知入队、回滚及队列重试状态。仅测试环境移动重试时间和注入故障。
- 升级存储替身通过内存中的候选事件与已提交审计行关联观察结果，失败状态在测试事务提交后记录。生产实现不依赖审计行去重。尚未验证升级表的唯一约束、跨表原子性、失败持久化或跨进程重启。待评审后需补测以上场景。
- D 接收人、系统身份、派单资格和投递均使用替身。正式时限、升级策略、撤权复核、永久拒绝、调度及真实联调待完成。无远程 CI 或部署。CF-M3-006 保持 `in_progress`。

## CF-M3-006 · 管理端超时展示 2C（2026-12-24，用户已验收当前隔离部分）

[用户授权与内部口径](../../requirements/m3-joint-decisions.md) · [查询字段](../../../contracts/m3-repair-api.md) · [管理页面](../../../apps/web/src/views/ManagementView.vue) · [D 待办](../../requirements/m3-d-capability-requests.md)

### 本地复现与结果

仓库根目录执行后端命令，再进入前端目录。沿用上文 Maven 3.9.11、JDK 27、Node 24、npm 11 和已安装依赖。

~~~powershell
mvn -o "-Dmaven.repo.local=D:/CampusFlow-Tools/m2/repository" "-DargLine=-Djava.io.tmpdir=D:/CampusFlow-Tools/tmp" -B -ntp -f services/maintenance/pom.xml "-Dtest=EscalationViewTest,EscalationTest,EscalationProcessorTest" test
mvn -o "-Dmaven.repo.local=D:/CampusFlow-Tools/m2/repository" "-DargLine=-Djava.io.tmpdir=D:/CampusFlow-Tools/tmp" -B -ntp -f services/maintenance/pom.xml verify
Set-Location apps/web
npm.cmd test -- src/components/WorkOrderEscalation.test.ts
npm.cmd test
npm.cmd run build
~~~

| 验证 | 实际观察 |
| --- | --- |
| [后端专项](../../../services/maintenance/src/test/java/io/campusflow/maintenance/EscalationViewTest.java) | 初次运行三个超时测试类 26/26，随后增加已完成工单保留升级历史测试。最终全量中 2C 查询 7 项、超时相关共 27 项通过 |
| 权限反证 | 临时去掉 `Management.readDetail` 的派单权限判断，使用同一 Maven 前缀运行 `"-Dtest=EscalationViewTest#requiresBothPermissionsAndScopeBeforeReadingRecords" test`。1 项按预期失败，只读管理员响应出现 `$.escalation`。恢复后文件 SHA-256 与实验前一致 |
| 后端全量 | 78/78 通过，失败、错误及跳过均为 0，构建成功。使用本机临时 PostgreSQL 17.11 和 V1–V5 |
| [页面专项](../../../apps/web/src/components/WorkOrderEscalation.test.ts) | 初次 14/14，补充未配置提示和后台刷新失败恢复，最终 16/16 通过 |
| 前端全量与构建 | 27 个文件 161/161 通过。vue-tsc 类型检查和 Vite 生产构建通过，转换 118 个模块 |

### 人工核对

1. 目前可复跑以上检查。已接入 M3 的环境使用范围内同时具备管理查询与派单权限的账号，查看 `/maintenance-management` 和 `/maintenance-management/:id`。有有效阶段历史但无正式时限配置时列表仅提示一次，详情显示阶段起点和“时限未配置”。未接入升级存储时显示“升级记录暂不可用”。
2. 核对 `GET /api/v1/maintenance/management/work-orders` 及详情，列表按授权范围分页和筛选，不逐行请求详情。只有查询权时不返回升级字段，越范围详情 404。更换账号、院系、权限或刷新失败时不应显示旧范围的升级信息。
3. 以下现已由隔离测试覆盖，待真实环境复验。比较时限内和已超时标记、上海时间、早期维修与返工轮次、本轮待重试及已完成后的历史。没有记录与没有接入明确区分，页面不提供升级触发按钮。检查详情不暴露接收人、系统操作者、审计事件 ID 和错误原文。
4. 对照派单回执、独立操作历史、本人及维修人接口，确认未混入管理端超时信息。核对未知筛选参数被拒绝，原分页统计与状态筛选保持一致。

后端以 MockMvc 进入实际管理查询和 D 客户端，授权使用本机 HTTP 替身，时限和升级记录来自测试配置。前端使用 Vitest、happy-dom、Vue 页面与实际客户端，路由和网络响应为替身。没有执行真实浏览器与前后端贯通、真实 D 登录、升级持久化、通知投递、远程 CI 或部署。CF-M3-006 保持 `in_progress`。

## CF-M3-006 · 后台调度 2D（2026-12-24，用户已验收当前隔离部分）

[调度器](../../../services/maintenance/src/main/java/io/campusflow/maintenance/EscalationSchedule.java) · [定时与开关测试](../../../services/maintenance/src/test/java/io/campusflow/maintenance/EscalationScheduleTest.java) · [数据库串联测试](../../../services/maintenance/src/test/java/io/campusflow/maintenance/EscalationProcessorTest.java) · [用户授权与内部方案](../../requirements/m3-joint-decisions.md) · [D 对接](../../requirements/m3-d-capability-requests.md)

### 本地复现

在仓库根目录使用前文的离线 Maven 和 JDK。以下是恢复正确实现后的命令。仅使用本机测试进程与临时库，不需要部署或配置 D。

~~~powershell
mvn -o "-Dmaven.repo.local=D:/CampusFlow-Tools/m2/repository" "-DargLine=-Djava.io.tmpdir=D:/CampusFlow-Tools/tmp" -B -ntp -f services/maintenance/pom.xml "-Dtest=EscalationProcessorTest,EscalationScheduleTest,EscalationTest,EscalationViewTest" test
mvn -o "-Dmaven.repo.local=D:/CampusFlow-Tools/m2/repository" "-DargLine=-Djava.io.tmpdir=D:/CampusFlow-Tools/tmp" -B -ntp -f services/maintenance/pom.xml verify
~~~

| 检查 | 观察结果 |
| --- | --- |
| 定时器与启动条件 | 3 项。默认未注册，显式开启但逐一缺少策略、时限、存储、接收人或系统身份时仍不启动。非法策略被拒绝。空页有后续游标时继续，注入查询异常后从原游标重试，末页后从头开始。重复初始化仍为同一线程，关闭上下文终止扫描 |
| 真实临时 PostgreSQL 17.11，沿用 V1–V5 | 处理器 15 项，含 2D 新增 3 项。实际定时器驱动扫描与提交，检查一条新增审计及两位接收人的通知。异常历史占整页时仍找到后两单，重扫没有重复入队，工单、历史、M1 意图不变。单笔意外异常不阻塞后续，准备失败进入待重试，未到期不重复查 D |
| 游标反证 | 临时将 `after = batch.nextAfter()` 改为 `after = null`，用同一 Maven 前缀运行 `"-Dtest=EscalationProcessorTest#scheduledPagesSkipBrokenHistoryAndWrapWithoutDuplicateEvents" test`。1 项按预期失败，首个异常页期望 `more=true`，实际为 `false`。恢复前后原文件 SHA-256 一致，前缀 `FEC6163D275F` |
| 恢复后验证 | 超时专项 33/33，M3 后端全量 84/84，失败、错误、跳过均为 0，Maven 构建成功 |

### 人工验收与未覆盖范围

1. 复跑专项命令，对照测试报告与上表。测试中缺少适配口和注入故障会触发预期告警。检查调度日志只含计数、结果分类或异常类型，无凭据、工单正文或用户身份。
2. 对照 `realTimerScansAndCommitsBeforeTheNextSweep`、`scheduledPagesSkipBrokenHistoryAndWrapWithoutDuplicateEvents`、`scheduledPageIsolatesFailuresAndHonorsRetryDeadline` 的数据库断言。时限和间隔由测试显式提供，临时库随测试结束关闭。页面和公开 API 无变化，没有手工触发入口。
3. 正式配置未开启 `maintenance.escalation-enabled`。扫描游标仅在本进程有效。一轮所需时间包含各页处理和等待，重试时间是最早允许处理的时间。正式启用前需按规模评估积压、重启及多实例行为。

D 目录、系统身份、升级存储使用测试替身。2D 验证到实际本地队列表为止，2B 既有投递测试仍使用本机 HTTP 替身。未验证真实升级表唯一性、进程重启恢复、D 授权或真实送达。未改或运行前端、未操作服务器、未执行远程 CI。CF-M3-006 保持 `in_progress`。

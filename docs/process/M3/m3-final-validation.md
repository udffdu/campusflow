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

# CampusFlow · 校园资源协同平台

CampusFlow 把**个人座位预约、整间教室申请和故障报修**放在同一个工作台。用户登录一次，系统根据账号权限显示可用功能。学生可以预约和签到，教师可以申请教室，管理人员和维修人员可以处理审批与工单。

## 系统如何协作

所有模块共用一套空间目录，按 **校区 → 楼栋 → 教室 → 座位** 组织。座位服务统一判断某个时段能否预约，综合考虑开放时间、个人预约、整室占用和维修限制。

```mermaid
flowchart TD
    Web["Vue 工作台"] --> Gateway["统一 API 网关"]
    Gateway --> Rooms["教室申请与审批 · M2"]
    Gateway --> Seats["座位预约与占用 · M1"]
    Gateway --> Repair["报修与维修 · M3"]
    Gateway -->|登录、空间管理| Platform["公共平台 · D"]
    Rooms -->|申请或释放整室占用| Seats
    Repair -->|设置或解除维修限制| Seats
    Rooms --> Platform
    Seats --> Platform
    Repair --> Platform
```

箭头表示调用方向。三个业务服务都向公共平台核验身份和读取空间信息。每个服务独立管理自己的 PostgreSQL 数据库，跨模块通过 API 交换信息。

| 模块 | 主要职责 | 代码目录 |
|---|---|---|
| 网页与网关 | 按权限展示菜单、转发请求、通知页面刷新 | [apps/web](apps/web) |
| 公共平台（D） | 登录、角色权限、院系、空间目录、通知与审计 | [services/platform](services/platform) |
| 座位预约（M1） | 查询空座、预约与取消、签到与退座、统一判断占用冲突 | [services/seats](services/seats) |
| 教室申请（M2） | 整室申请、初审与终审、跟踪占用确认结果 | [services/rooms](services/rooms) |
| 报修维修（M3） | 故障上报、派单、维修、完工与验收 | [services/maintenance](services/maintenance) |

例如，某教室周一 14:00–16:00 的整室申请获批后，该时段不再提供个人座位。若教室同时在维修，撤销整室申请只释放这次申请的占用，维修限制仍然生效。

## 用户角色与权限

一个账号可以拥有多个角色，登录后自动合并权限。自定义角色按勾选的权限生效。所有用户都可以查看工作台、查看本人通知并标记已读、修改自己的密码和退出登录。

| 内置角色 | 可以执行的操作 |
|---|---|
| 普通成员 | 浏览校区、楼栋、教室和座位，查看本人的教室申请记录。 |
| 座位预约用户 | 查询空座、筛选有插座的座位、预约、签到、退座、查看历史和再次预约。开始前可取消本人尚未签到的预约。 |
| 教室申请人 | 浏览空间、提交整室申请、跟踪审批进度、撤销本人申请。已获批的申请只能在使用开始前取消。 |
| 院系审核员 | 查看本院系的教室申请，初审通过或驳回。 |
| 教室审批员 | 对本院系申请进行终审、取消符合条件的申请，必要时重试占用同步。 |
| 报修人 | 选择教室提交故障、跟踪本人报修进度，完工后验收通过或驳回。 |
| 工单调度员 | 查看管理范围内的工单，选择维修人员派单，查看维修与已有预约的冲突。 |
| 维修人员 | 查看分配给自己的工单、开始维修、提交完工说明。 |
| 空间管理员 | 维护本院系的教室、开放时段和座位，查看已启用教室的当日签到码和本人的教室申请。 |
| 运营管理员 | 在“预约运营”查看本院系的预约明细、签到率、违约次数和座位利用率。数据只读，不显示学生身份信息。 |
| 审计员 | 查询本院系的操作审计记录、浏览空间、查看本人的教室申请记录。 |
| 系统管理员 | 管理账号、角色、权限、院系和各级空间，查看审计记录、重试通知投递，也可申请和审批教室。查看签到码受教室所属院系限制。 |

**系统管理员**在“账号与权限”中分配角色，修改自己的角色需由另一位管理员操作。调整后请重新登录以更新菜单。座位预约、运营统计和工单处理需分别授权。系统管理员和空间管理员要查看签到率，都需兼任**运营管理员**。

同一份教室申请的初审和终审须由不同人员完成，申请人不能自审。维修人员也不能验收自己维修的工单。

## 开发环境

| 部分 | 技术与版本 |
|---|---|
| 前端与网关 | Vue 3、TypeScript、Vite 8，使用 Node.js 22.12.0 及以上和 npm |
| 后端 | JDK 21、Spring Boot 3.5.16，仓库自带 Maven Wrapper |
| 数据库 | PostgreSQL 17.11，本地也已验证 18，使用 Flyway 管理表结构 |
| 本地启动工具 | Windows PowerShell、Python 3.11 及以上 |

## 快速启动

以下两种方式任选一种。两者默认使用独立的本地数据库。

### 方式一 · Windows 本地开发

安装上表中的工具，确保 `java`、`javac`、`node`、`npm.cmd` 和 `python` 可用。若脚本找不到 PostgreSQL，将环境变量 `PG_BIN` 设为其 `bin` 目录。

在仓库根目录打开 PowerShell，首次运行需要联网下载依赖。

```powershell
.\scripts\campusflow.ps1 start
```

脚本会编译四个后端、准备前端依赖、初始化数据库并启动全部服务。保留终端，等控制台显示访问地址后打开 [本地工作台](http://127.0.0.1:5173)。

首次使用 **admin** 登录。在另一个 PowerShell 窗口读取本机生成的初始密码，登录后请修改密码。

```powershell
$cfHome = if ($env:CF_LOCAL_HOME) { $env:CF_LOCAL_HOME } else { Join-Path $env:LOCALAPPDATA 'CampusFlow-local' }
(Get-Content (Join-Path $cfHome 'credentials.json') -Raw | ConvertFrom-Json).admin
```

若指定了 `CF_LOCAL_HOME`，请在两个窗口使用相同目录。修改密码后，凭据文件仍保留初始值，请勿分享或提交。

新数据库没有预置教室和座位。先在“空间资源”逐级创建空间并设置教室开放时段，再到“账号与权限”创建用户、分配角色。

| 日常操作 | 在仓库根目录执行 |
|---|---|
| 后端未改动，直接启动 | `.\scripts\campusflow.ps1 start -NoBuild` |
| 停止应用，保留数据库运行 | `.\scripts\campusflow.ps1 stop` |
| 应用退出后停止数据库 | `.\scripts\campusflow.ps1 stop-db` |

### 方式二 · Docker Compose

安装 Docker Engine、Docker Compose 2.24.4 及以上和 Python 3.11 及以上。从仓库根目录执行以下命令。仅首次创建实例时运行 `python configure.py`。

```sh
cd infra/stack
python configure.py
docker compose up -d --build
```

服务就绪后打开 [容器版工作台](http://127.0.0.1:8088)。账号为 **admin**，初始密码见 `infra/stack/.env` 中的 `BOOTSTRAP_ADMIN_PASSWORD`。在同一目录运行 `docker compose down` 可停止服务并保留数据卷。

## 延伸阅读

- [开发环境自动部署、生产审批与应用回滚](infra/delivery/README.md)

- [Windows 环境排错与数据库备份](infra/README.md)
- [本地联调与验证记录](docs/process/local-integration-results.md)
- [系统设计 · 登录、资源占用与实时更新](docs/architecture/local-integration.md)
- [智能助手 · 业务需求、架构图与对话流程](docs/architecture/agent.md)
- [跨模块接口与数据约定](contracts/local-integration.md)
- [容器运行指南 · HTTPS、备份与恢复](infra/stack/README.md)

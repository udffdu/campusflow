# 环境与交付配置

日常启动和停止见[快速启动](../README.md#快速启动)。容器配置见[四模块 Compose 与 HTTPS](stack/README.md)。

## Windows 环境排查

### 确认代码完整

在编辑器中打开项目根目录，在该目录新建 PowerShell 终端。根目录应同时包含 `apps`、`services` 和 `scripts`。以下命令均从这里执行。

```powershell
Get-Location
git branch --show-current
Get-Item .\scripts\campusflow.ps1, .\scripts\local_stack.py, .\scripts\check_local_stack.py, .\services\platform\mvnw.cmd, .\apps\web\package-lock.json
```

应列出五个文件。如果找不到文件，先确认终端所在目录，再核对团队提供的分支或代码包是否包含本地集成版本。仅有旧版 `infra/compose.yml` 无法启动全部模块。

### 检查工具路径

```powershell
if ($env:JAVA_HOME) { $env:Path = "$env:JAVA_HOME\bin;$env:Path" }
java -version
javac -version
node --version
npm.cmd --version
python --version
```

如果命令找不到或版本不符，先修正安装路径。下方是**可选配置**，只执行需要的行。按提示输入自己电脑上的目录，路径两侧不加引号。临时变量只在当前终端有效。

```powershell
$env:JAVA_HOME = Read-Host '输入 JDK 21 根目录（包含 bin 文件夹）'
$env:Path = "$env:JAVA_HOME\bin;$env:Path"
$nodeDir = Read-Host '输入包含 node.exe 和 npm.cmd 的目录'
$env:Path = "$nodeDir;$env:Path"
```

启动脚本会尝试从注册表查找 PostgreSQL，也可以通过 PATH 查找。如果装了多个版本，或启动提示 `Set PG_BIN`，请显式指定所用版本的 **bin 目录**。已有数据时沿用初始化时的 PostgreSQL 主版本。

```powershell
$env:PG_BIN = Read-Host '输入 PostgreSQL 的 bin 目录'
& "$env:PG_BIN\initdb.exe" --version
& "$env:PG_BIN\pg_ctl.exe" --version
& "$env:PG_BIN\psql.exe" --version
```

## 单独构建、初始化与联调

每次新开终端，先进入项目根目录并恢复所需的临时环境变量。应用已在运行时直接访问工作台。需要重新编译或重启时，先在原终端按 `Ctrl+C`，或从另一个终端执行 `stop`，等原进程退出后再启动。

| 场景 | PowerShell 命令 |
|---|---|
| 只编译后端并准备前端依赖，不启动服务 | `.\scripts\campusflow.ps1 build` |
| 只准备并启动数据库实例、创建库和账号 | `.\scripts\campusflow.ps1 init` |
| 立即备份运行中的四个开发库 | `.\scripts\campusflow.ps1 backup` |
| 隔离联调，先停止应用并执行 `build` | `.\scripts\campusflow.ps1 check` |

日常修改 Vue 组件可直接使用 Vite 热更新。拉取的代码若修改了 `apps/web/package-lock.json`，请在停止应用后从根目录执行 `npm.cmd --prefix .\apps\web ci`，再启动。单独运行 `build` 不会执行完整测试。运行 `check` 使用临时库并在结束后退出，之后需重新执行 `start -NoBuild` 才能继续使用开发环境。

### 启动失败时先看这里

| 现象 | 处理方法 |
|---|---|
| PowerShell 提示禁止执行脚本 | 环境检查通过后，显式指定 `PG_BIN` 或把数据库工具加入 PATH，再从根目录执行 `python .\scripts\local_stack.py start`。停止应用可按 `Ctrl+C` |
| 首次构建下载失败 | 查看第一个失败的下载地址，确认能访问 Maven Central 和 npm 配置的源。解决网络问题后重新执行 `start` |
| 端口占用、JAR 无法替换 | 先确认是否已有一套应用运行。停止旧实例或独立演示，等待进程退出。不要误停其他项目的数据库 |
| `Service … exited` 或 `Startup timeout` | 按下面的端口表确定模块，查看对应日志中的第一处错误 |
| 找不到原凭据或数据目录不匹配 | 核对启动目录配置和数据库实例，恢复配套备份。不要删除原库或重新生成凭据 |

以下命令查看本机监听端口和最近的服务日志。按需将 `seats.log` 换成其他模块的文件名。

```powershell
$cfHome = if ($env:CF_LOCAL_HOME) { $env:CF_LOCAL_HOME } else { Join-Path $env:LOCALAPPDATA 'CampusFlow-local' }
netstat -ano -p TCP | Select-String ':(5173|808[0-3]|55432|55433)\s+.*LISTENING'
Get-Content (Join-Path $cfHome 'seats.log') -Tail 60
```

## 本地备份与排错

默认目录为 `%LOCALAPPDATA%\CampusFlow-local`，可通过 `CF_LOCAL_HOME` 指定。启动器等应用就绪后检查最近 24 小时是否有完整快照。若没有则立即备份，成功后约每 24 小时再运行一次，失败约 5 分钟后重试。停止应用后自动备份暂停。

| 位置 | 用途 |
|---|---|
| `pgdata` | 开发库 55432。隔离测试使用临时目录和 55433 |
| `web.log` | 网页和本地网关 5173 |
| `platform.log`、`seats.log`、`rooms.log`、`maintenance.log` | 依次对应 8080、8081、8082、8083 |
| `postgres.log`、`backup.log` | 数据库和自动备份日志 |
| `backups/<UTC时间>/` | 四个独立 dump 和 SHA256SUMS 清单 |

四库依次导出，不能保证跨库处于同一瞬间。快照存放在本机，未自动加密、异地复制或删除。请保护目录、监控空间并单独安全保管原始凭据。恢复时先在隔离库验证，参照[恢复步骤](stack/README.md#自动备份与恢复)。不要删除 `pgdata` 或 `credentials.json` 来修复登录问题。

## 旧版两服务 Compose

本次提供 D + M2 + web + 两个独立 PostgreSQL 的本地持久化编排。华为云尚未申请；这不是全组生产交付配置。

需要 Docker Compose v2。在本目录复制 `.env.example` 为被忽略的 `.env`，替换所有密码占位值并配置 M2_SERVICE_KEY，再运行：

```sh
docker compose --env-file .env up --build -d
```

打开 [本地应用](http://127.0.0.1:8088)，账号 admin，密码为你设置的初始化密码。数据库使用命名卷持久化，日常运行 `docker compose down` 停止并保留数据，不要附带删除卷选项。
仅网页端口绑定宿主回环，数据库与后端没有宿主端口。后端启动时 Flyway 自动迁移；M2_SERVICE_KEY 必须生成至少 32 字符随机值并在 D/M2 一致配置；M2_OCCUPANCY_KEY 与 M1_URL 在真实 M1 接入后配置。缺少 M1 时审批占用和释放保持处理中，不会虚假成功。正式 HTTPS 须设置 COOKIE_SECURE=true。

当前环境没有 Docker，本次已验证独立 Java/Vue 与真实 PostgreSQL 17 的运行，尚未验证镜像构建和 Compose 启动。基础镜像标签尚未锁定 digest，发布前应确认制品来源。

云端仍待完成：

- 讨论候选：Docker Compose；开发、测试、生产的数据库、配置和凭据隔离。
- 华为云规格、系统版本、网络与预算待确认；不在预备阶段采购。
- 后续编排覆盖 web、D、M1、M2、M3 和数据库，具备健康检查、持久化和备份。
- 构建在 CI 完成；测试自动部署整套版本，生产人工批准后部署同一制品。
- 按环境串行部署，协调部署窗口；迁移失败时停止发布。
- 数据库账号按模块限制权限，迁移历史分开维护；空库可重建，种子数据可重复执行。
- 回退优先使用兼容旧版本的 schema；破坏性迁移另定恢复方案并验证备份。

真实配置接入时必须增加实际构建、迁移、部署与回退验证；不建立永远成功的占位部署任务。

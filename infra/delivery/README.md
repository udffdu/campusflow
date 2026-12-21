# CampusFlow 发布和回退

## 日常操作

1. 提交 PR。Repository checks 在独立 runner 上验证测试、容器启动、网关到四个 API 的路由和四库备份。PR 不使用服务器密钥。
2. 合并到 main。主干 push 的 Repository checks 成功后，[CampusFlow delivery](https://github.com/udffdu/campusflow/actions/workflows/delivery.yml) 构建并测试镜像，将应用和 PostgreSQL 镜像一起归档。发布编号由提交 SHA、运行编号和尝试次数组成。摘要在运行首页，制品保留七天。
3. development 自动接收归档，核对 SHA-256 和镜像 ID，完成启动检查。通过 SSH 隧道检查页面。确认状态后，让另一位审批人在该次运行的 Review deployments 选择 production，核对提交和开发验证结果，批准或拒绝。生产使用同一份归档。过期 main 提交拒绝发布。
4. 回滚时，在该工作流选择 Run workflow、main、目标环境。手动运行仅支持回退。production 仍需独立审批。仅能切换到该服务器上一个健康版本，首次发布前没有可回退版本。回退后再次执行会切回回退前的版本。操作前核对 current 和 previous，暂停同环境的其他发布。

## 验证

服务器保留默认回环地址。每次连接一台机器，使用 `ssh -N -L 127.0.0.1:8088:127.0.0.1:8088 <SSH主机>`，访问 http://127.0.0.1:8088/ 和 /release.txt 。使用 127.0.0.1 和相同端口以符合预约服务的来源检查。切换环境前关闭隧道并用独立浏览器配置。管理员首次登录凭据在各机 /opt/campusflow/infra/stack/.env，首次登录后修改。

在目标服务器用管理员身份检查 `/usr/local/sbin/campusflow status` 及 `/opt/campusflow/state/history`。容器日志通过 `docker compose -p campusflow` 配合已安装的两个配置文件查看。不要粘贴展开的配置、令牌或密码。发布期间应用会短暂重启。

每次升级前以及每日由 backup 执行四库快照，目录在 /opt/campusflow/infra/stack/backups。保留卷和原密钥。应用回退只切换已记录的镜像，数据库迁移须向后兼容。若不兼容，暂停写入并按[数据库恢复指南](../stack/README.md)在独立库验证后另行处理。持续监控磁盘并按团队保留策略归档备份及旧镜像，勿清除当前或上一版。磁盘剩余不足 4 GiB 时拒绝新包。

## 初次安装和维护

- Ubuntu x86_64 需 Docker、Compose v2.24.4+、Python 3、curl、jq、sudo 和 OpenSSH。以 root 从审核后的仓库根目录运行 `bash infra/delivery/install.sh "ssh-ed25519 <公钥> campusflow-development"`。生产使用单独密钥和 campusflow-production 注释。脚本保留已有 .env。主机端脚本及 Compose 配置变更须单独审核安装。
- GitHub development、production 均只允许 main 分支，分别配置 CF_HOST、CF_HOST_KEY（固定的 ssh-ed25519 主机公钥）、CF_SSH_KEY（专用私钥）。production 设置管理员为必需审批人，禁止自审和管理员绕过。部署用户没有交互式入口，只有强制发布命令。无需开放数据库、Docker 或额外 Web 端口。
- 若首次发布失败，先排查网络、镜像、迁移和健康检查。请勿删除数据卷。历史记录中的 FAILED 后应有 recovered 或人工干预提示。制品过期后重新运行已通过的最新 main CI 以发起新一轮交付。
- 若 PostgreSQL 在创建角色前因文件权限中断，重启时不会再次执行初始化脚本。先检查四库及对应角色均不存在，修正脚本读取权限后才可用 postgres 用户重放原始 init.sh。已有部分对象时停止并单独制定恢复计划。
- 仅在首次安装已经收到经校验制品、没有健康版本、最后一条记录为该制品 FAILED 时，主机管理员可在修复原因后运行 `/usr/local/sbin/campusflow "retry-first <发布编号> <已核实的SHA-256>"`。不得用于跳过审批。脚本会重新比对本地镜像 ID 并执行完整健康检查。部署专用账号无此权限。

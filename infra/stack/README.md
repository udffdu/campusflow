# CampusFlow 整套 Compose 运行指南

本目录是新建的独立实例。使用 Docker Engine、Docker Compose v2.24.4 以上与 Python 3.11+。命令从仓库根目录开始。没有 Docker 时可使用 [Windows 启动脚本](../../README.md#快速启动)。

## 本机启动

```powershell
Set-Location infra/stack
python configure.py
docker compose config --quiet
docker compose up -d --build
docker compose ps
docker compose logs --tail 40 platform seats rooms maintenance gateway web
```

仅新实例首次执行 `python configure.py`。它在当前配置目录生成私有 `.env`，已有文件会保留。后续从本目录执行 `docker compose up -d --build` 即可。后台容器启动后还需等待四个应用完成迁移。用浏览器访问 [健康检查](http://127.0.0.1:8088/api/v1/health) 和 [工作台](http://127.0.0.1:8088)。管理员为 `admin`，初始密码在本目录 `.env` 的 `BOOTSTRAP_ADMIN_PASSWORD` 字段。不要把整个文件、配置展开结果或凭据发给其他成员。

- 默认只发布本机 8088 端口。使用 `127.0.0.1`，保持与 M1 校验的来源一致。
- 前端和 API 由 Nginx 统一接入。Node 网关转发到 platform、seats、rooms、maintenance。只有网关处理浏览器的标签页标识和推送连接。服务间调用使用容器网络。
- 一台 PostgreSQL 容器拥有四个独立数据库，每个应用只获得本模块的数据库密码。首次建库脚本只在空数据卷执行。更换环境变量不会重置已有数据库的账号。
- 开发脚本、旧版两模块 Compose 和本目录使用不同数据目录。首次启动看不到其他环境中的业务记录。不要直接复用其他版本的数据库目录。
- 停止使用 `docker compose down`，保留命名卷。日常停止请勿加 `-v`。更新网关文件后执行 `docker compose restart gateway`。

## HTTPS 配置

以下操作仅供获准部署的维护者使用。新服务器先在本目录生成独立的 `.env`。已有实例必须使用原密钥。设置 `CF_DOMAIN` 为实际 DNS 主机名，不含协议、端口和路径。将与域名匹配的证书链和私钥分别放在 `secrets/fullchain.pem` 与 `secrets/privkey.pem`，限制文件访问权限。正式环境使用独立密钥和受控存储，避免与开发环境共用。

```sh
docker compose -f compose.yml -f https.yml config --quiet
docker compose -f compose.yml -f https.yml up -d --build
docker compose -f compose.yml -f https.yml exec web nginx -t
```

HTTPS 覆盖配置只发布 443，开启 Secure Cookie，M1 的浏览器来源为 `https://` 加 `CF_DOMAIN`。后续启停和检查需沿用这两个 `-f` 参数。证书续期后检查配置并执行 `exec web nginx -s reload`。本配置不申请域名、签发或自动续期证书。未配置邮件时站内信仍可使用，外部邮件需单独配置平台 SMTP 变量。

上线前用真实证书检查浏览器连接、四模块读写、账号隔离、推送和备份。共享环境让组员访问同一 HTTPS 地址，勿开放数据库或业务容器端口。

## 自动备份与恢复

备份服务使用各库的业务账号，启动后检查四库迁移表，逐库执行自定义格式的 `pg_dump`，每次成功后等待 24 小时，失败 5 分钟后重试。只有四份归档均可列目录且生成 SHA-256 清单后，才发布完整的 UTC 时间目录。启动期间可能会有一次等待迁移的失败。

```sh
docker compose logs --tail 20 backup
docker compose exec backup sh /backup.sh once
```

在 `backups/<UTC时间>/` 查看四个 dump 和 `SHA256SUMS`。在该目录可执行 `sha256sum -c SHA256SUMS`。四库按顺序导出，各自具有一致快照，跨库不保证同一时刻。重大升级前应暂停写入、确认后台同步完成后再手动备份。

**恢复演练**　在隔离 PostgreSQL 中准备四个同名业务角色，各自拥有一个空的恢复库。确认连接指向隔离实例后，从备份目录用对应账号恢复。以下为座位库示例，连接参数通过本机环境安全注入。

```sh
pg_restore --exit-on-error --no-owner --no-acl -U cf_seats -d verify_seats cf_seats.dump
```

对其余三库按相同方式恢复，核对迁移、账号、预约、教室和工单。切换实例前核查未完成的占用回执，避免恢复环境向用户重复发信。恢复不包含数据库角色密码、应用密钥或 TLS 材料，须单独保管。

快照和失败留下的 `.partial.*` 都可能含敏感数据。备份默认保存在同机目录，未自动加密、异地复制或清理。限制目录访问权限，安排加密异地副本、容量监控和定期恢复演练，确认留存政策后再清理历史备份。

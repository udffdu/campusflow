# CampusFlow 桌面插件

桌面端和网页使用同一套业务接口。桌面端使用 DSH 自己的模型，CampusFlow 网页负责配对和登录校验。配对后可直接在 DSH 确认操作。仅支持与桌面端在同一台电脑运行的本地开发版。

## 首次安装

Windows 上先启动一次 DSH Desktop，确认使用 `web` 配置。在 CampusFlow 仓库根目录打开 PowerShell。

```powershell
.\plugins\campusflow-dsh\install.ps1
```

脚本复制本地插件到 DSH 的 `profiles/web/campusflow-local`，再用自带 CLI 离线安装。安装后完全退出 DSH 桌面端并重新打开。已验证的桌面端版本为 0.1.30，内核版本为 0.2.2-rc.1。

## 每次使用

1. 按[本地演示手册](../../docs/process/agent-demo.md)启动 CampusFlow，在 [工作台](http://127.0.0.1:5173) 登录。
2. 在 DSH 新对话输入“请调用 campusflow 工具，text 传连接，显示工具返回的配对码”。
3. 网页右下角打开“智能助手 → 连接 DSH”，输入自己会话返回的 12 位配对码，点“授权连接”。配对码 2 分钟内有效。授权后查询内容会进入该 DSH 对话及其模型，只在可信设备和对话中授权。
4. 保持网页标签页打开，在原 DSH 对话输入“请调用 campusflow 查询我的预约”。也可输入“帮我预约明天上午十点到十一点的座位”，按提示选教室和座位。
5. 在 DSH 审批框核对操作详情。选择仅允许一次后，等待工具返回提交结果。拒绝会放弃本次操作。若没有弹出审批框，可在配对网页点击“确认执行”或“放弃”。
6. 结束时点击“断开 DSH”，或要求 DSH 调用工具并传入“断开”。断开后可继续用网页助手。刷新页面或更换对话后重新配对。

## 边界和排错

- 配对有效期 15 分钟，确认有效期 2 分钟。单次配对绑定一个 DSH 会话和一个已登录标签页。桌面插件只在内存中保存连接令牌。不要把账号密码、Cookie 或模型密钥发给 DSH。
- 等待确认时，输入“确认”可以重新打开审批框。文字本身不会提交。桌面与网页共享一次确认，任一端处理后另一端失效。若提示网页未响应，请将配对页面切到前台。
- 如断开后仍提示旧连接失效，重新发送“连接”。本地网关重启会清空所有配对。
- 只支持网页助手当前开放的业务，审批、派单和取消工单暂不支持。插件不会自动批准或代替用户点击确认。
- 卸载可运行 `& "$env:LOCALAPPDATA\ai.deepseek.dsh.desktop\node\dsh.cmd" plugin --profile web remove dsh-campusflow -w --offline --ignore-scripts`，然后重启桌面端。

## 验证

[隔离测试](../../scripts/check_desktop.py) 使用已有后端构建、临时 PostgreSQL、Chrome 和本机 DSH 内核。准备 JDK 21、Node 22.12+、PG_BIN、桌面端和 tmp/cf-ui-test 下的 playwright-core 后执行 `python -X utf8 scripts/check_desktop.py`。测试调用注册的工具，模拟 DSH 审批返回值，验证预约写入、拒绝、网页备用确认、重复提交保护和会话隔离。测试不调用付费模型，不覆盖桌面弹窗界面。

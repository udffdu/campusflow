# Vue 3 前端

完整运行见[快速启动](../../README.md#快速启动)，容器环境见[Compose 手册](../../infra/stack/README.md)。前端使用 Vue、TypeScript、Vite 和 Vue Router。在本目录运行 `npm ci`、`npm run dev` 可单独启动网页，需另有可用的后端。使用 `npm test` 测试，`npm run build` 检查类型并构建。

所有浏览器 API 经 [网关](gateway.mjs) 转发。每个新标签页使用独立的随机标识，刷新保留标识，实际会话由 HttpOnly Cookie 承载。点击顶栏“新账号窗口”可登录其他账号。[实时同步](src/live.ts) 在前台接收刷新事件，页面再按当前用户权限读取数据。单独预览的历史脚本可能只提供部分模块。

具备权限导航、加载/错误/空态、分页、版本冲突反馈和窄屏导航。后端执行最终授权。正式静态构建由 Nginx 同源代理 API，内部接口不经网页入口暴露。

M3重建验收记录见 [任务1B](../../docs/process/M3/m3-rebuild-task1b-validation.md)。只有D/入口负责人确认代理及独立CSRF并验证路由后才能设置 VITE_M3_INTEGRATION_APPROVED=true；当前不得仅打开开关。原D登录和CSRF保持不变。

重建任务1新增受权管理列表与详情，见 [验收记录](../../docs/process/M3/m3-rebuild-management-task1-validation.md)。任务1当时不含候选、派单和历史展示；当前候选进度见下方任务2说明。

重建任务2在受权待派单管理详情加入候选搜索/分页/选择，当前D适配默认503，不产生派单操作。见 [任务2验收](../../docs/process/M3/m3-rebuild-candidates-task2-validation.md)。

重建任务3已加入首次派单面板、冲突刷新和原请求重试。生产候选/资格仍待D接入，入口开关不启用；见 [任务3验收](../../docs/process/M3/m3-rebuild-dispatch-task3-validation.md)。

重建任务4在本人/管理详情共用WorkOrderHistory，显示真实操作ID、状态与上海时间，无编辑入口；历史随详情权限及加载/错误状态清除。36项前端测试和构建通过，真实入口仍未开放；见 [任务4验收](../../docs/process/M3/m3-rebuild-history-task4-validation.md)。

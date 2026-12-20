INSERT INTO permission_catalog VALUES
 ('maintenance.report','提交报修',false),('maintenance.read.own','查看本人报修',false),
 ('maintenance.accept','验收本人报修',false),('maintenance.read.scope','查看范围内工单',false),
 ('maintenance.dispatch','指派维修人员',false),('maintenance.repair','处理本人维修任务',false);
INSERT INTO roles(code,name) VALUES ('REPORTER','报修人'),('DISPATCHER','工单调度员'),('REPAIRER','维修人员');
INSERT INTO role_permissions VALUES
 ('REPORTER','spaces.read'),('REPORTER','maintenance.report'),('REPORTER','maintenance.read.own'),
 ('REPORTER','maintenance.accept'),('DISPATCHER','maintenance.read.scope'),
 ('DISPATCHER','maintenance.dispatch'),('REPAIRER','maintenance.repair');

# G1 最终收尾运维验收入口

范围：需求 v2 §8.6、技术 v2 §12.2–12.3、原 inventory O-OPS-02/03/04。以下只补充 G1 可控验收。没有修改原分母、跨组代码、CI 或调度配置。所有数据库命令只交主 Agent 在授权隔离栈执行；不要指向业务或演示库。

## OPS-02：源码、依赖、运行版本分别核验

1. 从仓库根执行 `python3 services/reservation/modules/g1/ops/source-version.py > /tmp/g1-source-version.json`。记录 HEAD、G1 文件 SHA-256 和组合指纹；未提交内容也进入指纹。它只标识本地输入，不能冒充镜像摘要或已部署版本。结束全部修改后重新运行并归档。
2. 在隔离数据库执行以下只读探针，必须返回 `G1_DATABASE_READABLE`、`read_only=on`；缺表、账号拒绝、数据库不可达、目标名不符均非通过。只读计数可含业务数量，因此输出仍按受控运维证据保管。

```bash
docker exec -i "$POSTGRES_CONTAINER" psql -X -qAt -U app_m1 \
  -d "$ISOLATED_DATABASE" -v target_db="$ISOLATED_DATABASE" \
  < services/reservation/modules/g1/ops/db-read-probe.sql
```

探针由应用账号直接读 G1 三张表，只证明此连接可访问真实数据库，不能证明运行中的 reservation 连接指向同一库。对不存在的目标库、错误 target_db 重跑，必须非零。不要用超级用户结果替代应用账号权限验证。

3. `runtime-read-probe.py` 只调用现有 G6 GET `/api/m3/admin/runtime`。准备真实审核后的 manifest JSON，根键 `components`，四项 name 为 web/reservation/approval/maintenance，每项含 commit/tag/imageDigest，服务还含按运行接口顺序列出的 migrationVersions。不要从本次待核验响应自动生成 expected。从安全会话环境提供有 `runtime:read` 权限的 `G1_OPS_COOKIE`，不放命令行、不归档 cookie。

```bash
python3 services/reservation/modules/g1/ops/runtime-read-probe.py \
  --base http://127.0.0.1:18080 --expected /tmp/reviewed-manifest.json
```

退出 0 只表示返回版本与独立清单一致；HTTP 错误、未知组件、缺凭据或版本不符退出 2。URL 拒绝嵌入凭据和重定向，HTTP 限回环。分别使用无权限会话、将 expected 的 reservation commit 改成不匹配值，均必须非零。实际地址按隔离栈端口替换。

4. DB 故障敏感性由主 Agent 在隔离栈停止该栈 PostgreSQL 后调用运行页，预期对应组件 `available=false`，随后恢复并确认实际依赖正常。记录恢复时间与前后响应；本脚本不操作容器状态。reservation 当前缺 `/internal/health/ready`，因此正常状态也可能未知，不能宣称完成故障敏感性验证。G6 自身聚合接口不等于三服务探针全部就绪。

## OPS-03：可执行的 G1 合成备份恢复

```bash
G1_OPS_ISOLATED=YES POSTGRES_CONTAINER="$POSTGRES_CONTAINER" \
  bash services/reservation/modules/g1/ops/test-backup-restore.sh
```

要求容器 PostgreSQL 客户端、既有 migrate_m1/app_m1 角色、主机 openssl 支持 pbkdf2。脚本新建两个随机数据库；createdb 失败即停止，不复用旧库。只加载 G1 迁移和已存在的 synthetic.sql。pg_dump 经临时随机密钥加密后还原到另一新库，逐表比较 14 张表的数量及全部行指纹，覆盖预约/操作/幂等/历史/outbox/inbox。任何差异或命令失败均非零。退出仅清理本次成功创建的两个库及临时备份与密钥。脚本不建立 G4 占用，也不读写 G4 表；跨组占用一致性仍需联合用例。加密仅用于合成演练，不能作为生产备份密钥管理或完整性保障方案。

真实八天和定时验收必须由 G6 提供：运行环境的实际 cron/systemd/调度器导出、启用状态与服务身份、连续八个北京时间自然日每天成功备份的任务记录、受控备份目录和清理日志（仅留七天）、昨日备份隔离恢复记录及三服务业务对账。每条应关联时间、批次、加密对象摘要、访问控制和失败告警。调度模板、压缩八次执行、修改 mtime 均不能替代八天证据。本轮未安装定时任务，未验证全平台备份。

## OPS-04：已有 G1 清理回归与外部撤销恢复能力

执行既有 `bash services/reservation/modules/g1/ops/test-retention.sh`，该旧脚本固定使用 `g1finish-postgres-1`，只新建随机临时库。保留 R01–R15 原始输出，证明到期前拒绝、角色/目标/回执拒绝、异常回滚、到期清空与重跑、到期恢复预检拒绝。SQL 和原测试不改动。若容器名不同，记录环境阻断，不将其换绑到业务容器。

G1 采用删除全部身份明细、仅输出批次总数，并不保留可逆个人映射。这不是全平台匿名化完成证明。仍须 G6 与各 owner 提供外部备份/密钥真实撤销、会话/通知地址/日志清理、最新外部清理目录和防旧备份恢复的控制器证据。回执摘要只是输入，不证明实际销毁。普通用户不能清理、全系统门禁与排空、到期边界、外部目录有效性均需联合验收，不用 synthetic receipt 冒充授权。

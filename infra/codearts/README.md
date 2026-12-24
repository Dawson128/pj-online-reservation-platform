# CodeArts 测试环境构建与部署

本目录由 G6 维护，对应技术文档 §10.2 的 ENG-07、ENG-08、ENG-12 和 §12.1 的初始测试发布增量。目标为单台 Ubuntu 22.04：web、reservation（G1/G4）、approval（G2/G5）、maintenance（G3/G6）同批发布，PostgreSQL 与 Mailpit 仅在容器网络内使用。

当前环境：CodeArts **新加坡 ap-southeast-3**，测试服务器 **广州 cn-south-1**，入口 **https://139.9.101.3**。跨区域 SSH、制品传输和公网 HTTPS 均已实际验证；广州主机不能直连 Docker Hub，因此运行镜像在新加坡 CI 构建后随制品传入。

## 一次变更如何上线

1. 成员从最新 main 建立自己的 `gN/<task>` 分支，通过 PR 修改业务与测试。
2. GitHub `Bootstrap CI` 必须全部成功。新增的 `deployment-validation` 检查归档、真实 Linux 锁、凭据保留、网络隔离、镜像版本和 GitHub 发布门禁，汇总到原有 `bootstrap-required`。
3. 经有效评审，通过普通 PR 合并。main push 的 GitHub webhook 触发 CodeArts `pj-main-ci`；不要另点一次手动执行来冒充自动触发。
4. CodeArts Maven 步骤执行单元/构建验证，Npm 步骤等待**同一源码 SHA** 的 GitHub Actions `bootstrap-required` 真正成功，再执行前端检查、测试和构建。检查缺失、跳过、失败、取消、网络错误或超时均不能放行。
5. CI 仅将已测试 JAR 和前端 dist 放入固定基础镜像，不在部署机重新编译源码。六个运行镜像（含 PostgreSQL/Mailpit）保存为 `runtime-images.tar`，所有制品文件覆盖 SHA256 清单。
6. CodeArts Deploy 插件调用 `pj-test-guangzhou-deploy`，**关联当前流水线的 `Build构建`**。下载后执行 `/opt/pj/bin/deploy.sh /opt/pj/incoming/codearts/pj-build.tar.gz`。
7. 主机部署入口持有同一把 `flock`，复制制品为本次私有快照，验证归档后执行**该制品内的 `infra/codearts/deploy/release.sh`**。后续脚本修改会随对应提交发布，不依赖一份长期遗留的服务器脚本。
8. 记录六个镜像 ID、源码 SHA、制品摘要和三 schema 的实际迁移版本；备份已有数据库，关闭旧公网网关，同批启动服务，通过健康和 HTTPS 门禁后原子更新 `/opt/pj/current`。

GitHub 的实际主干保护、团队人工评审和生产审批不能用这些文件代替。本轮 leader 明确委托 AI 修复、复核和合并，真实记录中应写为 AI 复核，不冒充独立人工评审。

SHA256 清单验证完整性，不等于构建签名；部署信任已授权的 CodeArts 构建、制品和 SSH 边界。主机入口支持额外的 `PJ_EXPECTED_COMMIT` / `PJ_EXPECTED_SHA256` 校验；如由流水线传入，应来自受信任的关联构建元数据，不能从待校验归档自行读取后当成独立证明。

## CodeArts 控制台设置

| 项目 | 当前配置 |
|---|---|
| CodeArts 项目 | 过程管理，`c396f34c377541868ac2f3023e66f4a1` |
| 流水线 | `pj-main-ci`，`d0dfcbae02784c16abee18f66fda9969` |
| 构建 | `pj-main-build`，`3be0a7e5215c4d3d8ad19b474386aa12` |
| 部署应用 | `pj-test-guangzhou-deploy`，`9575830c8aa844268d14160b5c66202d` |
| 主机集群 / 环境 | `pj-test-guangzhou` / `test-guangzhou` |
| 目标主机 | `pj-test-guangzhou-01`，`139.9.101.3:22` |
| 源码下载 | 使用流水线传入的仓库与版本，不另取不确定的最新分支 |
| 触发 | main 的 push；测试部署无需额外人工点击 |
| 并发 | 同一流水线排队执行，不取消正在迁移/部署的任务；服务器另有部署锁 |

构建步骤按以下顺序保存。已废弃的提前上传步骤保持禁用：

| 顺序 | 构建工具 | 命令或参数 |
|---|---|---|
| 1 | Maven 3.9.x / JDK 21 | `bash infra/codearts/ci/backend.sh` |
| 2 | Npm / Node 24 | `bash infra/codearts/ci/frontend.sh` |
| 3 | 执行 Docker 命令 / **docker20.10** | 将 [docker-commands.txt](ci/docker-commands.txt) 每行的子命令与参数配置为一行 |
| 4 | 执行 Shell | `bash infra/codearts/ci/finalize-bundle.sh` |
| 5 | 上传软件包到软件发布库 | `codearts-artifacts/pj-build.tar.gz` |

默认执行机不支持界面中的 docker29.10 选项，选择它会导致保存失败；主机安装 Docker 29 不受这一构建工具限制影响。当前套餐的构建超时上限为 **30 分钟**（控制台已实际拒绝 60 分钟），因此前端脚本默认最多等待 GitHub 门禁 **20 分钟**，为 Maven、前端与镜像构建预留时间。若总时长仍超过套餐上限，本次构建失败并阻断部署；应检查慢任务或调整套餐后重试，不能跳过门禁。其他套餐调整等待时间时也必须给后续构建留出预算。GitHub 公开仓库门禁不在 CodeArts 保存长期 GitHub token；API 临时限流按界内重试，最终失败关闭。

Deploy 的“选择部署来源”使用上述构建任务，下载目录 `/opt/pj/incoming/codearts`。**单独手动运行部署应用时必须选明确的构建版本**；默认 Latest 不等于固定版本。自动流水线依靠 Deploy 插件的“关联构建任务”传入本次版本，验收须回读实际构建版本与部署源码。

## 新主机接入与已部署主机升级

先由管理员确认主机、SSH 指纹、受控凭据、80/443 入站与 CodeArts 主机连通性；不要关闭 SSH/TLS 验证或把私钥上传仓库。以下命令在经过核验的目标 Ubuntu 主机执行：

```bash
bash infra/codearts/host/install-docker.sh
bash infra/codearts/host/install-certbot.sh
python3 infra/codearts/host/configure-ssh-keepalive.py --apply
bash infra/codearts/host/preflight.sh
# 仅首次签发需要管理员先阅读并同意 ACME 服务协议。
PJ_ACCEPT_ACME_TOS=yes bash infra/codearts/host/issue-https-certificate.sh
bash infra/codearts/deploy/install-tools.sh
```

已有目标只需在评审后升级最后一项受信任入口，保留旧入口备份，不重装 Docker、不重置数据库或密钥。`PJ_DEPLOY_ROOT` 默认为 `/opt/pj`，`PJ_PUBLIC_IP` 默认为本测试主机 IP；另建环境必须一致配置全部步骤并使用独立数据库卷、密钥与项目名。本目录的固定 `pj-test` 项目名和卷名专用于这台测试主机，不能把环境变量变化当成完整多环境隔离方案。

已有主机的 SSH 保活也需单独检查：`python3 infra/codearts/host/configure-ssh-keepalive.py --check`。修复时由已授权的管理员执行 `--apply`，设置 `ClientAliveInterval=60`、`ClientAliveCountMax=3`；安装器先验证候选配置，再原子写入专用 include，比较其余全部有效配置并 reload SSH。语法、配置优先级、非保活选项变化或 reload 失败时恢复原 include；重复执行不重复 reload。仅输出保活参数，不输出登录密钥或完整配置。安装后应重新建立一条严格主机校验的 SSH 连接验证，既有连接继续保留。

本测试主机的固定公网带宽为 2 Mbit/s，约 468 MB 的完整镜像制品下载可能超过半小时。长下载期间业务进程本身没有 SSH 输出，需要加密通道保活来保持控制连接；参数语义见 [OpenSSH 官方手册](https://man.openbsd.org/sshd_config#ClientAliveInterval)。下载完成但任务没有继续时，先保存全量日志并核对临时文件大小、构建摘要、当前版本与发布标记，不能只凭进度提示判断下载是否完成，也不能直接跳过下载或制品校验。[自动发布修复记录](../../docs/verification/G6-CODEARTS-AUTO-DEPLOY.md) 分开记录故障证据、修复和实际 main push 验证结果。

`deploy.sh` 与 `verify-bundle.py` 是安装到 `/opt/pj/bin` 的受信任入口；入口升级需显式评审和安装。具体发布逻辑与其他工具从校验后的制品目录执行，版本可追溯。初次部署自动生成独立随机密钥；`runtime.env` 已存在时保持原值，权限不安全或凭据处于不完整恢复状态时拒绝覆盖。

## 凭据、登录与数据

- 初始账号 `admin`，密码仅在目标机 `/opt/pj/shared/initial-admin.txt`。leader 可通过已验证 SSH 在自己的终端查看，使用 HTTPS 登录后修改密码；不要将密码或终端输出发到聊天或 PR。
- 运行配置 `/opt/pj/shared/runtime.env`、展开的 `compose.json`、数据库备份与初始密码均为目标私有数据，目录 0700、文件 0600，不进入 Git、镜像或构建制品。
- 首次部署校验登录、Secure/HttpOnly Cookie、会话、缺失 CSRF 拒绝及退出。后续发布不继续依赖 leader 的初始密码：校验全部容器、TLS、前端、内部路由封锁、匿名会话拒绝及迁移。若需每次发布做线上登录测试，由管理员创建单独的最小权限探测账号，并在主机私有配置中设置 `PJ_SMOKE_ACCOUNT` 和 `PJ_SMOKE_PASSWORD`，缺少配对密码会阻断部署。
- 数据库卷固定 `pj-test-campus-db`；所有运行镜像按实际 image ID 固定，`pull_policy=never`。只对外发布 web 的 80/443；数据库、后端、管理端点、SMTP 捕获收件箱不发布公网端口。
- 已有版本时，迁移前生成 `pg_dump -Fc` 备份并验证目录可读，保存在 `/opt/pj/backups`。此验证不等于已证明可恢复全部业务数据。
- IP 证书有效期短；已配置每天两次续期检查及 Nginx 重载。使用 `certbot renew --dry-run --run-deploy-hooks` 演练，不能将测试证书替换可信证书。

## 发布失败与恢复边界

部署锁覆盖校验、镜像加载、备份、迁移/替换、冒烟和结果切换。并发发布等待；错误归档、镜像版本不匹配或未知拓扑在替换前失败，保留当前服务。

进入替换阶段先保留 `/opt/pj/shared/deployment-in-progress` 标记。失败或可捕获中断会停止 web 与三个应用进程，保留数据库与标记，不把失败版本标记为 current。若进程被硬终止，下一次发布也会因标记阻断；维护者须先确认迁移进程已退出、数据和 schema 兼容性，再保留审查记录并将标记移到归档路径，不能直接删除它反复重试。

`/opt/pj/previous` 只保存上一成功版本的位置，**不代表可以无条件回退**。先核对 schema 向后兼容、旧镜像仍存在和已接受业务增量；没有兼容性结论时保持维护并前向修复。不得执行 `docker compose down -v`，不得自动把旧备份覆盖已经接收新写入的数据库。

本增量不实现完整 T-DEPLOY/生产发布：全系统业务写门禁与 worker 排空、每日加密备份与 7 天保留、隔离业务恢复演练、跨版本应用回退、真实 SMTP、生产人工审批及全量线上业务验收仍须独立完成。制品快照和失败目录暂不自动删除，维护者须监测磁盘，按已审查的保留策略清理；空间不足时发布会阻断。

## 验证与证据

```bash
node --test infra/codearts/tests/*.test.mjs
python3 -m unittest discover -s infra/codearts/tests -v
find infra/codearts -type f -name '*.sh' -print0 | xargs -0 -r -n 1 bash -n
```

Linux 锁和权限测试必须在 Linux 执行；Windows 的跳过结果不能代替此验收。GitHub PR 检查会运行全部测试，以及原有 web/backend、真实 PostgreSQL、身份、浏览器、Compose 检查。[基线与验收记录](../../docs/verification/G6-CODEARTS-CICD.md) 区分历史成功与本次真实 main 触发证据；不能用手动运行冒充 webhook 自动发布。

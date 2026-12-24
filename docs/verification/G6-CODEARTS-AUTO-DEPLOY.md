# G6：CodeArts 长下载后自动部署未推进

2026-12-24，任务分支 `g6/codearts-auto-deploy`，基线 `01b4fcc8214db9d92a886b3a30ffed6245184d4f`。Leader 明确授权修复 CI/CD，并通过真实 main 合并验证后续自动发布。本次使用授权 AI 复核，不能冒充组员人工会签。

## 已证实的故障事实

- GitHub main run 51508737226 全部十项检查成功。CodeArts 流水线 #7 由同一 main push 自动触发，Build 成功。
- Deploy #5（task 8833d79abf4040a0b03da1a29459903a）在 12:41:03 进入“选择部署来源”的 Downloading，完整日志后续没有阶段结果，直到13:35:35由用户停止。Python3.8弃用提示不是该任务失败原因。
- 同一构建20261224.1的包大小467760108字节，服务器文件13:19:30写入完成，SHA256与CodeArts构建元数据均为`7ee54d1b74416df6b07e9d5b1ca3468c857f2de07da1d5f9d1b09cfac7b867ce`。归档源码提交也与main一致。
- 下载完成后仍未进入正式 incoming 路径，没有新发布目录或未完成发布标记。使用同一制品和现有部署入口的授权手动恢复于13:38成功，六容器、迁移、真实前端资源和可信HTTPS均通过。因此归档、业务启动或迁移失败不能解释这次“尚未调用发布入口”的停留。
- ECS固定公网带宽2 Mbit/s；13:50回读有效SSH配置为ClientAliveInterval=0、ClientAliveCountMax=3，即未发送应用层保活。长下载无SSH业务输出时，连接存在空闲失效风险。

上述日志没有提供具体网络断线异常，不能仅凭配置就断言它是唯一根因。保活是已确认的主机配置缺项；是否解决原故障以新的真实自动发布结果为准。

## 修复与验证方法

`infra/codearts/host/configure-ssh-keepalive.py` 默认只读检查，`--apply`只设置专用include中的60秒/3次加密保活。先使用真实sshd校验候选，写入后再次验证有效值及其余全部配置不变；失败恢复原include，成功reload，保留旧SSH连接。主机preflight加入该检查。

Linux回归使用临时主机密钥和真实`sshd -t/-T`，覆盖只读失败、真实解析、认证配置保持、重复执行、异常权限/符号链接、未生效include、reload失败回退和无关参数变化阻断；不启动额外SSH监听端口。GitHub的deployment-validation安装缺少的OpenSSH测试依赖，缺依赖时失败，不以跳过计通过。

## 实际结果

本分支已执行：13项Node部署工具测试、根目录静态检查；Ubuntu22.04上31项Python部署/OpenSSH回归全部成功，无跳过，全部shell语法检查通过。主机安装器已实际从0秒改为60秒/3次，完整有效配置比较只允许这两个保活参数变化；SSH reload成功，已有连接继续返回结果；再次执行只读检查和安装均显示无需变更。

新的严格主机校验SSH连接已建立，80秒静默探针的结果随本次PR上线记录保留。后续自动发布验收不能用该短探针替代长下载场景。

当前代码提交不包含其自身合并SHA或预写的上线结论；最终head CI、真实main Push流水线、部署版本与服务器复验结果记录在同一修复PR的评审/上线评论及实际deployment.json中。不能把手动重试或之前的手动恢复记为自动发布成功。

验收需串起：修复PR的最终head检查 → 正常合并 → main的精确commit检查 → CodeArts Push触发 → 关联构建版本 → Deploy成功 → 服务器current与四应用镜像revision一致 → 实际迁移和HTTPS检查。原#7停止/手动恢复的历史保持独立。

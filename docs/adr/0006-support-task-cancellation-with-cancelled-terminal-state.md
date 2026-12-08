# 生成任务支持运行中中断并引入独立 cancelled 终态

新任务仍支持独立的取消终态。取消后保留代码和等待写入方退出的规则见 [ADR 0011](0011-use-one-application-workspace-with-local-git.md)。

用户需要能在 Agent 执行期间随时停止生成，而不是等一轮长任务跑完。我们在任务状态机中新增独立终态 `cancelled`（已取消），与系统异常导致的 `failed` 区分；仅 `RUNNING` 阶段允许中断，进入 `COMMITTING`（目录切换与提交）后禁止中断，以维持 [ADR 0003](0003-decouple-task-submission-and-stream-replay.md) 与 [ADR 0004](0004-python-isolated-workspace-and-build-repair-loop.md) 的原子交付一致性。

Java 在 `delivery:{appId}` 锁内先把取消意图写入 `generation_task.cancel_requested_at`，再通知 Python；内存运行句柄只用于加速中断，不作为事实来源。生成工作线程在交付前用同一把锁复查该字段，由锁决定取消或交付的胜负。重启后，已登记取消的 `RUNNING` 任务进入取消收尾，不按普通中断失败处理。

Python 中止模型流并停止对应任务的 Docker 构建容器。Java 提交包含中断前过程与「已停止生成」的历史，写入 `CANCELLED` 状态后广播事件。Java 在 Python 确认执行退出且容器已清理后丢弃临时目录，上一版正式预览继续可用。历史分页保留该轮，Agent 记忆排除该轮用户与 AI 消息。多标签页收到同一个 `cancelled` 事件，重启恢复复用已存的结果和事件载荷。

## 上线与回退

先停写并排空在途任务。Python 数据库应用 `05_python_process_and_attachments.sql`。Java 数据库先应用 `06_java_image_attachments.sql`，再应用 `05_java_task_cancel.sql`。依次发布 Python、Java 和前端，确认 Java 能为纯文本和带图任务授权后恢复写入。

紧急停用时先收回前端入口，并在网关限制取消和图片写入。保留读取和解释既有 `CANCELLED`、过程记录和附件的能力。若回退服务代码，先停写排空，依次发布兼容的前端、Java 和 Python。兼容版本保留预览来源隔离、原图鉴权、执行授权、取消历史过滤和版本化缓存回退。Java 和 Python 在过渡期继续接受新增的可选 DTO 字段。

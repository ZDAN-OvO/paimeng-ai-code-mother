# Paimeng AI Code Mother

## 启动和停止本地项目

在仓库根目录执行。Windows 使用 Git Bash。启动成功后，打开 [项目首页](http://localhost:5173/)。

~~~bash
bash scripts/paimeng start
bash scripts/paimeng status
~~~

首次运行需要 JDK 21、Node.js 22.12 或更高版本，以及项目的本地配置和数据库。先运行 `bash scripts/paimeng doctor` 检查本机条件。CLI 会按需打包 Java 并安装前端依赖。

- Windows 需要开启 Docker Desktop 的 Linux 容器引擎。CLI 在 Windows 上运行 Vite，通过 Docker Compose 运行 Java 后端和 Python Agent。准备 `paimeng-backend/src/main/resources/application-local.yml` 和 `paimeng-agent-service/.env`。Python 环境随 Agent 镜像构建；首次启动还会构建带 Chromium 的 Java 本地镜像。
- Linux 使用 `uv` 在本机准备 Python 3.13 环境，并需要 Docker 来构建生成的 Vue 应用。

如果本机的 PostgreSQL 或 Redis 尚未监听，CLI 会尝试通过 Docker Compose 启动缺少的服务。通过 `PAIMENG_MIDDLEWARE_COMPOSE` 可以指定编排文件。默认优先查找用户目录下的 `windocker_middleware/compose.yml` 或 `compose.yaml`，之后使用仓库内的 `sql/pg/compose.dev.yml`。新建 PostgreSQL 容器后，还需准备项目数据库和表。

~~~bash
bash scripts/paimeng restart backend
bash scripts/paimeng logs agent -n 50
bash scripts/paimeng stop
~~~

`start`、`stop`、`restart` 和 `status` 默认作用于前端、Java 后端和 Python Agent。传入 `frontend`、`backend` 或 `agent` 可指定服务。`stop` 会等待项目端口释放，共享数据库、缓存等容器继续运行。

每个应用在 `tmp/code_output/<生成类型>_<应用 ID>/` 保存源码和本地 Git 历史。后续对话直接续改该目录。可以在对话中要求 Agent 查看版本、收存改动或恢复旧版。停止生成后，已提交的版本与未提交的文件都保留。

Vue 的预览产物位于应用目录的 `dist/`。预览可能显示未提交改动。公开部署需要任务和写入均已结束、当前版本通过验证且源码没有未提交改动。发布产物在 `tmp/code_deploy/<部署标识>/`，公开地址为 `http://127.0.0.1/<部署标识>/`。Java 容器的封面截图使用 `host.docker.internal`。

升级旧库时按停写步骤执行 `sql/pg/11_java_agent_local_git.sql`。旧应用仍可预览。需要重新部署时，先在对话中让 Agent 初始化本地仓库并验证版本。[升级与恢复步骤](DESIGN.md#切换到单工作目录)

如果端口已被占用，先确认监听进程的归属。CLI 会保留它无法确认归属的进程。运行 `bash scripts/paimeng help` 查看命令和选项。

在支持仓库技能的助手里，也可以用 `$zpaimeng` 控制项目启停。 [zpaimeng 技能](.agents/skills/zpaimeng/SKILL.md)

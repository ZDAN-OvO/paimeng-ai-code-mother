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

Windows 本地生成完成后，从 `tmp/code_output/<生成类型>_<应用 ID>/` 查看源码。Vue 的预览产物在该目录的 `dist/` 下。发布文件写入 `tmp/code_deploy/<部署标识>/`。Agent 通过本机 Docker 接口构建 Vue，构建容器挂载本轮任务在 `tmp/code_staging/` 下的目录。发布地址仍使用浏览器可访问的 `http://127.0.0.1/<部署标识>/`；Java 容器内的封面截图改走 `host.docker.internal`。

如果端口已被占用，先确认监听进程的归属。CLI 会保留它无法确认归属的进程。运行 `bash scripts/paimeng help` 查看命令和选项。

在支持仓库技能的助手里，也可以用 `$zpaimeng` 控制项目启停。 [zpaimeng 技能](.agents/skills/zpaimeng/SKILL.md)

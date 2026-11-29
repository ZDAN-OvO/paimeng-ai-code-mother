# 联网生成、图片附件与任务停止验证

验证环境使用 Windows Git Bash、JDK 21、Chrome、隔离的 PostgreSQL 17 和 Redis 7.2，以及真实 Docker、模型网关和 COS。所有上传均使用同一张 120 × 120 合成 PNG。

## 浏览器与外部服务

| 场景 | 实测结果 | 证据 |
| --- | --- | --- |
| 图文建站与历史回显 | 模型识别出绿、红、黄的色带顺序。网页在交付完成后直接显示原图。刷新后，工具步骤与最终摘要一致。 | [生成完成](gallery-live.png) · [刷新恢复](gallery-reloaded.png) |
| 原图权限与公开副本 | 所有者获取原图返回 200，匿名返回 401，其他账号返回 404。带有效会话访问预览主机的原图接口仍返回 404。公开副本在无痕窗口加载成功，字节与合成原图一致。 | [无痕预览](gallery-anonymous.png) |
| 多轮图片回签 | 联调把签名有效期设为 12 秒。一次超过 20 秒的图文任务获取 4 次签名，随后成功交付。 | [带图任务](gallery-live.png) |
| 纯图创建与停止 | 前端使用相对 `/api` 代理。只上传图片即可建站，两个标签页都显示「已停止生成」。刷新后历史图片仍能解码。 | [发起停止的标签页](cancel-origin.png) · [另一个标签页](cancel-second-tab.png) |
| 可视化编辑 | 预览在独立主机加载，编辑模式下选中 iframe 内的标题，工作区收到元素和选择器。 | [点选标题](visual-editor.png) |
| 搜索与配图 | SearXNG 启用时返回 JSON，停用时工具返回降级提示。实际生成的 HTML 页面加载并解码了 6 张 Pexels CDN 图片。 | [外部工具测试](../../../paimeng-agent-service/tests/integration/test_searxng_real.py) |
| 三种生成模式 | 单文件 HTML、多文件静态页与 Vue 项目均从模型工具调用产生入口文件。多文件复验生成了 `index.html`、`style.css` 和 `main.js`。Vue 另用真实 Vite 拆包样例验证了懒加载页面的图片发布清单。 | [工具循环测试](../../../paimeng-agent-service/tests/test_generation.py) · [发布清单测试](../../../paimeng-backend/src/test/java/com/zdan/paimengaicodemother/task/PublishedImageManifestTest.java) |

交付测试用真实 PostgreSQL 独占锁阻挡预览和 ZIP 下载，两条路由都返回 HTTP 409。锁解除后返回 200。订阅器和刷新接口也覆盖了 PostgreSQL 已写成功、Redis 终态还在等待的窗口。

## 自动化结果

| 目录 | 命令 | 结果 |
| --- | --- | --- |
| `paimeng-backend` | `./mvnw -B -ntp verify` | 99 通过，0 失败，0 跳过 |
| `paimeng-agent-service` | `uv run --locked pytest -q -rs --ignore=tests/integration/test_searxng_real.py` | 175 通过，0 跳过 |
| `paimeng-agent-service` | `uv run --locked pytest -q tests/integration/test_searxng_real.py -k running_service`，停用后改用 `-k stopped_service` | 两次各 1 项通过 |
| `paimeng-frontend` | `npm ci && node --test tests/*.test.mjs && npm run build` | 24 通过，类型检查和生产构建通过 |
| 两个数据库 | 按部署顺序在空库应用建表和迁移 SQL，再按相同顺序执行一遍 | 两轮均成功 |

Java 套件使用真实 PostgreSQL 和 Redis 验证交付竞态、跨实例取消以及断点恢复。Python 套件验证了构建中断、Python 进程重启后的容器清理，以及 Redis 重建失败后取消轮次仍被模型上下文排除。

取证后按本轮上传返回的 ID 核对 COS 对象内容，删除并确认 10 个合成测试对象已不存在。

生产网关与兼容回退镜像未演练。发布顺序及回退兼容要求见 [取消 ADR](../../adr/0006-support-task-cancellation-with-cancelled-terminal-state.md)，预览、COS 和外部工具的配置见 [附件 ADR](../../adr/0007-user-image-attachments-on-cos-and-soft-degrading-external-tools.md)。

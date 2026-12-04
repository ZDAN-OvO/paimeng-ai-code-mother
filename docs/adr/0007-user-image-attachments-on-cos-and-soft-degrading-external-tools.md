# 用户图片私有原图、逐轮回签与交付后公开素材，外部工具统一软降级

用户通过剪贴板粘贴或输入框左侧「+」上传的图片（单条最多 20 张、单张上限 5MB）既需要给多模态模型看图，也可能按用户指令嵌入公开网页。为兼顾原图隐私和网页长期可用，图片采用双桶存储：新增私有读写桶保存 `chat-attachments/` 原图，现有公读、私有写桶继续保存封面截图，并承接实际交付到 `public-assets/` 的网页素材。现有桶不整体改私有，避免已有封面失效。

用户选图后经 Java 校验文件头、尺寸和总像素再上传私有桶，服务端登记图片 ID、上传者、应用归属和对象键，不保存原图匿名 URL。上传与历史返回稳定的 `/api/app/chat/images/{id}/content`；Java 校验登录和归属后流式代理私有对象并设置 `Cache-Control: private, no-store`，因此刷新历史不依赖签名或重定向。应用创建或任务提交通过条件更新与同一事务原子绑定图片，避免同一图片并发进入多个应用或失败后遗留错误归属。

Python 每次调用 Responses（包括工具循环后续请求）前，通过 Java 内部接口获取当轮短期签名并更新 `input_image`。内部签名和素材预留请求携带当前执行令牌，Java 同时校验内部 API 令牌、`RUNNING` 任务、任务用户和 Redis 执行租约；终态、取消或过期执行者不能继续取得签名。签名和执行令牌只存在于运行期，不进入任务记录、历史、Redis、过程日志或网页源码。模型输出、JSON 解码后的工具实际参数、结构化事件、构建日志和 Java 候选产物都要拦截签名与私有地址，防止模型主动复述或编码绕过 DTO 和提示词。

Agent 通过 `publishImage(imageId)` 为网页预留固定公开 URL。Java 从交付目录提取 HTML、CSS 和 Vue 构建输出中可识别的图片引用，按任务保存素材清单。普通字符串、注释、source map、未打包源码和旧任务预留均不计入。Java 切换正式目录后复制清单中的素材，标记 `published_at`，再提交历史和终态。复制失败时，任务保持 `COMMITTING`，恢复时沿用清单。静态预览和 ZIP 下载在交付期间返回 HTTP 409，部署沿用独占锁和交付状态检查。已公开且仍被网页引用的素材需要保持可读。两个图片前缀都禁止整前缀自动过期，孤立对象后续按引用定向清理。

预览 iframe 和新窗口使用独立于 API 的静态 Host。Java 和生产网关只允许该 Host 访问静态路由，其余 Host 及旧 Vite 代理拒绝静态路由。API CORS 允许受信前端携带 Cookie，Cookie 仅作用于 API 主机。这样生成网页不能借所有者登录态读取历史或原图；现有可视化编辑已经使用带来源与连接校验的 `postMessage`，继续复用而不重写协议。

首页首轮图片只保存在服务端 `app.init_image_ids`，由已鉴权的 `init:{appId}` 任务自动补入；公开 `AppVO` 与应用列表不返回原图元数据。后续 Agent 记忆仅保留图片 ID 和稳定后端地址的文本引用，不重复传图。Pexels 素材不受双桶链路影响，仍直接引用官方 CDN。

Agent 的外部信息获取拆分为三项只读工具，对三种生成模式统一开放：联网搜索采用自建 SearXNG 容器（并入本地开发编排且仅监听本机，开启 JSON 接口）；网页正文抓取采用轻量 HTTP 与 HTML 正文提取，不引入无头浏览器。每一跳在请求前完成异步 DNS 与公网地址校验，固定 IP 连接、禁用环境代理并共用总时限，防止 SSRF 与 DNS 重绑定；正文截断并标记为不可信参考数据。三类外部工具在未配置、服务未启动、超时、限流或页面不可抓取时统一软降级并在过程记录中提示，不阻塞主网页生成。

## 部署配置

| 服务 | 配置 | 用途 |
| --- | --- | --- |
| Python | `SEARXNG_BASE_URL` | 默认使用 `http://127.0.0.1:8080`。留空可关闭联网搜索。 |
| Python | `PEXELS_API_KEY` | 使用已有 Pexels Key。留空可关闭图库搜索。 |
| Python | `JAVA_BACKEND_BASE_URL` | 指向 Python 可访问的 Java API，包含 `/api`。Java 和 Python 使用同一内部 API 令牌。 |
| Java、Python | `COS_PRIVATE_CLIENT_BUCKET` | 同一私有桶名称。Java 上传、回签和复制，Python 识别并屏蔽私有地址。 |
| Java | `COS_IMAGE_SIGN_EXPIRE_SECONDS` | 每次签发的有效期，默认 900 秒。 |
| Java | `PAIMENG_PREVIEW_HOSTS`、`PAIMENG_FRONTEND_ORIGINS` | 预览主机和受信前端来源。预览主机中的非默认端口也要写入配置。 |
| 前端 | `VITE_API_BASE_URL`、`VITE_STATIC_BASE_URL` | 业务 API 地址和独立预览地址。在本地使用 `/api` 代理时，可把相对地址写入前端的 `.env.local`，避免 Git Bash 转成 Windows 路径。 |

# 配置版本化源码

先在隔离环境完成两节点、备份恢复和停写验证。生产需要单独验证目标卷、专用私有 COS、发布代理和最小权限。业务批准首包与后续备份滞后、删除后保留期，再为新应用开启功能。

## 配置服务

- Java 节点共用 `paimeng.workspace.source-root-dir`。目标卷需要支持稳定文件锁、同卷原子移动和目录同步。Git 可执行文件由 Java 运行账户读取。只有 Java 持有源码卷读写权限。
- 两个 Java 节点和固定的 Python 构建工作端共用 `PAIMENG_SOURCE_BUILD_ROOT`。Java 和 Python 使用可读写输出的共享组，Python 只读输入。固定 Python 构建工作端和 Docker daemon，切换工作端之前确认对应容器已退出。
- 为 npm 代理创建内部网络，给代理单独接入出口网络。IPv6 保持关闭。固定镜像摘要先拉到目标 daemon。版本化构建固定使用该镜像，依赖下载只走代理，生命周期脚本和正式构建在断网容器中运行。替换 `npm-build` 和 `npm-proxy` 为实际名称。

    ```sh
    docker network create --internal --opt com.docker.network.bridge.gateway_mode_ipv4=isolated npm-build
    ```

    代理配置位于 `paimeng-agent-service/deploy/npm-proxy/nginx.conf`。Python 配置 `PAIMENG_NPM_BUILD_NETWORK`、`PAIMENG_NPM_PROXY_CONTAINER` 和 `PAIMENG_NPM_PROXY_URL`。
- 使用 `deploy/nginx/source-history.conf` 验证发布代理。Nginx 从 `/sites` 只读挂载与 Java 相同的部署卷。保留预览 Host 与 API Host 的隔离。预览访问日志应关闭或去掉含能力凭证的完整路径。
- 单独挂载发布备份所用的私有空间。设置 `paimeng.source.release-archive.enabled=true` 和 `paimeng.source.release-archive.root`。用不同的故障域保存发布备份和工作卷。

## 配置源码备份

1. 创建独立私有 COS 桶并保持版本控制关闭。配置 `paimeng.source.cos.bucket`、`region` 和 `prefix`。备份和清理使用各自的凭据。密钥放在环境的密钥管理中。
2. 为备份角色配置 `paimeng.source.cos.backup.enabled=true`。它需要在指定前缀读对象，并带防覆盖条件创建备份和墓碑。验证缺少条件头、同键不同内容、公开 ACL、匿名访问、图片凭据访问和备份角色删除均被拒绝。
3. 设置 `paimeng.source.backup.staging-root`、`bundle-bytes`、`verification-bytes`、`restore-bytes` 和卷配额。核对首次提交立即进入队列并实测最差恢复时间。启用 `paimeng.source.backup.schedule-enabled` 后验证超时、回执丢失与重启回读。打开 `paimeng.source.backup.reclaim-enabled` 前，按容量触发一次回收，确认使用率达到 80% 才开始，降到 70% 时停止。
4. 在独立清理部署设置 `paimeng.source.cos.cleanup.enabled` 和 `paimeng.source.cos.cleanup.retention`。验证角色只能删除受管备份，且清理不覆盖在途引用或删除墓碑。生产保留期获得批准后再启动清理。

## 开启和回退

1. 应用 Java PG 迁移 `10` 至 `13`，部署相互兼容的 Java、Python 和前端，保持 `paimeng.source-history.enabled=false`。三个服务部署前先保存各自的版本标识。
2. 用服务所连接的 `TASK_REDIS_URL`（db 2）和 `WRITE_BARRIER_NAMESPACE` 查看停写屏障。在新环境确认尚未初始化时执行一次 `init`，再运行 `status` 验证状态为 `open`。已初始化的环境继续使用现有状态。

    ```sh
    uv run --script sql/pg/write_barrier.py status
    uv run --script sql/pg/write_barrier.py init
    uv run --script sql/pg/write_barrier.py status
    ```

3. 先从旧应用验证生成、预览、下载、部署和删除。在隔离环境设置 `paimeng.source-history.enabled=true` 后新建版本化样本。核对固定预览的确认目标、源码备份回读、部署切换前后的静态资源，以及删除后站点停用。目标环境完成验收后再开启生产新建。该开关只影响新应用。

回退前关闭新建开关。暂停请求入口和独立写入方接收新任务，保留兼容前后端让在途操作完成。用相同的 Redis 和命名空间执行 `pause`，把输出的批次号填入 `epoch`。把 `WRITE_BARRIER_PG_DSN` 指向源 Java PG 后核对排空。

```sh
uv run --script sql/pg/write_barrier.py pause
uv run --script sql/pg/write_barrier.py await "$epoch" --timeout 120
```

收到 `java_drained` 后，再核对并停掉独立 Python 写入端及在途构建容器。超时或出现未结算记录时，保持停写和兼容服务，继续结算后再检查。保持屏障封闭，回退前端和配套 Java、Python。保留 PG、源码卷、备份、部署卷和代理规则。核对清缓存的新入口和已打开页面刷新后的版本，以及旧应用预览、已部署站点、所有写入口的拒绝状态。回退期间暂缓版本化产物预览。

恢复兼容版本后再核对只读和拒写状态、在途记录与部署指针。通过后用原批次执行 `uv run --script sql/pg/write_barrier.py resume "$epoch"`，开放入口，并用同一应用验证可继续生成和预览。PG 灾备步骤见 [恢复 Java PostgreSQL](restore-java-postgres.md)。

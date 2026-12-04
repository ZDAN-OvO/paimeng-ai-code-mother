# 迁移所有应用到版本化源码

只有在目标环境验证构建、发布代理、私有备份和最小权限后，才开始停写。使用一个停写批次贯穿快照、迁移和核账。缺少证据、存在未结算操作、任一应用迁移不明或环境检查失败时，不开放写入。

## 验证目标环境

先在隔离环境演练。再用目标环境实际运行身份、卷和代理重复检查。开发不需要真实 COS 凭据；隔离对象存储通过不代表正式桶通过。

| 检查项 | 通过条件与保留的原件 |
| --- | --- |
| `linux_shared_volumes` | 两个 Java 节点在目标 Linux 源码卷上互斥文件锁、同卷原子移动、同步并重启读回。只有 Java 有源码卷读写权限。验证两个 Java 节点和固定 Python 工作端的 `PAIMENG_SOURCE_BUILD_ROOT` 是同一交换卷，Python 读输入、写输出。记录实际挂载和运行身份。 |
| `fixed_build_proxy` | 固定 Docker daemon、目标架构和镜像摘要。实测依赖只经内部 npm 代理，直接连接外部 registry 失败，依赖脚本和正式构建在断网容器完成。保留代理网络检查、构建及拒绝直连的结果。 |
| `publishing_proxy` | 使用目标 Host、代理规则和卷验证旧发布直链、相对与根路径子资源、新版切换、停用后首页及子资源拒绝。预览 Host 和 API Host 隔离，预览能力凭证不出现在日志。新发布归档可从独立私有快照恢复，记录发布 ID 和产物哈希。 |
| `private_backup_restore` | 目标专用 COS 以授权测试对象实际防覆盖写、回读、核对 Git 提交与文件哈希，并恢复到空工作区。记录首次及后续回读用时、积压、恢复用时。模拟回执丢失、重启和堆积；COS 故障时仍可编辑与构建，未验证的新提交不能发布，已有站点保持可用。 |
| `isolated_scheduler` | 记录各部署的调度与权限。验证 Web 节点没有备份或清理调度，专用备份部署可跑队列，独立清理部署可按保留期工作，离线迁移入口没有 HTTP、后台调度、COS 权限或出网。 |
| `least_privilege` | 用目标实际身份分别测试匿名、图片角色、备份角色和清理角色。拒绝公开 ACL、缺防覆盖头、同键改内容、越目标前缀、备份角色删除、清理角色写入或删除墓碑。保留脱敏响应和策略审阅。 |

- 源码卷使用 `paimeng.workspace.source-root-dir`。Java 运行账户需要 Git 可执行文件。固定构建工作端变更前，先核对原 daemon 的所有构建容器已经退出。
- 仅让 npm 代理接入独立出口网络。使用 `paimeng-agent-service/deploy/npm-proxy/nginx.conf`，不要开放任意上游。代理只读公共 npm registry，移除客户端凭据头。预拉取 `app/builder/npm_builder.py` 的 `NODE_IMAGE`，用以下命令创建不启用 IPv6 的内部网络：

    ```sh
    docker network create --internal --opt com.docker.network.bridge.gateway_mode_ipv4=isolated npm-build
    ```

    配置 `PAIMENG_NPM_BUILD_NETWORK`、`PAIMENG_NPM_PROXY_CONTAINER` 和 `PAIMENG_NPM_PROXY_URL`。内部网络不连接其他有出口的容器。
- 发布代理参考 `deploy/nginx/source-history.conf`。把 Java 部署卷只读挂载到 Nginx `/sites`，不要绕过停用标记直接暴露卷。配置 `paimeng.source.release-archive.enabled=true` 和 `paimeng.source.release-archive.root`。让私有发布归档与工作卷处于不同故障域。
- 使用从未启用版本控制的独立私有 COS 桶，配置 `paimeng.source.cos.bucket`、`region` 和 `prefix`。备份角色只读备份和墓碑、用 `x-cos-forbid-overwrite: true` 有条件创建；清理角色只允许检查和删除目标备份。通过环境的密钥管理绑定角色，不把密钥写入证据。仅使用授权验收前缀或桶验证，不触发生产清理。
- 为备份部署配置 `paimeng.source.cos.backup.enabled=true`，设置 `paimeng.source.backup.staging-root`、`bundle-bytes`、`verification-bytes`、`restore-bytes` 和卷配额。启用 `paimeng.source.backup.schedule-enabled=true`；独立清理部署启用该调度和 `paimeng.source.cos.cleanup.enabled=true`，设置 `paimeng.source.cos.cleanup.retention`。Web 节点不启用调度或清理。启用 `paimeng.source.backup.reclaim-enabled` 前，确认使用率达到 80% 才开始，降到 70% 时停止。核对清理不覆盖在途或保留的发布引用，并由操作者批准首包和后续备份滞后、恢复时间及删除后保留期。

## 盘点旧应用并验证 Vue

1. 确认目标 Java PG 已应用 `10` 至 `13`。记录旧版和配套新版 Java、Python、前端和代理版本。不要先手工执行 `14`、`15`，也不要先切业务入口。
2. 在目标 Linux 上用只读 PG 身份运行 `inventory`。此入口不启动应用。由密钥管理注入 `SPRING_DATASOURCE_URL`、`SPRING_DATASOURCE_USERNAME`、`SPRING_DATASOURCE_PASSWORD`，使卷配置 `PAIMENG_WORKSPACE_ROOT` 与对应的 `PAIMENG_WORKSPACE_SOURCE_ROOT_DIR`、`PAIMENG_WORKSPACE_CODE_OUTPUT_ROOT_DIR`、`PAIMENG_WORKSPACE_CODE_STAGING_ROOT_DIR`、`PAIMENG_WORKSPACE_CODE_DEPLOY_ROOT_DIR` 和原服务一致。

    ```sh
    java -Dloader.main=com.zdan.paimengaicodemother.source.migration.LegacySourceMigrationCommand \
        -cp "$backend_jar" org.springframework.boot.loader.launch.PropertiesLauncher \
        inventory > "$inventory_json"
    ```

    核对每个应用的 ID、所有者、成功交付、正式目录、在途 staging 与旧部署路径。不能把 staging 当作正式交付。旧源码缺失时先核实备份来源，恢复到该应用的正式目录后重新盘点。
3. 对每个有正式 Vue 源码的旧应用，在 `paimeng-agent-service` 目录执行以下命令。验收根使用独立受控目录。操作者可以写，提供给迁移进程只读访问，业务服务和任务不能写。配置图片私有桶名称 `COS_PRIVATE_CLIENT_BUCKET`，不要为命令注入 COS 凭据。

    ```sh
    uv run --locked python -m app.builder.prepare_legacy_vue \
        --app-id "$app_id" --source "$official_vue_source" --output "$vue_evidence_root/$app_id"
    ```

    命令不会调用生成任务 API。它验证原目录指纹，在隔离副本验证旧锁或生成新锁，用正式固定镜像和代理构建。成功输出 `manifest.json` 和独立的 `package-lock.json`，不覆盖原文件。清单包含原始文件、构建输入和产物的 SHA-256 指纹。它只忽略真实的 `node_modules`、`dist`、`.cache`、`.vite` 生成目录，拒绝链接、敏感路径、凭据、私有签名和未经许可的依赖。封闭后原始指纹不符时停止导入；按同一批次核实变更并重新盘点和准备，不临时开放写入。

## 关闭写入并保存一致快照

1. 准备好目标环境的 `target` 验收证据，运行 `uv run --script sql/pg/write_barrier.py verify-rollout "$target_evidence"`。失败时不要停写切换。证据格式见下文。
2. 停止入口接收新任务，并停用异步写入端的重启、定时触发和扩容。用与所有 Java 节点相同的 `TASK_REDIS_URL`（db 2）及 `WRITE_BARRIER_NAMESPACE` 查看屏障，确认已初始化且为 `open`。Redis 屏障使用持久化实例和无驱逐策略，不得过期或在迁移中被旧脚本覆盖。把 `WRITE_BARRIER_PG_DSN` 指向离线入口实际使用的同一个 Java PG 数据库，使用直连或会话级连接，不使用事务池。凭据不放进命令历史或报告。

    ```sh
    uv run --script sql/pg/write_barrier.py status
    uv run --script sql/pg/write_barrier.py pause --source-migration
    ```

3. 保存 `pause` 的 `epoch`。先让在途任务和恢复处理结算，然后验证下列外部写入已停止并制作 `external-stopped` 证据。Redis 只能证明 Java 门票排空，不能代替以下检查：
   - `python_writers`：核对所有 Python 写入端的副本、旧进程及其主动重启机制。保留编排记录和退出证据，确认没有旧工作端继续写目录、Python 历史或回调 Java。
   - `build_containers`：在每个原 Docker daemon 记录 `docker info --format '{{.ID}}'`。按 `paimeng.task_id`、`paimeng.build_id` 和目录占用盘点容器。核对在途 UUID 对应容器已退出，且不能由旧工作端重启。联系不上原 daemon 时不要用其他节点的空列表代替。
   - `backup_and_cleanup`：停止独立备份、回收和清理调度及未受流量入口控制的工具。核对在途 COS 读写、删除和回执全部结算。旧上传终态不明时保留停写；不能因本机进程退出或对象暂时缺失就判定请求无法迟到。普通灾备处理不适用于迁移锁定状态。
   - `other_volume_and_pg_writers`：盘点直接 PG 写入、旧部署卷写入、清理脚本和外部导入。禁止重新调度或直连写入，并记录 PG 会话和卷写入身份检查。保留只读探针、必要的 Java 收尾和操作者连接。
4. 运行 `await`，检查 `source_migration_sealed`。这一步同时确认 Java PG 在途清单为空，并用 Redis 原子登记该批次维护锁。不要把 `java_drained` 当成迁移成功封闭。返回未结算、超时或状态不明时保持停写，查清原因再继续。

    ```sh
    uv run --script sql/pg/write_barrier.py await "$epoch" --timeout 120 \
        --external-evidence "$external_evidence" --rollout-evidence "$target_evidence"
    uv run --script sql/pg/write_barrier.py status
    ```

5. 确认 `mode=sealed`、`epoch`、`migration_lock` 三者匹配后，保存同一时点的 Java PG、源码卷、旧正式产物、部署卷和代理配置。记录快照、WAL 边界、盘点文件及哈希。确认一致快照可以恢复。不要恢复 Redis 到早于封闭的 `open` 状态。如果 Redis 屏障缺失，保持外部入口和所有写入端关闭，禁止重新 `init` 或手工删锁。

## 导入、核账并恢复写入

1. 在单一离线执行实例运行以下命令。使用相同的 Redis 批次和 Java PG 数据库。只赋予前向 DDL、核账和导入要求的数据库权限，以及受管源码和交付卷所需的最小权限。不得向该实例提供 COS 权限。

    ```sh
    java -Dloader.main=com.zdan.paimengaicodemother.source.migration.LegacySourceMigrationCommand \
        -cp "$backend_jar" org.springframework.boot.loader.launch.PropertiesLauncher \
        apply "$epoch" "$inventory_json" "$vue_evidence_root" \
        sql/pg/14_java_source_migration.sql sql/pg/15_java_source_legacy_preview.sql
    ```

    命令先获取 PostgreSQL 会话级专用锁 `7066246869257125`，检查同一批次的 Redis 维护锁，再执行 DDL、停写复查和导入。迁移只进备份队列，不请求 COS。进程中断、退出码未知或执行超窗时，Redis 维护锁仍保留。确认原进程、PG 会话及卷写入确已停止后才接手同一批次；会话锁冲突时不能并行执行迁移或放行。
2. 检查退出码和最终 `SOURCE_MIGRATION_VERIFIED epoch=... total=... imported=... versioned=... deleted=...`，并保留完整输出。逐应用核对盘点、持久迁移记录、工作区身份、Commit ID、文件指纹、待备份队列和旧交付。无待迁移或阻断才算核账。部署配套兼容 Java、Python、前端和代理，保持外部写入端及调度关闭。验证所有拒写、旧预览能力链接的首页和子资源、非所有者和失效链接、下载、稳定发布地址及已删除站点。未经认证的可猜旧预览链不能访问产物。首次新版本切换先在隔离演练验证，不在此步写入。
3. 在放行前再次确认外部写入端仍停止。保存 `reconciled` 证据，包含 `full_reconciliation`、`compatible_services`、`read_only_routes`、`external_writers_still_stopped`。一行成功日志不能代替全量核账。由操作者执行：

    ```sh
    uv run --script sql/pg/write_barrier.py resume-source-migration "$epoch" \
        --outcome reconciled --evidence "$release_evidence" --rollout-evidence "$target_evidence"
    ```

    命令持有同一 PostgreSQL 会话锁，核对批次后原子清除维护锁并开放写入。结果不明时先查实际状态，不直接再次切换。只有成功后才恢复业务流量、外部写入方和独立调度。验证新建和迁入应用都能续接；跟踪存量首包和后续备份回读。经批准发布已有已验证备份的新版本时，核对原稳定地址及其子资源切到新发布。备份暂不可用时保留草稿和队列，不放宽发布条件。

## 中止或回退

- `abort "$epoch"` 仅用于仍 `closed` 且未取得维护锁的批次。只在确认未开始 DDL 且原服务仍相容后使用。迁移已 `sealed` 时，普通 `abort`、`resume` 均不能开放写入。普通灾备继续使用非迁移专用的 `pause`、`await`、`resume`；灾备工具的 `recoverWhilePaused` 只用于普通 `closed` 状态。
- 放行前若无法向前修复，保持封闭，在隔离环境按 [恢复 Java PostgreSQL](restore-java-postgres.md) 核对一致边界。恢复同一时点的 PG 与卷、代理配置和兼容应用版本。确认原迁移进程及写入端仍停止，核对恢复结果和只读路由。保留 `restored` 证据，包含 `same_boundary_pg_and_volumes`、`compatible_services`、`read_only_routes`、`external_writers_still_stopped`，再用 `resume-source-migration "$epoch" --outcome restored --evidence "$restore_evidence"` 开放写入。不要用恢复演练的报告冒充实际恢复。
- 放行后已有新写入时，不直接恢复旧快照或切回旧源码目录。重新停写并保全新增源码、备份和发布记录，优先向前修复。经新旧数据核账和操作者批准后再决定回退。

## 保存可复核的证据

把脱敏的检查原件与 JSON 清单放在操作者保护的同一目录。按下列格式填写；所有必需检查项均要有 `result: "passed"`，`artifact` 是原件文件名，`sha256` 是原件的小写 SHA-256。`target` 不填 `epoch`；其余类型必须填当前批次。保留时间、执行身份、部署版本和实际命令或观测结果。程序校验类型、批次、检查项和原件完整性，不替代操作者对原件真伪的审核。

| `kind` | `checks` 的键 |
| --- | --- |
| `target` | `linux_shared_volumes`、`fixed_build_proxy`、`publishing_proxy`、`private_backup_restore`、`isolated_scheduler`、`least_privilege` |
| `external-stopped` | `python_writers`、`build_containers`、`backup_and_cleanup`、`other_volume_and_pg_writers` |
| `reconciled` | `full_reconciliation`、`compatible_services`、`read_only_routes`、`external_writers_still_stopped` |
| `restored` | `same_boundary_pg_and_volumes`、`compatible_services`、`read_only_routes`、`external_writers_still_stopped` |

单个检查项的格式如下。实际清单需包含该类型的全部键，并用真实批次、操作者和原件哈希替换占位值。

```json
{
  "kind": "external-stopped",
  "epoch": "当前停写批次",
  "operator": "操作者标识",
  "checks": {
    "build_containers": {"result": "passed", "artifact": "build-stop.txt", "sha256": "原件的 SHA-256"}
  }
}
```

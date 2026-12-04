# 恢复 Java PostgreSQL

在隔离实例完成恢复，应用入口保持停写。记录 Java PG 集群标识、恢复时间线、目标 WAL 位置和对应的停写批次。迁移批次若已封闭，按 [源码迁移回退](source-history-rollout.md#中止或回退) 保留维护锁并核对同一时点的快照。

## 建立备份

1. 为 Java PG 准备独立、私有的灾备存储。基准备份和 WAL 使用同一 Java PG 集群的专用目录。恢复实例使用只读权限，归档及备份使用专用身份。生产与隔离环境分别存放。
2. 把 `archive_wal.sh` 和归档目录挂入 PG。配置启动依赖，确保归档卷挂载成功后 PG 才启动。归档目录只允许 PG 归档进程和受管备份服务访问。目标卷需要支持同目录硬链接、同步落盘和重启后回读。设置以下参数，替换示例目录为实际挂载点。

    ```conf
    wal_level = replica
    archive_mode = on
    archive_command = 'sh /opt/paimeng/archive_wal.sh /archive/java-pg/wal "%p" "%f"'
    ```

3. 检查 `pg_stat_archiver` 的 `last_archived_wal` 和 `failed_count`。在 PostgreSQL 上执行 `SELECT pg_switch_wal()` 后，从备份存储读回刚完成的 WAL 段。设置 `archive_timeout` 并监测实际归档延迟，使其满足上线批准的恢复点目标。
4. 从具有复制权限的专用连接执行 `pg_basebackup`。目标是灾备存储中的独立新目录。凭据从环境的密钥管理提供。

    ```sh
    pg_basebackup --pgdata="$base_dir" --dbname="$backup_connection" \
        --wal-method=stream --manifest-checksums=SHA256
    pg_verifybackup "$base_dir"
    ```

5. 停写排空后，在源实例登记具名恢复点。记录函数返回的 WAL 位置、归档段名和时间线。执行 `SELECT pg_switch_wal()` 并确认包含恢复点的日志段已经归档。保留基准备份、必要的时间线历史和到目标的连续 WAL。源实例故障时使用最后一个有连续归档证据的边界，并记录可能丢失的事务范围。

    ```sql
    SELECT system_identifier FROM pg_control_system();
    SELECT timeline_id FROM pg_control_checkpoint();
    SELECT pg_create_restore_point('paimeng_java_approved_boundary');
    SELECT pg_switch_wal();
    ```

## 回放到指定边界

1. 在隔离卷重新运行 `pg_verifybackup`，把备份复制到空数据目录。确认恢复实例与源 PG 使用相同的大版本。移除实例可能继承的主库连接和对外监听配置。归档目录以只读方式挂载。保留原始备份供重试。
2. 在恢复数据目录创建 `recovery.signal`。指定已登记的时间线与恢复点，成功后暂停回放。示例使用时间线 `1`，执行时填入记录值。

    ```conf
    listen_addresses = ''
    archive_mode = off
    hot_standby = on
    restore_command = 'cp /archive/java-pg/wal/%f %p'
    recovery_target_name = 'paimeng_java_approved_boundary'
    recovery_target_timeline = '1'
    recovery_target_action = 'pause'
    ```

3. 从隔离实例的本地连接核对恢复状态。应返回 `true`、`paused` 和达到目标的 WAL 位置。缺少日志或恢复目标无法证明时，保持隔离并保存 PostgreSQL 日志。

    ```sql
    SELECT pg_is_in_recovery(), pg_get_wal_replay_pause_state(), pg_last_wal_replay_lsn();
    SELECT app_id FROM generation_history_deletion ORDER BY app_id;
    ```

4. 在开放应用入口前，核对 PostgreSQL 中的删除状态、独立 COS 墓碑及尚未结算的意图。对仍存活的应用，核对仓库身份、草稿恢复点和当前发布引用。只读核对通过并记录审批后，才切换实例。切换后登记新时间线并验证归档连续性。

PostgreSQL 参数及恢复行为参见 [连续归档和按时间点恢复](https://www.postgresql.org/docs/17/continuous-archiving.html)。

## 恢复应用源码和部署产物

1. 把已核对的 PG 恢复副本提升为隔离的可写实例。关闭请求入口、自动备份、云端清理和旧卷写入方。使用独立 Redis 命名空间初始化停写屏障，执行 `pause`。恢复程序使用后台票据，需要在 `closed` 状态执行。保留源数据和原有备份对象。
2. 通过专用源码桶的授权清单定位应用、仓库 UUID 和备份 ID。分别核对恢复边界、应用归属和独立墓碑。发现墓碑、归属不明、缺失连续 WAL 或对象无法核验时，保持隔离。
3. 如果已核实的源码修订缺少备份索引，运行 `rebuild-index`。程序会回读清单和 bundle，在空目录核对 Git，再登记当时已经存在于 PG 的修订。只有重新验证通过的包可以作为恢复点。

    ```sh
    java -jar "$backend_jar" \
        --paimeng.source.recovery.operator-mode=true \
        --paimeng.source.recovery.action=rebuild-index \
        --paimeng.source.recovery.app-id="$app_id" \
        --paimeng.source.recovery.backup-id="$backup_id"
    ```

4. 整卷损毁时，隔离旧卷和旧 Java 写入方，把恢复程序指向新源码卷。运行 `fence-lost-volume` 登记丢失边界并提升代次。确认有可核验的恢复点后运行 `restore-workspace`。两次命令均需指定同一应用 ID。如果没有恢复点，保留围栏并记录缺失的修订。构建交换卷也丢失时，按下文核对旧构建。
5. 在独立部署卷恢复当前站点，使用 `restore-release`，并通过 `--paimeng.source.recovery.release-id` 指定当前发布 ID。确认版本化部署备份的私有卷已挂入。程序核对墓碑、发布记录、文件指纹和受管指针。通过发布代理访问稳定路径，核对它解析到同一发布 ID 及文件内容。

## 结算丢失交换目录的构建

1. 停止旧 Python 构建服务，确认对应工作进程退出且无法重启。由受管部署记录定位原 Docker daemon，在该 daemon 核对 `docker info --format '{{.ID}}'`，按构建 UUID 检查依赖安装和正式构建容器已退出。节点或 daemon 无法核实时保留原状态。
2. 对每个已经核实停止的构建，保留原工作进程、daemon、构建 UUID、源码代次和容器退出证据。计算证据文件的 SHA-256。用受信的本地 JSON 清单登记每个构建的 `proofId`、`buildId`、`sourceGeneration`、`daemonId` 和 `evidenceSha256`。前两项是 UUID，源码代次取该构建对应任务中保存的旧代次。保留证明原件供复核。
3. 在 `fence-lost-volume` 加 `--paimeng.source.recovery.build-stop-proof-file="$proof_file"`，其中 `proof_file` 为清单绝对路径。在围栏后取得证明时使用同一参数运行 `add-build-stop-proofs`。程序只为已有整卷丢失意图且匹配应用、仓库、旧代次、构建 UUID 和持久证明的待完成构建登记停止。随后在暂停状态下启动兼容的生成恢复器，结算原任务。

## 结算结果未知的 COS 上传

如果暂停排空时发现固定键一直不可读，先定位 PG 记录中的备份 ID 和对象键，核对原写入端与 COS 的请求终态。只有确认该请求从未发出或已终止且不会迟到创建时，才可登记缺失。保留证据并记录不含密钥的编号。对象存在时沿用原键回读流程。

屏障处于 `closed` 时，使用同一隔离命令入口处理单个固定对象。`backup_object` 为 `bundle` 或 `manifest`。程序持有备份工作锁，再次通过原键的 HEAD 确认缺失，并将证明编号与结算结果写入 PG。

```sh
java -jar "$backend_jar"     --paimeng.source.recovery.operator-mode=true     --paimeng.source.recovery.action=settle-absent-put     --paimeng.source.recovery.app-id="$app_id"     --paimeng.source.recovery.backup-id="$backup_id"     --paimeng.source.recovery.backup-object="$backup_object"     --paimeng.source.recovery.absence-evidence="$evidence_reference"
```

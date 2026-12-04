# /// script
# requires-python = "==3.13.*"
# dependencies = ["psycopg[binary]>=3.2,<4", "redis>=5,<7"]
# ///

"""使用 Java 相同的 Redis 维护屏障并核对源 PG 的待恢复记录。"""

import argparse
from datetime import datetime, timezone
from hashlib import sha256
import json
import os
from pathlib import Path
import re
import stat
import sys
import time
from uuid import UUID, uuid4

import psycopg
import redis

LUA = (
    Path(__file__).resolve().parents[2]
    / "paimeng-backend/src/main/resources/cutover/write-barrier.lua"
)


# 必须和离线 DDL、迁移入口共用同一个 PostgreSQL 单 bigint 会话锁。
SOURCE_MIGRATION_ADVISORY_LOCK = 7066246869257125
STATE_FIELDS = {
    "mode", "epoch", "sealed_at", "migration_requested", "migration_revision", "migration_lock", "migration_external",
}
EVIDENCE_CHECKS = {
    "target": {"linux_shared_volumes", "fixed_build_proxy", "publishing_proxy", "private_backup_restore",
               "isolated_scheduler", "least_privilege"},
    "external-stopped": {"python_writers", "build_containers", "backup_and_cleanup", "other_volume_and_pg_writers"},
    "reconciled": {"full_reconciliation", "compatible_services", "read_only_routes", "external_writers_still_stopped"},
    "restored": {"same_boundary_pg_and_volumes", "compatible_services", "read_only_routes",
                 "external_writers_still_stopped"},
}


def _unique_json(items: list) -> dict:
    result = {}
    for name, value in items:
        if name in result:
            raise ValueError("证据文件存在重复字段")
        result[name] = value
    return result


def _evidence_bytes(path: Path, limit: int) -> bytes:
    info = path.lstat()
    if not stat.S_ISREG(info.st_mode) or info.st_nlink != 1 or not 0 < info.st_size <= limit:
        raise ValueError("证据必须是非空单链接文件")
    with path.open("rb") as source:
        data = source.read(limit + 1)
    if not data.strip() or len(data) > limit:
        raise ValueError("证据为空或超过大小限制")
    return data


def verify_evidence(path: Path, kind: str, epoch: str | None = None) -> str:
    # 证据由操作者在受限目录生成。程序核对批次、逐项结果和原件哈希；不把声明当成自动探测。
    data = _evidence_bytes(path, 32 * 1024)
    value = json.loads(data, object_pairs_hook=_unique_json)
    expected = {"kind", "operator", "checks"} | ({"epoch"} if epoch is not None else set())
    if (not isinstance(value, dict) or set(value) != expected or value.get("kind") != kind
            or value.get("epoch") != epoch or not isinstance(value.get("operator"), str)
            or not value["operator"].strip()):
        raise ValueError("证据类型、批次或操作者不符")
    checks = value["checks"]
    if not isinstance(checks, dict) or set(checks) != EVIDENCE_CHECKS[kind]:
        raise ValueError("证据检查项不全")
    for check in checks.values():
        if (not isinstance(check, dict) or set(check) != {"result", "artifact", "sha256"}
                or check["result"] != "passed" or not isinstance(check["artifact"], str)
                or not re.fullmatch(r"[a-zA-Z0-9][a-zA-Z0-9_.-]{0,127}", check["artifact"])
                or check["artifact"] == path.name):
            raise ValueError("检查未通过，或证据原件不是同目录文件")
        artifact = _evidence_bytes(path.with_name(check["artifact"]), 16 * 1024 * 1024)
        if sha256(artifact).hexdigest() != check["sha256"]:
            raise ValueError("证据原件哈希不符")
    return sha256(data).hexdigest()


def resume_source_migration(call, epoch: str, kind: str, evidence: str) -> str:
    with psycopg.connect(os.environ["WRITE_BARRIER_PG_DSN"], connect_timeout=5, autocommit=True) as connection:
        connection.execute("SET statement_timeout = '5s'")
        acquired = connection.execute(
            "SELECT pg_try_advisory_lock(%s::bigint)", (SOURCE_MIGRATION_ADVISORY_LOCK,),
        ).fetchone()[0]
        if not acquired:
            return "migration-executor-busy"
        # 数据库连接保持到 Redis 原子放行结束；不在执行过程中解锁。
        return call("resume-source-migration", epoch, kind, evidence)


def show(value: dict) -> None:
    print(json.dumps(value, ensure_ascii=False, default=str), flush=True)


def pending_in_postgres(dsn: str) -> dict:
    with psycopg.connect(dsn, connect_timeout=5, autocommit=True) as connection:
        connection.execute("SET statement_timeout = '5s'")
        pending = connection.execute("""
            SELECT json_build_object(
                'generation', ARRAY(
                    SELECT task_id::text || ':' || status
                    FROM generation_task
                    WHERE status IN ('RUNNING', 'COMMITTING')
                       OR cleaned_at IS NULL OR NOT result_committed
                    ORDER BY created_at LIMIT 20
                ),
                'history_deletion', ARRAY(
                    SELECT app_id::text FROM generation_history_deletion ORDER BY app_id LIMIT 20
                )
            )
            """).fetchone()[0]
        versioned_operations = (
            ("app_source_workspace", "source_deletion", """
                SELECT w.app_id::text FROM public.app_source_workspace w
                JOIN public.app a ON a.id = w.app_id
                WHERE w.workspace_status = 'DELETING' AND a."isDelete" = 0
                ORDER BY w.deletion_requested_at, w.app_id LIMIT 20
                """),
            ("app_source_backup", "source_backup", """
                SELECT backup_id::text || ':' || phase FROM public.app_source_backup
                WHERE phase IN ('PINNING', 'PINNED', 'STAGED', 'DELETE_PENDING')
                   OR (put_bundle_started AND NOT put_bundle_settled)
                   OR (put_manifest_started AND NOT put_manifest_settled)
                ORDER BY created_at, backup_id LIMIT 20
                """),
            ("app_source_recovery", "source_recovery", """
                SELECT recovery_id::text || ':' || phase FROM public.app_source_recovery
                WHERE phase IN ('ISOLATING', 'RESTORING')
                ORDER BY created_at, recovery_id LIMIT 20
                """),
            ("app_source_tombstone", "source_tombstone", """
                SELECT app_id::text FROM public.app_source_tombstone
                WHERE completed_at IS NULL ORDER BY deletion_requested_at, app_id LIMIT 20
                """),
            ("generation_source_operation", "source_settlement", """
                SELECT task_id::text FROM public.generation_task
                WHERE source_repository_id IS NOT NULL AND NOT source_settled
                ORDER BY created_at, task_id LIMIT 20
                """),
            ("generation_source_operation", "source_writes", """
                SELECT task_id::text || ':' || kind || ':' || operation_id::text
                FROM public.generation_source_operation WHERE result IS NULL
                ORDER BY task_id, kind, operation_id LIMIT 20
                """),
            ("generation_source_build", "source_builds", """
                SELECT build_id::text || ':' || status FROM public.generation_source_build
                WHERE status IN ('preparing', 'running', 'received')
                ORDER BY build_id LIMIT 20
                """),
            ("app_source_release", "source_releases", """
                SELECT release_id::text || ':' || phase FROM public.app_source_release
                WHERE phase IN ('PREPARING', 'STAGED')
                ORDER BY release_id LIMIT 20
                """),
        )
        for table, operation, query in versioned_operations:
            if connection.execute("SELECT to_regclass(%s)", (f"public.{table}",)).fetchone()[0] is not None:
                pending[operation] = [row[0] for row in connection.execute(query)]
        return pending


def await_seal(client, key: str, call, epoch: str, timeout: float, interval: float,
               external_evidence: str | None = None) -> int:
    dsn = os.environ["WRITE_BARRIER_PG_DSN"]
    deadline = time.monotonic() + timeout
    last_report = None
    while True:
        state = client.hgetall(key)
        if state.get("epoch") != epoch or state.get("mode") not in {"closed", "sealed"}:
            raise ValueError("Redis 屏障没有停写，或停写批次已改变")
        migration = state.get("migration_requested") == epoch
        if migration and not external_evidence:
            raise ValueError("源码迁移需提供目标验收及外部停写证据")
        if not migration and (external_evidence or any(name.startswith("migration_") for name in state)):
            raise ValueError("操作与停写批次类型不符")
        if migration:
            seal = ("seal-source-migration", epoch, state.get("migration_revision", ""), external_evidence)
        else:
            seal = ("seal", epoch)

        def report_seal(stamp: str) -> int:
            if not stamp or re.fullmatch(r"[0-9]+\.[0-9]{6}", stamp) is None:
                raise ValueError(f"封闭屏障失败：{stamp}")
            show({
                "result": "source_migration_sealed" if migration else "java_drained",
                "epoch": epoch,
                "sealed_at_utc": datetime.fromtimestamp(float(stamp), timezone.utc),
                **({"evidence_sha256": external_evidence} if migration else {}),
            })
            return 0

        if state["mode"] == "sealed":
            return report_seal(call(*seal) if migration else state["sealed_at"])
        entries = {name: value for name, value in state.items() if name not in STATE_FIELDS}
        if any(name.startswith("failed:") for name in entries):
            show({"result": "unresolved_failures", "epoch": epoch, "redis": entries})
            return 1
        pending = None
        if not entries:
            pending = pending_in_postgres(dsn)
            if not any(pending.values()) and time.monotonic() < deadline:
                result = call(*seal)
                if result != "busy":
                    return report_seal(result)
        report = {"epoch": epoch, "redis": entries, "postgres_pending": pending}
        if report != last_report:
            show({"result": "draining", **report})
            last_report = report
        remaining = deadline - time.monotonic()
        if remaining <= 0:
            show({"result": "timeout", **report})
            return 1
        time.sleep(min(interval, remaining))


def main() -> int:
    parser = argparse.ArgumentParser(
        description="控制 Java 跨实例停写屏障",
        epilog=(
            "所有 Java 实例和本工具使用相同的 TASK_REDIS_URL（db 2）和 WRITE_BARRIER_NAMESPACE。"
            "仅对新环境执行 init。await 通过 WRITE_BARRIER_PG_DSN 核对源 Java PG。"
            "java_drained 表示 Java 写入和恢复已封闭。迁移前还需核对独立写入方。"
        ),
    )
    actions = parser.add_subparsers(dest="action", required=True)
    for name in ("init", "status"):
        actions.add_parser(name)
    actions.add_parser("pause").add_argument("--source-migration", action="store_true")
    actions.add_parser("verify-rollout").add_argument("evidence", type=Path)
    resume = actions.add_parser("resume-source-migration")
    resume.add_argument("epoch", type=UUID, help="迁移停写批次")
    resume.add_argument("--outcome", required=True, choices=("reconciled", "restored"))
    resume.add_argument("--evidence", required=True, type=Path)
    resume.add_argument("--rollout-evidence", type=Path, help="核账后放行必填；恢复旧快照时不使用")
    for name in ("await", "resume", "abort", "resolve-failed", "resolve-stopped"):
        action = actions.add_parser(name)
        action.add_argument("epoch", type=UUID, help="pause 输出的停写批次")
        if name == "await":
            action.add_argument("--timeout", type=float, default=60, help="最长等待秒数")
            action.add_argument("--interval", type=float, default=0.5, help="状态检查间隔秒数")
            action.add_argument("--external-evidence", type=Path, help="迁移外部停写证明")
            action.add_argument("--rollout-evidence", type=Path, help="目标平台验收证明")
        if name.startswith("resolve-"):
            action.add_argument("ticket", type=UUID, help="Redis 登记号")
            action.add_argument("--evidence", required=True, help="修复、重试或实例确已退出的证据")
    args = parser.parse_args()
    namespace = os.getenv("WRITE_BARRIER_NAMESPACE", "paimeng:cutover")
    if not namespace.strip():
        parser.error("WRITE_BARRIER_NAMESPACE 不能为空")
    key = f"{namespace}:writes"

    try:
        if args.action == "verify-rollout":
            show({"result": "ok", "evidence_sha256": verify_evidence(args.evidence, "target")})
            return 0
        with redis.Redis.from_url(
            os.environ["TASK_REDIS_URL"], decode_responses=True,
            socket_timeout=5, socket_connect_timeout=5,
        ) as client:
            if client.connection_pool.connection_kwargs.get("db") != 2:
                parser.error("TASK_REDIS_URL 必须指向独立 Redis db 2")
            if args.action == "status":
                state = client.hgetall(key)
                show(state or {"mode": "uninitialized"})
                return 0 if state else 1

            script = client.register_script(LUA.read_text(encoding="utf-8"))

            def call(operation, *arguments):
                return script(keys=[key], args=[operation, *map(str, arguments)])

            if args.action == "await":
                if not (0 < args.timeout < float("inf") and 0 < args.interval < float("inf")):
                    parser.error("等待秒数和检查间隔必须是有限正数")
                evidence = None
                if args.external_evidence or args.rollout_evidence:
                    if not (args.external_evidence and args.rollout_evidence):
                        parser.error("源码迁移须同时提供目标验收及外部停写证据")
                    target = verify_evidence(args.rollout_evidence, "target")
                    external = verify_evidence(args.external_evidence, "external-stopped", str(args.epoch))
                    evidence = sha256(f"{target}:{external}".encode()).hexdigest()
                return await_seal(client, key, call, str(args.epoch), args.timeout, args.interval, evidence)
            if args.action == "pause":
                result = call("pause-source-migration" if args.source_migration else "pause", uuid4())
                if result in {"missing", "wrong-mode", "migration-locked", "volatile"}:
                    show({"result": result})
                    return 1
                show({"epoch": result, "result": "admission_closed"})
                return 0
            if args.action == "resume-source-migration":
                if (args.outcome == "reconciled") != bool(args.rollout_evidence):
                    parser.error("仅核账放行需要目标验收证据")
                evidence = verify_evidence(args.evidence, args.outcome, str(args.epoch))
                if args.rollout_evidence:
                    target = verify_evidence(args.rollout_evidence, "target")
                    evidence = sha256(f"{target}:{evidence}".encode()).hexdigest()
                result = resume_source_migration(call, str(args.epoch), args.outcome, evidence)
                show({"result": result, "epoch": args.epoch, "outcome": args.outcome, "evidence_sha256": evidence})
                return 0 if result == "ok" else 1
            if args.action == "init":
                result = call("init", uuid4())
            elif args.action.startswith("resolve-"):
                if not args.evidence.strip():
                    parser.error("必须填写处理证据")
                prefix = "failed" if args.action == "resolve-failed" else "active"
                result = call("resolve", args.epoch, f"{prefix}:{args.ticket}")
                show({"result": result, "ticket": args.ticket, "evidence": args.evidence})
                return 0 if result == "ok" else 1
            else:
                result = call(args.action, args.epoch)
            show({"result": result})
            return 0 if result == "ok" else 1
    except KeyError as error:
        print(f"缺少环境变量 {error.args[0]}", file=sys.stderr)
        return 1
    except (OSError, ValueError, redis.RedisError, psycopg.Error) as error:
        print(f"无法确认屏障状态（{type(error).__name__}）", file=sys.stderr)
        return 1


if __name__ == "__main__":
    sys.exit(main())

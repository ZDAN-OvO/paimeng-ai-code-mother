# /// script
# requires-python = "==3.13.*"
# dependencies = ["psycopg[binary]>=3.2,<4", "redis>=5,<7"]
# ///

"""只对新建的隔离 PostgreSQL 和 Redis 运行：需要 PAIMENG_BARRIER_TEST_*。"""

from hashlib import sha256
import json
import os
from pathlib import Path
import subprocess
import sys
import tempfile
import unittest
from unittest.mock import patch
from uuid import uuid4

import psycopg
from psycopg import sql
import redis

import write_barrier as barrier


class SourceMigrationBarrierCliTest(unittest.TestCase):
    def setUp(self):
        self.dsn = os.environ["PAIMENG_BARRIER_TEST_PG_DSN"]
        self.redis = redis.Redis.from_url(os.environ["PAIMENG_BARRIER_TEST_REDIS_URL"], decode_responses=True)
        self.addCleanup(self.redis.close)
        self.key = f"paimeng:barrier-test:{uuid4()}:writes"
        self.addCleanup(self.redis.delete, self.key)
        self.epoch = str(uuid4())
        self.script = self.redis.register_script(barrier.LUA.read_text(encoding="utf-8"))
        self.assertEqual(self.call("init", str(uuid4())), "ok")

    def call(self, operation, *arguments):
        return self.script(keys=[self.key], args=[operation, *arguments])

    def test_migration_resume_requires_real_pg_executor_lock_and_evidence(self):
        self.assertEqual(self.call("pause-source-migration", self.epoch), self.epoch)
        self.assertRegex(self.call("seal-source-migration", self.epoch, "0", "a" * 64), r"^[0-9]+\.[0-9]{6}$")
        with patch.dict(os.environ, WRITE_BARRIER_PG_DSN=self.dsn):
            with psycopg.connect(self.dsn, autocommit=True) as executor:
                executor.execute("SELECT pg_advisory_lock(%s::bigint)", (barrier.SOURCE_MIGRATION_ADVISORY_LOCK,))
                self.assertEqual(barrier.resume_source_migration(self.call, self.epoch, "reconciled", "b" * 64),
                                 "migration-executor-busy")
                self.assertEqual(self.call("resume", self.epoch), "migration-locked")
                self.assertEqual(self.call("begin", str(uuid4()), "business.write"), "closed")
            self.assertEqual(self.call("require-source-migration", self.epoch), "ok")
            self.assertEqual(barrier.resume_source_migration(self.call, self.epoch, "reconciled", ""),
                             "evidence-required")
            self.assertEqual(barrier.resume_source_migration(self.call, str(uuid4()), "reconciled", "b" * 64),
                             "wrong-epoch")
            self.assertEqual(barrier.resume_source_migration(self.call, self.epoch, "restored", "b" * 64), "ok")
        self.assertEqual(self.call("require-source-migration", self.epoch), "migration-not-sealed")
        self.assertEqual(self.call("begin", str(uuid4()), "business.write"), "ok")

    def test_executor_killed_before_or_after_isolated_ddl_cannot_open_business_writes(self):
        self.assertEqual(self.call("pause-source-migration", self.epoch), self.epoch)
        self.assertRegex(self.call("seal-source-migration", self.epoch, "0", "a" * 64), r"^[0-9]+\.[0-9]{6}$")
        code = """
import os
from pathlib import Path
import sys
import psycopg
from psycopg import sql
import redis
key, epoch, lock, table, apply, lua_path = sys.argv[1:]
with (psycopg.connect(os.environ['PAIMENG_BARRIER_TEST_PG_DSN'], autocommit=True, connect_timeout=5) as pg,
      redis.Redis.from_url(os.environ['PAIMENG_BARRIER_TEST_REDIS_URL'], decode_responses=True, socket_timeout=5) as store):
    assert pg.execute('SELECT pg_try_advisory_lock(%s::bigint)', (int(lock),)).fetchone()[0]
    script = store.register_script(Path(lua_path).read_text(encoding='utf-8'))
    assert script(keys=[key], args=['require-source-migration', epoch]) == 'ok'
    if apply == 'after':
        pg.execute(sql.SQL('CREATE TABLE {} (id bigint)').format(sql.Identifier(table)))
    print('armed', flush=True)
    sys.stdin.readline()
"""
        for point in ("before", "after"):
            table = "source_barrier_fixture_" + uuid4().hex
            with self.subTest(killed=point), subprocess.Popen(
                [sys.executable, "-c", code, self.key, self.epoch, str(barrier.SOURCE_MIGRATION_ADVISORY_LOCK),
                 table, point, str(barrier.LUA)],
                stdin=subprocess.PIPE, stdout=subprocess.PIPE, text=True,
            ) as worker:
                try:
                    self.assertEqual(worker.stdout.readline().strip(), "armed")
                    self.assertEqual(self.call("resume", self.epoch), "migration-locked")
                    self.assertEqual(self.call("abort", self.epoch), "migration-locked")
                finally:
                    worker.kill()
                    worker.wait(timeout=10)
                self.assertEqual(self.call("require-source-migration", self.epoch), "ok")
                self.assertEqual(self.call("begin", str(uuid4()), "business.after-crash"), "closed")
                with psycopg.connect(self.dsn, autocommit=True) as pg:
                    self.assertEqual(pg.execute("SELECT to_regclass(%s)", (table,)).fetchone()[0] is not None,
                                     point == "after")
                    pg.execute(sql.SQL("DROP TABLE IF EXISTS {}").format(sql.Identifier(table)))

    def test_migration_await_uses_real_pg_drain_and_binds_external_proof(self):
        self.assertEqual(self.call("pause-source-migration", self.epoch), self.epoch)
        with patch.dict(os.environ, WRITE_BARRIER_PG_DSN=self.dsn):
            with self.assertRaisesRegex(ValueError, "外部停写证据"):
                barrier.await_seal(self.redis, self.key, self.call, self.epoch, 5, 0.1)
            self.assertEqual(barrier.await_seal(self.redis, self.key, self.call, self.epoch, 5, 0.1, "a" * 64), 0)
            with self.assertRaises(ValueError):
                barrier.await_seal(self.redis, self.key, self.call, self.epoch, 5, 0.1, "b" * 64)
        self.assertEqual(self.redis.hget(self.key, "migration_lock"), self.epoch)
        self.assertEqual(self.redis.hget(self.key, "migration_external"), "a" * 64)


class SourceMigrationEvidenceTest(unittest.TestCase):
    def test_checks_require_passing_rows_present_artifacts_and_matching_epoch(self):
        with tempfile.TemporaryDirectory() as directory:
            root = Path(directory)
            epoch = str(uuid4())
            artifact = root / "fixture.txt"
            artifact.write_bytes(b"synthetic test result")
            evidence = root / "evidence.json"
            report = {"kind": "reconciled", "operator": "synthetic operator", "epoch": epoch, "checks": {}}
            for name in barrier.EVIDENCE_CHECKS["reconciled"]:
                report["checks"][name] = {
                    "result": "passed", "artifact": artifact.name, "sha256": sha256(artifact.read_bytes()).hexdigest(),
                }
            evidence.write_text(json.dumps(report), encoding="utf-8")
            self.assertEqual(barrier.verify_evidence(evidence, "reconciled", epoch),
                             sha256(evidence.read_bytes()).hexdigest())
            with self.assertRaises(ValueError):
                barrier.verify_evidence(evidence, "reconciled", str(uuid4()))
            artifact.write_bytes(b"after the report")
            with self.assertRaises(ValueError):
                barrier.verify_evidence(evidence, "reconciled", epoch)
            report["checks"]["full_reconciliation"]["result"] = "failed"
            evidence.write_text(json.dumps(report), encoding="utf-8")
            with self.assertRaises(ValueError):
                barrier.verify_evidence(evidence, "reconciled", epoch)


if __name__ == "__main__":
    unittest.main(verbosity=2)

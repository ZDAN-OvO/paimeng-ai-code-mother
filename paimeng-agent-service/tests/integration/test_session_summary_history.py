from datetime import datetime, timedelta
from uuid import uuid4

import pytest
from sqlalchemy import text

from app.agent.session_context import history_blocks
from app.db.models import ImageAttachment

pytestmark = pytest.mark.integration

AT = datetime(2026, 11, 25, 21, 32, 1)


async def test_summary_cursor_pages_complete_turns_and_saves_against_version(repository, monkeypatch):
    monkeypatch.setattr("app.db.history_repository.SUMMARY_PAGE_SIZE", 2)
    app_id, user_id = 123, 456
    legacy_user = await repository.append(app_id, user_id, "user", "预约怎么安排？")
    legacy_ai = await repository.append(app_id, user_id, "ai", "运营暂时无法处理预约，首版延期。")

    image = ImageAttachment(
        id="9", url="/api/app/chat/images/9/content", mimeType="image/png", sizeBytes=10, width=1, height=1,
    )
    first, second, cancelled, pending = uuid4(), uuid4(), uuid4(), uuid4()
    first_user = await repository.start_generation(app_id, user_id, first, "改首页", attachments=[image])
    second_user = await repository.start_generation(app_id, user_id, second, "加按钮")
    first_ai = await repository.commit_generation_result(
        app_id, first, "success", "已改首页", {"log": "不进入摘要"}, {"items": [{"text": "工具过程"}]},
    )
    second_ai = await repository.commit_generation_result(app_id, second, "failed", "按钮还没完成", None)
    await repository.start_generation(app_id, user_id, cancelled, "已取消的要求")
    await repository.commit_generation_result(app_id, cancelled, "cancelled", "已取消的回复", None)
    unfinished = await repository.start_generation(app_id, user_id, pending, "尚未完成")
    current = await repository.start_generation(app_id, user_id, uuid4(), "当前请求")
    future_result = await repository.commit_generation_result(app_id, pending, "success", "较晚的回复", None)
    earlier = await repository.append(app_id, user_id, "ai", "更早的旧消息")
    async with repository.engine.begin() as connection:
        await connection.execute(text("UPDATE chat_messages SET created_at = :at"), {"at": AT})
        await connection.execute(
            text("UPDATE chat_messages SET created_at = :at WHERE id = :id"),
            {"at": AT - timedelta(seconds=1), "id": earlier.message.id},
        )

    before = (AT, current.message.id)
    snapshot = await repository.summary_history(app_id, before)
    expected = [earlier, legacy_user, legacy_ai, first_user, second_user, first_ai, second_ai, unfinished]
    assert [row.message.id for row in snapshot.rows] == [write.message.id for write in expected]
    assert [row.task_id for row in snapshot.rows[3:7]] == [first, second, first, second]
    assert snapshot.rows[3].message.attachments[0].model_dump() == {"id": "9", "url": "/api/app/chat/images/9/content"}
    assert snapshot.rows[5].message.process_record is None
    blocks = history_blocks(snapshot.rows)
    assert [len(block.messages) for block in blocks] == [1, 2, 4, 0]
    assert blocks[-1].pending

    through = blocks[2].through
    assert await repository.save_summary(app_id, snapshot.version, None, through, "预约延期，按钮待完成")
    assert not await repository.save_summary(app_id, snapshot.version, None, through, "并发旧候选")
    resumed = await repository.summary_history(app_id, before)
    assert (resumed.summary, resumed.cursor) == ("预约延期，按钮待完成", through)
    assert [row.message.id for row in resumed.rows] == [unfinished.message.id]

    earlier_request = await repository.summary_history(app_id, (AT, legacy_ai.message.id))
    assert earlier_request.summary is None
    assert [row.message.id for row in earlier_request.rows] == [earlier.message.id, legacy_user.message.id]

    await repository.append(app_id, user_id, "user", "并发追加")
    assert not await repository.save_summary(
        app_id, resumed.version, resumed.cursor, (AT, future_result.message.id), "版本过期",
    )
    await repository.delete(app_id)
    assert (await repository.summary_history(app_id, before)).summary is None
    async with repository.engine.connect() as connection:
        row = (await connection.execute(text(
            "SELECT summary, summary_through_at, summary_through_id FROM chat_sessions WHERE app_id = :app_id",
        ), {"app_id": app_id})).one()
    assert tuple(row) == (None, None, None)


async def test_summary_migration_upgrades_existing_rows_twice(postgres_schemas):
    from pathlib import Path

    import psycopg
    from psycopg import sql

    dsn, _target, source = postgres_schemas
    sql_root = Path(__file__).resolve().parents[3] / "sql" / "pg"
    with psycopg.connect(dsn, autocommit=True) as connection:
        connection.execute(sql.SQL("SET search_path TO {}").format(sql.Identifier(source)))
        connection.execute((sql_root / "02_init_python_history_db.sql").read_text(encoding="utf-8"))
        connection.execute("INSERT INTO chat_sessions (app_id, version) VALUES (123, 1)")
        connection.execute(
            "INSERT INTO chat_messages (app_id, user_id, message_type, message) VALUES (123, 456, 'user', '旧对话')",
        )
        migration = (sql_root / "09_python_session_summary.sql").read_text(encoding="utf-8")
        connection.execute(migration)
        connection.execute(migration)
        assert connection.execute(
            "SELECT version, summary, summary_through_at, summary_through_id FROM chat_sessions",
        ).fetchone() == (1, None, None, None)
        assert connection.execute("SELECT message FROM chat_messages").fetchone() == ("旧对话",)

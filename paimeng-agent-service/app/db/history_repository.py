from collections.abc import Callable
from dataclasses import dataclass
from datetime import datetime
from uuid import UUID

from sqlalchemy import ColumnElement, cast, func, insert, or_, select, text, tuple_, update
from sqlalchemy.dialects.postgresql import JSONB, JSONPATH, insert as pg_insert
from sqlalchemy.ext.asyncio import AsyncConnection, AsyncEngine

from app.db.models import (
    Attachments, ChatMessage, ChatSession, GenerationMessageTask, GenerationStatus, HistoryMessage, MessageType,
    ProcessRecord, SHANGHAI_NOW,
)
from app.guardrail.input_safety import validate_input
from app.process_record import STEP_STATUSES, has_process_detail

CONTEXT_MESSAGE_LIMIT = 20
SUMMARY_PAGE_SIZE = 128
CONTEXT_FIELDS = frozenset({
    "id", "app_id", "user_id", "message_type", "message", "created_at", "updated_at", "is_deleted", "attachments",
})

MESSAGES = ChatMessage.__table__
SESSIONS = ChatSession.__table__
GENERATION_TASKS = GenerationMessageTask.__table__
VISIBLE = ChatMessage.is_deleted.is_(False)
ORDER_KEY = tuple_(MESSAGES.c.created_at, MESSAGES.c.id)
CONTEXT_COLUMNS = tuple(column for column in MESSAGES.c if column.name in CONTEXT_FIELDS)


type HistoryCursor = tuple[datetime, int]


def message_cursor(message: HistoryMessage) -> HistoryCursor:
    return message.created_at, message.id


SORT_COLUMNS = {
    "id": ChatMessage.id,
    "appId": ChatMessage.app_id,
    "userId": ChatMessage.user_id,
    "messageType": ChatMessage.message_type,
    "message": ChatMessage.message,
    "createTime": ChatMessage.created_at,
    "updateTime": ChatMessage.updated_at,
}


class HistoryDeleted(Exception):
    pass


class MessageConflict(Exception):
    pass


class GenerationTaskNotFound(Exception):
    pass


@dataclass(frozen=True)
class HistoryPage:
    records: list[HistoryMessage]
    total: int


@dataclass(frozen=True)
class HistorySnapshot:
    version: int
    messages: list[HistoryMessage]


@dataclass(frozen=True)
class SummaryRow:
    message: HistoryMessage
    task_id: UUID | int | None = None
    pending: bool = False


@dataclass(frozen=True)
class SummaryHistory:
    version: int
    summary: str | None
    cursor: HistoryCursor | None
    rows: list[SummaryRow]


@dataclass(frozen=True)
class MessageWrite:
    message: HistoryMessage
    previous_version: int | None
    version: int


async def _lock_session(connection: AsyncConnection, app_id: int):
    await connection.execute(
        pg_insert(SESSIONS).values(app_id=app_id).on_conflict_do_nothing()
    )
    return (
        await connection.execute(select(SESSIONS.c.version, SESSIONS.c.is_deleted)
            .where(SESSIONS.c.app_id == app_id).with_for_update())
    ).mappings().one()


def _cursor(before: datetime, before_id: int | None) -> ColumnElement[bool]:
    if before_id is None:
        return ChatMessage.created_at < before
    return ORDER_KEY < tuple_(before, before_id)


def _context_message(row) -> HistoryMessage:
    message = HistoryMessage.model_validate(row)
    message.attachments = message.context_attachments()
    return message


async def _insert_message(
    connection: AsyncConnection,
    previous_version: int,
    app_id: int,
    user_id: int,
    message_type: MessageType,
    message: str,
    task_id: int | None = None,
    *,
    process_record: ProcessRecord | None = None,
    attachments: list[dict] | None = None,
) -> MessageWrite:
    row = (
        await connection.execute(
            insert(MESSAGES).values(
                app_id=app_id, user_id=user_id, message_type=message_type, message=message, task_id=task_id,
                process_record=process_record, attachments=attachments,
            ).returning(MESSAGES)
        )
    ).mappings().one()
    version = previous_version + 1
    await connection.execute(update(SESSIONS).where(SESSIONS.c.app_id == app_id).values(version=version))
    return MessageWrite(HistoryMessage.model_validate(row), previous_version, version)


class HistoryRepository:
    def __init__(self, engine: AsyncEngine):
        self.engine = engine

    async def append(
        self,
        app_id: int,
        user_id: int,
        message_type: MessageType,
        message: str,
        task_id: int | None = None,
        *,
        attachments: Attachments | None = None,
    ) -> MessageWrite:
        attachment_rows = [image.model_dump() for image in attachments] if attachments is not None else None
        async with self.engine.begin() as connection:
            session = await _lock_session(connection, app_id)
            if session["is_deleted"]:
                raise HistoryDeleted

            previous_version = session["version"]
            if task_id is not None:
                same_attachments = MESSAGES.c.attachments.is_not_distinct_from(attachment_rows)
                existing = (
                    await connection.execute(
                        select(MESSAGES, same_attachments.label("same_attachments")).where(
                            MESSAGES.c.app_id == app_id,
                            MESSAGES.c.task_id == task_id,
                            MESSAGES.c.message_type == message_type,
                        )
                    )
                ).mappings().one_or_none()
                if existing is not None:
                    if (
                        existing["user_id"] != user_id or existing["message"] != message
                        or not existing["same_attachments"]
                    ):
                        raise MessageConflict
                    return MessageWrite(HistoryMessage.model_validate(existing), None, previous_version)

            return await _insert_message(
                connection, previous_version, app_id, user_id, message_type, message, task_id, attachments=attachment_rows,
            )

    async def start_generation(
        self, app_id: int, user_id: int, task_id: UUID, content: str, *,
        allow_existing: bool = False, attachments: Attachments | None = None,
        redact_content: Callable[[str], str] | None = None,
    ) -> MessageWrite:
        attachment_rows = [image.model_dump() for image in attachments] if attachments is not None else None
        async with self.engine.begin() as connection:
            session = await _lock_session(connection, app_id)
            if session["is_deleted"]:
                raise HistoryDeleted
            if allow_existing:
                same_attachments = MESSAGES.c.attachments.is_not_distinct_from(attachment_rows)
                existing = (
                    await connection.execute(
                        select(MESSAGES, same_attachments.label("same_attachments"))
                        .join(GENERATION_TASKS, GENERATION_TASKS.c.user_message_id == MESSAGES.c.id)
                        .where(GENERATION_TASKS.c.app_id == app_id, GENERATION_TASKS.c.task_id == task_id, VISIBLE)
                    )
                ).mappings().one_or_none()
                if existing is not None:
                    saved_content = redact_content(content) if redact_content is not None else content
                    if (
                        existing["user_id"] != user_id or existing["message"] != saved_content
                        or not existing["same_attachments"]
                    ):
                        raise MessageConflict
                    return MessageWrite(HistoryMessage.model_validate(existing), None, session["version"])
                # 旧任务可继续结算。只在首次补登记时校验未经脱敏的文本。
                validate_input(content)
            if redact_content is not None:
                content = redact_content(content)
            result = await _insert_message(
                connection, session["version"], app_id, user_id, "user", content, attachments=attachment_rows,
            )
            started = await connection.scalar(
                pg_insert(GENERATION_TASKS)
                .values(app_id=app_id, task_id=task_id, user_message_id=result.message.id)
                .on_conflict_do_nothing(index_elements=[GENERATION_TASKS.c.app_id, GENERATION_TASKS.c.task_id])
                .returning(GENERATION_TASKS.c.task_id)
            )
            if started is None:
                # 回滚上面的历史追加，避免同时进入同一个临时目录。
                raise MessageConflict
            return result

    async def commit_generation_result(
        self, app_id: int, task_id: UUID, status: GenerationStatus, content: str, build_result: dict | None,
        process_record: ProcessRecord | None = None,
    ) -> MessageWrite:
        async with self.engine.begin() as connection:
            session = await _lock_session(connection, app_id)
            if session["is_deleted"]:
                raise HistoryDeleted
            task = (
                await connection.execute(
                    select(GENERATION_TASKS, MESSAGES.c.user_id)
                    .join(MESSAGES, GENERATION_TASKS.c.user_message_id == MESSAGES.c.id)
                    .where(GENERATION_TASKS.c.app_id == app_id, GENERATION_TASKS.c.task_id == task_id, VISIBLE)
                )
            ).mappings().one_or_none()
            if task is None:
                raise GenerationTaskNotFound

            if task["result_message_id"] is not None:
                # Python 中 True == 1，交给 JSONB 判断结构化结果是否确实相同。
                existing = (
                    await connection.execute(
                        select(MESSAGES)
                        .join(GENERATION_TASKS, GENERATION_TASKS.c.result_message_id == MESSAGES.c.id)
                        .where(
                            MESSAGES.c.id == task["result_message_id"],
                            GENERATION_TASKS.c.status == status,
                            GENERATION_TASKS.c.build_result.is_not_distinct_from(build_result),
                            MESSAGES.c.message == content,
                            MESSAGES.c.process_record.is_not_distinct_from(process_record),
                        )
                    )
                ).mappings().one_or_none()
                if existing is None:
                    raise MessageConflict
                return MessageWrite(HistoryMessage.model_validate(existing), None, session["version"])

            result = await _insert_message(
                connection, session["version"], app_id, task["user_id"], "ai", content, process_record=process_record,
            )
            await connection.execute(
                update(GENERATION_TASKS).where(
                    GENERATION_TASKS.c.app_id == app_id, GENERATION_TASKS.c.task_id == task_id,
                ).values(
                    result_message_id=result.message.id, status=status, build_result=build_result,
                )
            )
            return result

    async def version(self, app_id: int) -> int:
        async with self.engine.connect() as connection:
            return await self._read_version(connection, app_id)

    async def summary_history(self, app_id: int, before: HistoryCursor) -> SummaryHistory:
        started = GENERATION_TASKS.alias("started")
        finished = GENERATION_TASKS.alias("finished")
        result = MESSAGES.alias("result")
        query = (
            select(
                *CONTEXT_COLUMNS, MESSAGES.c.task_id.label("legacy_task_id"),
                func.coalesce(started.c.task_id, finished.c.task_id).label("context_task_id"),
                (
                    started.c.task_id.is_not(None)
                    & (
                        result.c.id.is_(None)
                        | result.c.is_deleted
                        | (tuple_(result.c.created_at, result.c.id) >= tuple_(*before))
                    )
                ).label("pending"),
            )
            .select_from(
                MESSAGES
                .outerjoin(started, (started.c.app_id == app_id) & (started.c.user_message_id == MESSAGES.c.id))
                .outerjoin(finished, (finished.c.app_id == app_id) & (finished.c.result_message_id == MESSAGES.c.id))
                .outerjoin(result, result.c.id == started.c.result_message_id)
            )
            .where(
                MESSAGES.c.app_id == app_id, VISIBLE, _cursor(*before),
                started.c.status.is_distinct_from("cancelled"), finished.c.status.is_distinct_from("cancelled"),
            )
            .order_by(MESSAGES.c.created_at, MESSAGES.c.id)
            .limit(SUMMARY_PAGE_SIZE)
        )
        async with self.engine.begin() as connection:
            await connection.execute(text("SET TRANSACTION ISOLATION LEVEL REPEATABLE READ READ ONLY"))
            session = (
                await connection.execute(select(SESSIONS).where(SESSIONS.c.app_id == app_id))
            ).mappings().one_or_none()
            if session is None or session["is_deleted"]:
                return SummaryHistory(0, None, None, [])
            saved_cursor = (
                (session["summary_through_at"], session["summary_through_id"])
                if session["summary_through_id"] is not None else None
            )
            # 较晚的并发请求可能已经覆盖当前请求之后的消息。
            cursor = saved_cursor if saved_cursor is not None and saved_cursor < before else None
            summary = session["summary"] if cursor is not None else None
            rows = []
            position = cursor
            while True:
                page = query.where(ORDER_KEY > tuple_(*position)) if position is not None else query
                batch = (await connection.execute(page)).mappings().all()
                for row in batch:
                    message = _context_message(row)
                    rows.append(SummaryRow(
                        message, row["context_task_id"] or row["legacy_task_id"], row["pending"],
                    ))
                if len(batch) < SUMMARY_PAGE_SIZE:
                    return SummaryHistory(session["version"], summary, cursor, rows)
                position = message_cursor(rows[-1].message)

    async def save_summary(
        self, app_id: int, version: int, previous: HistoryCursor | None, through: HistoryCursor, summary: str,
    ) -> bool:
        if not summary.strip() or (previous is not None and through <= previous):
            return False
        previous_at, previous_id = previous or (None, None)
        async with self.engine.begin() as connection:
            saved = await connection.scalar(
                update(SESSIONS).where(
                    SESSIONS.c.app_id == app_id, SESSIONS.c.version == version, SESSIONS.c.is_deleted.is_(False),
                    SESSIONS.c.summary_through_at.is_not_distinct_from(previous_at),
                    SESSIONS.c.summary_through_id.is_not_distinct_from(previous_id),
                ).values(
                    summary=summary, summary_through_at=through[0], summary_through_id=through[1],
                ).returning(SESSIONS.c.app_id)
            )
            return saved is not None

    async def snapshot(self, app_id: int) -> HistorySnapshot:
        async with self.engine.begin() as connection:
            await connection.execute(text("SET TRANSACTION ISOLATION LEVEL REPEATABLE READ READ ONLY"))
            version = await self._read_version(connection, app_id)
            cancelled = select(GENERATION_TASKS.c.task_id).where(
                GENERATION_TASKS.c.app_id == MESSAGES.c.app_id, GENERATION_TASKS.c.status == "cancelled",
                or_(
                    GENERATION_TASKS.c.user_message_id == MESSAGES.c.id,
                    GENERATION_TASKS.c.result_message_id == MESSAGES.c.id,
                ),
            ).exists()
            rows = (
                await connection.execute(
                    select(*CONTEXT_COLUMNS)
                    .where(ChatMessage.app_id == app_id, VISIBLE, ~cancelled)
                    .order_by(ChatMessage.created_at.desc(), ChatMessage.id.desc())
                    .limit(CONTEXT_MESSAGE_LIMIT)
                )
            ).mappings().all()
            return HistorySnapshot(version, [_context_message(row) for row in reversed(rows)])

    async def _read_version(self, connection: AsyncConnection, app_id: int) -> int:
        version = await connection.scalar(select(ChatSession.version).where(ChatSession.app_id == app_id))
        return version if version is not None else 0

    async def get_process_step_detail(self, app_id: int, message_id: int, step_id: str) -> dict | None:
        match = func.jsonb_path_query_first(
            MESSAGES.c.process_record,
            cast('strict $.items[*] ? (@.id == $id && @.hasDetail == true)', JSONPATH),
            cast({"id": step_id}, JSONB),
            True,
            type_=JSONB,
        )
        async with self.engine.connect() as connection:
            step = await connection.scalar(
                select(match).where(VISIBLE, MESSAGES.c.app_id == app_id, MESSAGES.c.id == message_id),
            )
        if isinstance(step, dict) and has_process_detail(step) and step.get("status") in STEP_STATUSES:
            return step
        return None

    async def app_page(
        self, app_id: int, page_size: int, before: datetime | None, before_id: int | None
    ) -> HistoryPage:
        filters = [VISIBLE, ChatMessage.app_id == app_id]
        cursor_filters = [] if before is None else [_cursor(before, before_id)]
        return await self._page(
            filters, cursor_filters, page_size, 0, "createTime", False, include_generation_task=True,
        )

    async def admin_page(
        self,
        *,
        page: int,
        page_size: int,
        message_id: int | None = None,
        app_id: int | None = None,
        user_id: int | None = None,
        message_type: MessageType | None = None,
        message: str | None = None,
        before: datetime | None = None,
        sort_field: str = "createTime",
        ascending: bool = False,
    ) -> HistoryPage:
        filters = [VISIBLE]
        for column, value in (
            (ChatMessage.id, message_id),
            (ChatMessage.app_id, app_id),
            (ChatMessage.user_id, user_id),
            (ChatMessage.message_type, message_type),
        ):
            if value is not None:
                filters.append(column == value)
        if message:
            filters.append(ChatMessage.message.icontains(message, autoescape=True))
        if before is not None:
            filters.append(_cursor(before, None))
        return await self._page(filters, [], page_size, (page - 1) * page_size, sort_field, ascending)

    async def _page(
        self,
        filters: list[ColumnElement[bool]],
        cursor_filters: list[ColumnElement[bool]],
        limit: int,
        offset: int,
        sort_field: str,
        ascending: bool,
        *,
        include_generation_task: bool = False,
    ) -> HistoryPage:
        rows_query = select(MESSAGES)
        if include_generation_task:
            rows_query = rows_query.outerjoin(
                GENERATION_TASKS,
                (GENERATION_TASKS.c.app_id == MESSAGES.c.app_id)
                & (GENERATION_TASKS.c.result_message_id == MESSAGES.c.id)
                & (MESSAGES.c.message_type == "ai"),
            ).add_columns(GENERATION_TASKS.c.task_id.label("generation_task_id"))
        column = SORT_COLUMNS[sort_field]
        order = [column.asc() if ascending else column.desc()]
        if sort_field != "id":
            order.append(ChatMessage.id.asc() if ascending else ChatMessage.id.desc())
        async with self.engine.begin() as connection:
            await connection.execute(text("SET TRANSACTION ISOLATION LEVEL REPEATABLE READ READ ONLY"))
            total = await connection.scalar(select(func.count()).select_from(MESSAGES).where(*filters))
            rows = (
                await connection.execute(
                    rows_query.where(*filters, *cursor_filters).order_by(*order).limit(limit).offset(offset)
                )
            ).mappings().all()
        return HistoryPage([HistoryMessage.model_validate(row) for row in rows], total)

    async def delete(self, app_id: int) -> int:
        async with self.engine.begin() as connection:
            session = await _lock_session(connection, app_id)
            if session["is_deleted"]:
                return session["version"]
            version = session["version"] + 1
            await connection.execute(
                update(MESSAGES).where(MESSAGES.c.app_id == app_id, VISIBLE)
                .values(is_deleted=True, updated_at=SHANGHAI_NOW)
            )
            await connection.execute(
                update(SESSIONS).where(SESSIONS.c.app_id == app_id)
                .values(is_deleted=True, version=version, summary=None, summary_through_at=None, summary_through_id=None)
            )
            return version

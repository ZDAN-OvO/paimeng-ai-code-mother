import logging
from uuid import UUID

from redis.exceptions import RedisError

from app.db.history_repository import (
    HistoryCursor, HistoryRepository, HistorySnapshot, MessageWrite, SummaryHistory, message_cursor,
)
from app.db.models import Attachments, GenerationStatus, HistoryMessage, MessageType, ProcessRecord
from app.memory.versioned_redis_memory import VersionedRedisMemory
from app.process_record import validate_process_record
from app.tools.sensitive_urls import SensitiveURLs

logger = logging.getLogger(__name__)


class HistoryService:
    def __init__(
        self, repository: HistoryRepository, memory: VersionedRedisMemory, *, sensitive_urls: SensitiveURLs | None = None,
    ):
        self.repository = repository
        self.memory = memory
        self.sensitive_urls = sensitive_urls or SensitiveURLs()

    async def append(
        self,
        app_id: int,
        user_id: int,
        message_type: MessageType,
        message: str,
        task_id: int | None = None,
        *,
        attachments: Attachments | None = None,
    ) -> HistoryMessage:
        result = await self.repository.append(
            app_id, user_id, message_type, self.sensitive_urls.redact(message), task_id, attachments=attachments,
        )
        return await self._cache_write(app_id, result)

    async def start_generation(
        self, app_id: int, user_id: int, task_id: UUID, content: str, *, attachments: Attachments | None = None,
    ) -> HistoryMessage:
        result = await self.repository.start_generation(
            app_id, user_id, task_id, self.sensitive_urls.redact(content), attachments=attachments,
        )
        return await self._cache_write(app_id, result)

    async def register_generation_user(
        self, app_id: int, user_id: int, task_id: UUID, content: str, *, attachments: Attachments | None = None,
    ) -> HistoryMessage:
        result = await self.repository.start_generation(
            app_id, user_id, task_id, content, allow_existing=True, attachments=attachments,
            redact_content=self.sensitive_urls.redact,
        )
        return await self._cache_write(app_id, result)

    async def commit_generation_result(
        self, app_id: int, task_id: UUID, status: GenerationStatus, content: str, build_result: dict | None,
        process_record: ProcessRecord | None = None,
    ) -> HistoryMessage:
        safe_process = self.sensitive_urls.redact_json(process_record)
        if safe_process is not None and safe_process != process_record:
            # 兼容旧候选的二次脱敏，同时保证实际入库结构仍符合预算与格式。
            validate_process_record(safe_process, status)
        result = await self.repository.commit_generation_result(
            app_id, task_id, status, self.sensitive_urls.redact(content),
            self.sensitive_urls.redact_json(build_result), safe_process,
        )
        if status == "cancelled":
            # 这个版本同时移除两条消息，不能通过增量追加推进 Redis 的版本。
            try:
                observed = await self.memory.observe(app_id)
                snapshot = await self.repository.snapshot(app_id)
                await self.memory.rebuild(app_id, observed, snapshot)
            except RedisError:
                logger.warning("取消任务后重建对话缓存失败，appId=%d", app_id)
            return result.message
        return await self._cache_write(app_id, result)

    async def _cache_write(self, app_id: int, result: MessageWrite) -> HistoryMessage:
        if result.previous_version is not None:
            try:
                await self.memory.append(app_id, result.previous_version, result.version, result.message)
            except RedisError:
                logger.warning("对话缓存追加失败，appId=%d", app_id)
        return result.message

    async def load_context(self, app_id: int) -> HistorySnapshot:
        try:
            observed = await self.memory.observe(app_id)
        except RedisError:
            logger.warning("对话缓存读取失败，appId=%d", app_id)
            return await self.repository.snapshot(app_id)

        if observed.messages is not None and observed.version is not None:
            version = await self.repository.version(app_id)
            if observed.version == str(version):
                return HistorySnapshot(version, observed.messages)

        snapshot = await self.repository.snapshot(app_id)
        try:
            await self.memory.rebuild(app_id, observed, snapshot)
        except RedisError:
            logger.warning("对话缓存重建失败，appId=%d", app_id)
        return snapshot

    async def load_summary_history(self, current: HistoryMessage) -> SummaryHistory:
        return await self.repository.summary_history(current.app_id, message_cursor(current))

    async def save_summary(
        self, app_id: int, snapshot: SummaryHistory, through: HistoryCursor, summary: str,
    ) -> bool:
        return await self.repository.save_summary(
            app_id, snapshot.version, snapshot.cursor, through, self.sensitive_urls.redact(summary),
        )

    async def delete(self, app_id: int) -> None:
        version = await self.repository.delete(app_id)
        try:
            observed = await self.memory.observe(app_id)
            await self.memory.rebuild(app_id, observed, HistorySnapshot(version, []))
        except RedisError:
            logger.warning("对话缓存清理失败，appId=%d", app_id)

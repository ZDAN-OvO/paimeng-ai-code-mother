import asyncio
from collections import OrderedDict
from collections.abc import Coroutine
from time import monotonic
from typing import Literal
from uuid import UUID

from app.builder.npm_builder import stop_task_containers


class RunHandle:
    def __init__(self, task_id: UUID, app_id: int | None = None):
        self.task_id = task_id
        self.app_id = app_id
        self.cancelled = asyncio.Event()
        self.worker: asyncio.Task | None = None
        self.containers_stopped: bool | None = None

    def start[T](self, work: Coroutine[None, None, T]) -> asyncio.Task[T]:
        worker = asyncio.create_task(work)
        self.worker = worker
        if self.cancelled.is_set():
            worker.cancel()
        return worker

    def stop(self) -> None:
        if self.cancelled.is_set():
            return
        self.cancelled.set()
        if self.worker is not None:
            self.worker.cancel()

    async def wait(self) -> None:
        if self.worker is not None:
            await asyncio.shield(asyncio.gather(self.worker, return_exceptions=True))

    async def clean_containers(self) -> bool:
        if self.containers_stopped is None:
            self.containers_stopped = await stop_task_containers(self.task_id)
        return self.containers_stopped


class RunRegistry:
    def __init__(self, *, ttl: float = 60, capacity: int = 4096):
        self.ttl = ttl
        self.capacity = capacity
        self.active: dict[UUID, RunHandle] = {}
        self.app_writers: set[int] = set()
        self._stops: OrderedDict[UUID, float] = OrderedDict()

    def _expire(self, now: float) -> None:
        while self._stops and next(iter(self._stops.values())) <= now:
            self._stops.popitem(last=False)

    def register(self, task_id: UUID, *, app_id: int | None = None) -> RunHandle | None:
        self._expire(monotonic())
        if task_id in self.active or task_id in self._stops or app_id in self.app_writers:
            return None
        handle = RunHandle(task_id, app_id)
        self.active[task_id] = handle
        if app_id is not None:
            self.app_writers.add(app_id)
        return handle

    def release(self, handle: RunHandle) -> None:
        if handle.cancelled.is_set():
            self._remember_stop(handle.task_id)
        del self.active[handle.task_id]
        if handle.app_id is not None:
            self.app_writers.remove(handle.app_id)

    def _remember_stop(self, task_id: UUID) -> None:
        now = monotonic()
        self._expire(now)
        self._stops[task_id] = now + self.ttl
        self._stops.move_to_end(task_id)
        if len(self._stops) > self.capacity:
            self._stops.popitem(last=False)

    async def cancel(self, task_id: UUID) -> Literal["stopped", "pending"]:
        self._remember_stop(task_id)
        if handle := self.active.get(task_id):
            handle.stop()
            return "pending"
        return "stopped" if await stop_task_containers(task_id) else "pending"

from datetime import datetime
from typing import Annotated, Literal, Self
from uuid import UUID

from pydantic import AfterValidator, BaseModel, ConfigDict, Field, JsonValue, StringConstraints, model_validator
from sqlalchemy import BigInteger, Boolean, ForeignKey, Identity, String, Text, Uuid, text
from sqlalchemy.dialects.postgresql import JSONB, TIMESTAMP
from sqlalchemy.orm import DeclarativeBase, Mapped, mapped_column

MessageType = Literal["user", "ai"]
GenerationStatus = Literal["success", "failed", "cancelled"]
ProcessRecord = dict[str, JsonValue]
MAX_BIGINT = 2**63 - 1


def _valid_image_id(value: str) -> str:
    if int(value) > MAX_BIGINT:
        raise ValueError("图片 ID 超出范围")
    return value


ImageID = Annotated[str, StringConstraints(strict=True, pattern=r"^[1-9][0-9]{0,18}$"), AfterValidator(_valid_image_id)]


class ImageReference(BaseModel):
    model_config = ConfigDict(extra="forbid", strict=True)

    id: ImageID
    url: str

    @model_validator(mode="after")
    def stable_url(self) -> Self:
        if self.url != f"/api/app/chat/images/{self.id}/content":
            raise ValueError("图片回显地址必须与图片 ID 对应")
        return self


class ImageAttachment(ImageReference):
    mimeType: Literal["image/png", "image/jpeg", "image/webp", "image/gif"]
    sizeBytes: Annotated[int, Field(gt=0, le=5 * 1024 * 1024)]
    width: Annotated[int, Field(gt=0, le=16_000)]
    height: Annotated[int, Field(gt=0, le=16_000)]

    @model_validator(mode="after")
    def valid_pixels(self) -> Self:
        if self.width * self.height > 40_000_000:
            raise ValueError("图片像素超出范围")
        return self


def _unique_images(images: list[ImageAttachment]) -> list[ImageAttachment]:
    if len({image.id for image in images}) != len(images):
        raise ValueError("图片 ID 重复")
    return images


Attachments = Annotated[list[ImageAttachment], Field(max_length=20), AfterValidator(_unique_images)]

SHANGHAI_NOW = text("date_trunc('second', statement_timestamp() AT TIME ZONE 'Asia/Shanghai')")


class Base(DeclarativeBase):
    pass


class ChatSession(Base):
    __tablename__ = "chat_sessions"

    app_id: Mapped[int] = mapped_column(BigInteger, primary_key=True, autoincrement=False)
    version: Mapped[int] = mapped_column(BigInteger, server_default=text("0"))
    is_deleted: Mapped[bool] = mapped_column(Boolean, server_default=text("false"))
    summary: Mapped[str | None] = mapped_column(Text)
    summary_through_at: Mapped[datetime | None] = mapped_column(TIMESTAMP(precision=0))
    summary_through_id: Mapped[int | None] = mapped_column(BigInteger)


class ChatMessage(Base):
    __tablename__ = "chat_messages"

    id: Mapped[int] = mapped_column(BigInteger, Identity(), primary_key=True)
    app_id: Mapped[int] = mapped_column(ForeignKey("chat_sessions.app_id"))
    user_id: Mapped[int] = mapped_column(BigInteger)
    task_id: Mapped[int | None] = mapped_column(BigInteger)
    message_type: Mapped[MessageType] = mapped_column(String(32))
    message: Mapped[str] = mapped_column(Text)
    process_record: Mapped[ProcessRecord | None] = mapped_column(JSONB(none_as_null=True))
    attachments: Mapped[list[dict[str, JsonValue]] | None] = mapped_column(JSONB(none_as_null=True))
    created_at: Mapped[datetime] = mapped_column(TIMESTAMP(precision=0), server_default=SHANGHAI_NOW)
    updated_at: Mapped[datetime] = mapped_column(TIMESTAMP(precision=0), server_default=SHANGHAI_NOW)
    is_deleted: Mapped[bool] = mapped_column(Boolean, server_default=text("false"))


class GenerationMessageTask(Base):
    __tablename__ = "generation_message_tasks"

    app_id: Mapped[int] = mapped_column(ForeignKey("chat_sessions.app_id"), primary_key=True, autoincrement=False)
    task_id: Mapped[UUID] = mapped_column(Uuid, primary_key=True)
    user_message_id: Mapped[int] = mapped_column(ForeignKey("chat_messages.id"), unique=True)
    result_message_id: Mapped[int | None] = mapped_column(ForeignKey("chat_messages.id"), unique=True)
    status: Mapped[GenerationStatus | None] = mapped_column(String(16))
    build_result: Mapped[dict | None] = mapped_column(JSONB(none_as_null=True))


class HistoryMessage(BaseModel):
    id: int
    app_id: int
    user_id: int
    message_type: MessageType
    message: str
    created_at: datetime
    updated_at: datetime
    is_deleted: bool
    generation_task_id: UUID | None = None
    process_record: ProcessRecord | None = None
    attachments: Attachments | list[ImageReference] | None = None

    def context_attachments(self) -> list[ImageReference] | None:
        return [
            ImageReference(id=image.id, url=image.url) for image in self.attachments
        ] if self.attachments else None

import json
from collections.abc import Iterable

from app.agent.responses import ResponsesModel, request_payload

MIN_IMAGE_TOKENS = 256
MAX_IMAGE_TOKENS = 2_048
MESSAGE_OVERHEAD = 8
REQUEST_OVERHEAD = 32
TOOL_PREVIEW_CHARS = 512
REREADABLE_TOOLS = {"readFile", "readDir", "fetchWebPage"}
OMITTED_RESULT = "较早的工具结果已省略。需要时请重新读取。"


class ContextBudgetError(RuntimeError):
    pass


def context_json(value: object) -> str:
    return json.dumps(value, ensure_ascii=False, separators=(",", ":"))


def estimate_image_tokens(width: int, height: int) -> int:
    # 依照图片尺寸预留视觉开销。网关的实际计费方式由实测校准。
    patches = ((width + 31) // 32) * ((height + 31) // 32)
    return min(MAX_IMAGE_TOKENS, max(MIN_IMAGE_TOKENS, patches * 2))


class RequestBudget:
    def __init__(
        self, model: ResponsesModel, context_tokens: int, output_tokens: int, tools: list[dict] | None,
        *, image_tokens: int = 0,
    ):
        self.model = model
        self.output_tokens = output_tokens
        # 输出预留只用于本地上下文裁剪，不作为模型请求的输入或输出上限。
        payload = request_payload(getattr(model, "model_name", ""), [], tools)
        self.input_tokens = context_tokens - output_tokens - image_tokens - REQUEST_OVERHEAD - self.tokens(payload)

    def tokens(self, value: object) -> int:
        return self.model.token_count(context_json(value))

    def item_tokens(self, item: dict) -> int:
        return self.tokens(item) + 1 + MESSAGE_OVERHEAD

    def fits(self, items: Iterable[dict]) -> bool:
        return sum(map(self.item_tokens, items)) <= self.input_tokens

    def fit_generation(
        self,
        items: list[dict],
        history: list[range],
        summary_index: int | None,
        tool_batches: list[range],
        repairs: list[int],
    ) -> list[dict]:
        costs = [self.item_tokens(item) for item in items]
        total = sum(costs)
        if total <= self.input_tokens:
            return items

        selected = items.copy()
        omitted: set[int] = set()

        def shorten(batch: range) -> None:
            nonlocal total
            rereadable = {
                items[i]["call_id"] for i in batch
                if items[i].get("type") == "function_call" and items[i].get("name") in REREADABLE_TOOLS
            }
            for i in batch:
                item = items[i]
                if item.get("type") != "function_call_output" or item["call_id"] not in rereadable:
                    continue
                prefix = item["output"][:TOOL_PREVIEW_CHARS]
                replacement = {**item, "output": " ".join(filter(None, (prefix, OMITTED_RESULT)))}
                cost = self.item_tokens(replacement)
                if cost < costs[i]:
                    selected[i] = replacement
                    total -= costs[i] - cost
                    costs[i] = cost
                    if total <= self.input_tokens:
                        return

        # 先缩短旧结果，再移出原文、旧诊断和完整工具批次。
        for batch in tool_batches[:-1]:
            shorten(batch)
            if total <= self.input_tokens:
                return selected

        def discard(group: range | list[int]) -> None:
            nonlocal total
            omitted.update(group)
            total -= sum(costs[i] for i in group)

        def retained() -> list[dict]:
            return [item for i, item in enumerate(selected) if i not in omitted]

        for group in [*history, *([index] for index in repairs[:-1]), *tool_batches[:-1]]:
            discard(group)
            if total <= self.input_tokens:
                return retained()
        if tool_batches:
            # 最新读取结果过长时先保留一段正文，必要时再移出整批。
            shorten(tool_batches[-1])
            if total <= self.input_tokens:
                return retained()
            discard(tool_batches[-1])
            if total <= self.input_tokens:
                return retained()
        if summary_index is not None:
            discard([summary_index])
            if total <= self.input_tokens:
                return retained()
        raise ContextBudgetError(
            "本轮请求、图片、长期记忆或最新诊断超出模型上下文预算，请缩短请求或减少图片后重试。"
        )

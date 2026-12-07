import json
import os
import socket

import pytest

from app.tools.external_tools import ExternalTools

pytestmark = pytest.mark.integration


@pytest.fixture
def tools(settings):
    url = os.getenv("PAIMENG_TEST_SEARXNG_URL")
    if not url:
        pytest.skip("需要设置 PAIMENG_TEST_SEARXNG_URL 指向本地验收实例")
    return ExternalTools(settings.model_copy(update={"searxng_base_url": url}))


async def test_running_service(tools):
    result = await tools.call("searchWeb", '{"query":"OpenAI","maxResults":5}')

    assert not result.is_error, result.message
    rows = json.loads(result.output)["results"]
    assert 1 <= len(rows) <= 5
    assert all(row["title"] and row["url"].startswith(("http://", "https://")) for row in rows)


async def test_stopped_service_soft_degrades(settings):
    # 保持端口被占用但不监听，真实 CLI 或其他测试无法抢先启动此地址。
    with socket.socket() as stopped:
        stopped.bind(("127.0.0.1", 0))
        url = f"http://127.0.0.1:{stopped.getsockname()[1]}"
        tools = ExternalTools(settings.model_copy(update={"searxng_base_url": url}))
        result = await tools.call("searchWeb", '{"query":"OpenAI"}')

    assert result.is_error
    assert result.message == "无法连接外部服务"
    assert "请根据已有信息继续生成" in result.output

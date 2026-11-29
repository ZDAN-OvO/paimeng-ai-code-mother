import json
from urllib.parse import quote
from uuid import uuid4

import httpx
import pytest
from pydantic import SecretStr

from app.builder.npm_builder import MAX_LOG_LINE_BYTES, _CommandLog
from app.tools.image_publisher import ImageAttachmentClient, ImageCallbackError, ImageExecution
from app.tools.sensitive_urls import REDACTED, SensitiveStream, SensitiveURLs

PRIVATE = "https://private.example/object?testsig=mock-private-value"


@pytest.fixture
def execution():
    return ImageExecution(123, uuid4(), SecretStr("lease-fixture"))


@pytest.mark.parametrize("rows", [
    [],
    [{"id": 12, "inputImageUrl": PRIVATE}],
    [{"id": "12", "inputImageUrl": PRIVATE}, {"id": "12", "inputImageUrl": PRIVATE}],
    [{"id": "13", "inputImageUrl": PRIVATE}],
    [{"id": "12", "inputImageUrl": "/api/app/chat/images/12/content"}],
    [{"id": "12", "inputImageUrl": "data:image/png;base64,AAAA"}],
])
async def test_sign_rejects_mismatched_or_unsupported_callback(settings, execution, rows):
    client = ImageAttachmentClient(settings, transport=httpx.MockTransport(
        lambda _: httpx.Response(200, json={"images": rows}),
    ))
    with pytest.raises(ImageCallbackError, match="图片服务返回的签名与本轮附件不一致") as error:
        await client.sign(execution, ["12"])
    assert PRIVATE not in str(error.value)


async def test_signature_order_matches_input_and_does_not_follow_redirects(settings, execution):
    calls = []

    def reply(request):
        calls.append(request)
        body = json.loads(request.content)
        assert body["imageIds"] == ["12", "13"]
        assert body["executionToken"] == "lease-fixture"
        if len(calls) == 1:
            return httpx.Response(200, json={"images": [
                {"id": "13", "inputImageUrl": PRIVATE + "-13"},
                {"id": "12", "inputImageUrl": PRIVATE + "-12"},
            ]})
        return httpx.Response(307, headers={"Location": "https://other.example/"}, text=PRIVATE)

    client = ImageAttachmentClient(settings, transport=httpx.MockTransport(reply))
    assert await client.sign(execution, ["12", "13"]) == [PRIVATE + "-12", PRIVATE + "-13"]
    with pytest.raises(ImageCallbackError, match="图片服务暂不可用"):
        await client.sign(execution, ["12", "13"])
    assert len(calls) == 2


@pytest.mark.parametrize("status", [200, 401, 409])
async def test_publish_refuses_to_forward_sensitive_response(settings, execution, status):
    urls = SensitiveURLs()
    urls.register(PRIVATE)
    requests = []

    def reply(request):
        requests.append(request)
        assert request.url.path.endswith("/12/reserve-public")
        return httpx.Response(status, json={"publicUrl": PRIVATE})

    client = ImageAttachmentClient(settings, transport=httpx.MockTransport(reply))
    invalid_id = await client.publish(execution, '{"imageId":12}', urls)
    assert invalid_id.is_error and requests == []
    invalid_url = await client.publish(execution, '{"imageId":"12"}', urls)
    assert invalid_url.is_error and len(requests) == 1
    assert "mock-private-value" not in invalid_url.output


def test_nested_json_is_checked_and_cleaned():
    urls = SensitiveURLs("private-fixture")
    payload = {"list": ["正常", {"unsafe": r"\u002fapi\u002fapp/chat/images/12/content"}], PRIVATE: "不保留"}
    urls.register(PRIVATE)
    assert urls.contains_json(payload)
    assert urls.redact_json(payload) == {"list": ["正常", {"unsafe": REDACTED}]}


@pytest.mark.parametrize("source", [
    PRIVATE, quote(PRIVATE, safe=""), r"https:\2f \2f private.example/object?testsig=mock-private-value",
    "https://fixture.test/p?x=y&amp;q-signature=mock-private-value",
    "/api/app/chat/images/123/content",
])
def test_stream_never_emits_sensitive_text_at_any_fragment_boundary(source):
    urls = SensitiveURLs()
    urls.register(PRIVATE)
    for split in range(len(source) + 1):
        stream = SensitiveStream(urls)
        assert stream.push("可见正文 ") == "可见正文 "
        assert not stream.push(source[:split])
        assert not stream.push(source[split:])
        assert stream.finish() == REDACTED
    stream = SensitiveStream(urls)
    assert stream.push("A normal ") == "A normal "
    assert stream.push("sentence.") == ""
    assert stream.finish() == "sentence."


def test_build_log_redacts_split_lines_before_truncation():
    urls = SensitiveURLs()
    urls.register(PRIVATE)
    log = _CommandLog(urls)
    encoded = PRIVATE.encode()
    log.push(b"error: synthetic diagnostic " + encoded[:17])
    log.push(encoded[17:] + b"\n")
    log.push(b"x" * (MAX_LOG_LINE_BYTES + 1))
    log.push(encoded + b"\nerror: next diagnostic\n")
    assert PRIVATE not in log.excerpt()
    assert log.tail[0] == f"error: synthetic diagnostic {REDACTED}"
    assert log.tail[-1] == "error: next diagnostic"

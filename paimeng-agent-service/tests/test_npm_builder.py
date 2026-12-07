import csv

import pytest

from app.builder.npm_builder import _mount


def _staging_workspace(tmp_path):
    root = tmp_path / "workspace"
    staging = root / "code_staging"
    workspace = staging / "vue_project_9" / "task"
    workspace.mkdir(parents=True)
    return root, staging, workspace


def test_mount_maps_container_staging_to_docker_desktop_host_path(tmp_path, monkeypatch):
    root, _, workspace = _staging_workspace(tmp_path)
    monkeypatch.setenv("PAIMENG_WORKSPACE_ROOT", str(root))
    monkeypatch.setenv("PAIMENG_DOCKER_STAGING_HOST", r"C:\Users\fixture\paimeng\tmp\code_staging")

    fields = next(csv.reader([_mount(workspace)]))

    assert fields == [
        "type=bind",
        "source=C:/Users/fixture/paimeng/tmp/code_staging/vue_project_9/task",
        "target=/workspace",
    ]


def test_mount_rejects_the_staging_root_itself(tmp_path, monkeypatch):
    root, staging, _ = _staging_workspace(tmp_path)
    monkeypatch.setenv("PAIMENG_WORKSPACE_ROOT", str(root))
    monkeypatch.setenv("PAIMENG_DOCKER_STAGING_HOST", r"C:\Users\fixture\paimeng\tmp\code_staging")

    with pytest.raises(ValueError, match="本轮临时目录"):
        _mount(staging)


def test_build_audit_normalizes_across_chunks_keeps_long_lines_and_redacts_continuations():
    from app.builder.audit_log import BuildAuditLog
    from app.builder.npm_builder import _CommandLog
    from app.tools.sensitive_urls import REDACTED, SensitiveURLs

    audit = BuildAuditLog(SensitiveURLs())
    excerpt = _CommandLog()
    old_line = ("字" * 4000 + "\n").encode()
    for chunk in (
        b"known first line\n", old_line,
        b"/api/app/chat/ima" + bytes([27]) + b"[", b"0mg", b"es/42/content\n",
        b"continuation: /api/app/chat/im" + bytes([92]), b"\nages/42/content\n",
        b"control:" + bytes([0, 1]) + b"\tlast\n",
    ):
        audit.push(chunk)
        excerpt.push(chunk)
    detail = audit.detail("build")
    assert detail["truncated"] is False
    assert detail["log"].startswith("known first line\n" + "字" * 4000)
    assert detail["log"].count(REDACTED) == 2 and "/api/app/chat" not in detail["log"]
    assert "control:␀␁\tlast" in detail["log"]
    old = excerpt.excerpt()
    assert "字" not in old and "known first line" in old and len(old) <= 4_000


def test_build_audit_keeps_utf8_head_and_tail_after_redaction():
    from app.builder.audit_log import LOG_CUT, BuildAuditLog
    from app.process_record import MAX_AUDIT_BUILD_LOG_BYTES
    from app.tools.sensitive_urls import SensitiveURLs

    data = (
        "可见开头\n" + "字" * 34_125 + " /api/app/chat/images/42/content\n"
        + "中" * 120_000 + " /api/app/chat/images/43/content " + "尾" * 30_000 + "\n可见结尾"
    ).encode()
    audit = BuildAuditLog(SensitiveURLs())
    for index in range(0, len(data), 4093):
        audit.push(data[index:index + 4093])
    detail = audit.detail("build")
    log = detail["log"]
    assert detail["truncated"] and log.startswith("可见开头") and log.endswith("可见结尾")
    assert LOG_CUT in log and MAX_AUDIT_BUILD_LOG_BYTES - 6 <= len(log.encode()) <= MAX_AUDIT_BUILD_LOG_BYTES
    assert "/api/app/chat" not in log and "/content" not in log and "\ufffd" not in log


def test_build_audit_marks_unsafe_oversize_tail_and_resumes_after_unambiguous_boundary():
    from app.builder.audit_log import MAX_PENDING_CHARS, BuildAuditLog
    from app.tools.sensitive_urls import SensitiveURLs
    from app.tools.tool_output import UNSAFE_TAIL

    audit = BuildAuditLog(SensitiveURLs())
    audit.push(b"first line\n/api/app/chat/ima" + b"x" * MAX_PENDING_CHARS)
    audit.push(b"ges/42/content\nresume: safe output\n")
    detail = audit.detail("build")
    assert detail["truncated"]
    assert detail["log"] == "first line\n" + UNSAFE_TAIL + "\n" + "resume: safe output\n"


def test_build_audit_waits_for_next_command_when_discarded_escapes_cannot_be_closed():
    from app.builder.audit_log import MAX_PENDING_CHARS, BuildAuditLog
    from app.tools.sensitive_urls import SensitiveURLs
    from app.tools.tool_output import UNSAFE_TAIL

    audit = BuildAuditLog(SensitiveURLs())
    audit.push(b"first line\n/api/app/chat/ima%1B]0;" + b"x" * MAX_PENDING_CHARS)
    audit.push(b"continued ! segment %07ges/42/content\n")
    audit.command_boundary()
    audit.push(b"next command output\n")
    detail = audit.detail("build")
    assert detail["truncated"]
    assert detail["log"] == "first line\n" + UNSAFE_TAIL + "\n" + "next command output\n"


@pytest.mark.parametrize("cause", ["missing-dist", "workspace", "oserror", "command-timeout", "install-deadline"])
async def test_builder_preserves_prior_command_output_at_every_failure_exit(tmp_path, monkeypatch, cause):
    from app.builder import npm_builder as builder_module
    from app.builder.audit_log import BuildAuditLog
    from app.builder.npm_builder import NpmBuilder
    from app.tools.sensitive_urls import SensitiveURLs
    from app.tools.workspace_tools import WorkspaceError

    (tmp_path / "package.json").write_text("{}", encoding="utf-8")
    containers = {}
    work_error = WorkspaceError("扫描失败")
    io_error = OSError("文件系统失败")

    async def docker(arguments, log):
        action = arguments[0]
        if action == "create":
            name = arguments[arguments.index("--name") + 1]
            containers[name] = " ".join(arguments[-5:])
        elif action == "start":
            command = containers[arguments[-1]]
            if "install" in command:
                log.push(b"prior install output\n")
                if cause == "command-timeout":
                    log.push(b"/api/app/chat/im")
                    raise TimeoutError
            elif "rebuild" in command:
                log.push(b"prior rebuild output\n")
            else:
                log.push(b"prior build output\n")
        return 0

    scans = 0
    def scan(_root):
        nonlocal scans
        scans += 1
        if scans == 2 and cause in ["workspace", "oserror"]:
            raise work_error if cause == "workspace" else io_error

    monkeypatch.setattr(builder_module, "_docker", docker)
    monkeypatch.setattr(builder_module, "scan_workspace", scan)
    if cause == "install-deadline":
        ticks = iter([0, 1_000])
        monkeypatch.setattr(builder_module, "monotonic", lambda: next(ticks))
    audit = BuildAuditLog(SensitiveURLs())
    builder = NpmBuilder()
    if cause in ["workspace", "oserror"]:
        expected = work_error if cause == "workspace" else io_error
        with pytest.raises(type(expected)) as captured:
            await builder.build(tmp_path, audit)
        assert captured.value is expected
        expected_reason = str(expected)
    else:
        result = await builder.build(tmp_path, audit)
        assert not result.success
        expected_reason = "缺少" if cause == "missing-dist" else "超过"
        if cause == "missing-dist":
            expected_reason = "dist/index.html"
    detail = audit.detail(audit.stage)
    assert "prior install output" in detail["log"] and expected_reason in detail["log"]
    assert "/api/app/chat/im" not in detail["log"]
    if cause == "missing-dist":
        assert "prior rebuild output" in detail["log"] and "prior build output" in detail["log"]

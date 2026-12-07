import json
import os
import subprocess
from uuid import uuid4

import pytest

from app.tools.sensitive_urls import REDACTED
from app.tools.static_validator import validate_static
from app.tools.workspace_tools import WorkspaceError, WorkspaceTools, generation_workspace, resolve_safe_path, scan_workspace


def test_html_tools_only_accept_root_index_and_count_successful_mutations(tmp_path):
    tools = WorkspaceTools(tmp_path, "html")
    assert {schema["name"] for schema in tools.schemas()} == {"writeFile", "readFile", "modifyFile", "exit"}
    assert tools.call("readDir", "{}").is_error
    assert tools.call("deleteFile", '{"relativeFilePath":"index.html"}').is_error
    assert tools.call("writeFile", '{"relativeFilePath":"assets/index.html","content":"页面"}').is_error
    assert tools.call("readFile", '{"relativeFilePath":"secret.txt"}').is_error
    assert tools.call("modifyFile", '{"relativeFilePath":"style.css","oldContent":"a","newContent":"b"}').is_error
    assert tools.file_mutation_count == 0
    assert not tools.call("writeFile", '{"relativeFilePath":"./index.html","content":"页面"}').is_error
    assert tools.call("readFile", '{"relativeFilePath":"index.html"}').output == "页面"
    assert not tools.call("modifyFile", '{"relativeFilePath":"index.html","oldContent":"页面","newContent":"首页"}').is_error
    assert tools.file_mutation_count == 2


@pytest.mark.parametrize("source", [
    "https://example.test/api/app/chat/images/12/content",
    "https://private-example.cos.ap-shanghai.myqcloud.com/photo",
    "https://example.test/image?q-signature=test",
    r"https:\/\/example.test\/chat-attachments\/2026\/photo.png",
])
def test_static_artifact_rejects_private_image_urls_in_text(tmp_path, source):
    (tmp_path / "index.html").write_text("<p>首页</p>", encoding="utf-8")
    (tmp_path / "assets.json").write_text(source, encoding="utf-8")
    with pytest.raises(WorkspaceError, match="私有图片地址"):
        validate_static(tmp_path, "multi_file", "private-example")


@pytest.mark.parametrize("name", [
    "../outside.txt", r"folder\..\file.txt", "/etc/passwd", r"C:\data\file.txt",
    "C:file.txt", r"\\example\share", r"\absolute", "file.txt:stream", "NUL.txt", "file.txt.",
])
def test_workspace_rejects_paths_outside_or_aliased_by_windows(tmp_path, name):
    with pytest.raises(WorkspaceError):
        resolve_safe_path(tmp_path, name)


def _directory_link(link, target):
    if os.name == "nt":
        command = ["cmd.exe", "/c", "mklink", "/J", str(link), str(target)]
        subprocess.run(command, check=True, capture_output=True)
        assert link.is_junction()
    else:
        link.symlink_to(target, target_is_directory=True)
        assert link.is_symlink()


def test_outside_link_is_rejected_by_tools_and_artifact_scan(tmp_path):
    workspace = tmp_path / "workspace"
    workspace.mkdir()
    outside = tmp_path / "outside"
    outside.mkdir()
    (outside / "hidden.txt").write_text("fixture", encoding="utf-8")
    _directory_link(workspace / "escape", outside)

    with pytest.raises(WorkspaceError, match="指向本轮临时目录外"):
        resolve_safe_path(workspace, "escape/hidden.txt")
    with pytest.raises(WorkspaceError, match="指向本轮临时目录外"):
        scan_workspace(workspace)


def test_windows_junction_or_symlink_cannot_replace_staging_root(tmp_path):
    external = tmp_path / "external"
    external.mkdir()
    _directory_link(tmp_path / "code_staging", external)
    task = uuid4()
    (external / "html_123" / str(task)).mkdir(parents=True)
    with pytest.raises(WorkspaceError):
        generation_workspace(tmp_path, "html", 123, task)


def test_file_symlink_does_not_expose_its_external_target(tmp_path):
    external = tmp_path / "outside.txt"
    external.write_text("host file", encoding="utf-8")
    workspace = tmp_path / "staging"
    workspace.mkdir()
    try:
        (workspace / "link.txt").symlink_to(external)
    except OSError as exc:
        if getattr(exc, "winerror", None) == 1314:
            pytest.skip("Windows 当前用户无符号链接创建权限")
        raise

    with pytest.raises(WorkspaceError, match="指向本轮临时目录外"):
        scan_workspace(workspace)
    tools = WorkspaceTools(workspace)
    assert tools.call("writeFile", '{"relativeFilePath":"link.txt","content":"changed"}').is_error
    assert external.read_text(encoding="utf-8") == "host file"


def test_tools_validate_args_protect_core_and_filter_read_dir(tmp_path):
    tools = WorkspaceTools(tmp_path)
    core = tmp_path / "src" / "App.vue"
    core.parent.mkdir()
    core.write_text("原始内容", encoding="utf-8")
    (tmp_path / "node_modules").mkdir()
    (tmp_path / "node_modules" / "ignored.js").touch()
    assert tools.call("deleteFile", json.dumps({"relativeFilePath": "src/App.vue"})).is_error
    assert tools.call("readFile", '{"relativeFilePath":false}').is_error
    assert tools.call("writeFile", '{"relativeFilePath":"new.html","content":"</think>foo"}').is_error
    assert tools.call("readFile", '{"relativeFilePath":"src/App.vue"}').output == "原始内容"
    listing = tools.call("readDir", "{}").output
    assert "src/App.vue" in listing and "ignored.js" not in listing
    assert not (tmp_path / "new.html").exists()


def test_workspace_refuses_hardlink_to_host_file(tmp_path):
    outside = tmp_path / "outside.txt"
    outside.write_text("outside", encoding="utf-8")
    workspace = tmp_path / "staging"
    workspace.mkdir()
    (workspace / "alias.txt").hardlink_to(outside)
    with pytest.raises(WorkspaceError, match="硬链接"):
        scan_workspace(workspace)
    with pytest.raises(WorkspaceError, match="硬链接"):
        resolve_safe_path(workspace, "alias.txt")


def test_scan_accepts_hardlinks_only_when_all_names_are_in_the_workspace(tmp_path):
    workspace = tmp_path / "staging"
    workspace.mkdir()
    original = workspace / "project.bin"
    original.touch()
    (workspace / "dependency.bin").hardlink_to(original)
    scan_workspace(workspace)

    (tmp_path / "outside.bin").hardlink_to(original)
    with pytest.raises(WorkspaceError, match="目录外的硬链接"):
        scan_workspace(workspace)


def test_read_file_redacts_before_the_original_read_boundary(tmp_path):
    from app.tools.workspace_tools import MAX_TOOL_OUTPUT, WorkspaceTools

    path = tmp_path / "sample.js"
    path.write_text("a " * 11992 + "/api/app/chat/images/42/content", encoding="utf-8")
    output = WorkspaceTools(tmp_path).call("readFile", '{"relativeFilePath":"sample.js"}').output
    assert "/api/app/chat" not in output
    assert len(output) <= MAX_TOOL_OUTPUT


@pytest.mark.parametrize("private_path", [
    "/api/app/chat/ima" + chr(92) + "\nges/42/content",
    r"/api/app/chat/\69 mages/42/content",
    r"/api/app/chat/\69" + "\fmages/42/content",
    r"/api/app/chat/ima\u001b[0mges/42/content",
])
def test_read_file_normalizes_display_without_decoding_source(tmp_path, private_path):
    literal = r"const sample = '\x41';"
    prefix = literal + "\n" + "a " * 11980
    (tmp_path / "source.js").write_bytes((prefix + private_path).encode())
    result = WorkspaceTools(tmp_path).call("readFile", '{"relativeFilePath":"source.js"}')
    assert not result.is_error and result.output_format == "code"
    assert result.output.startswith(literal + "\n")
    assert "/api/app/chat/" not in result.output and REDACTED in result.output
    assert "\x1b" not in result.output and "\x0c" not in result.output


def test_read_file_replaces_unclosed_tail_at_the_probe_budget(tmp_path):
    from app.tools.tool_output import UNSAFE_TAIL
    from app.tools.workspace_tools import FILE_PROBE_BYTES, MAX_TOOL_OUTPUT

    content = "x " * 11990 + r"/api/app/chat/\69 " + "a" * (FILE_PROBE_BYTES + 1) + "/42/content"
    (tmp_path / "large.js").write_text(content, encoding="utf-8")
    result = WorkspaceTools(tmp_path).call("readFile", '{"relativeFilePath":"large.js"}')
    assert result.truncated and len(result.output) <= MAX_TOOL_OUTPUT
    assert result.output.endswith(UNSAFE_TAIL)
    assert "/api/app/chat/" not in result.output and "/42/content" not in result.output


def test_read_dir_cuts_only_between_visible_entries(tmp_path, monkeypatch):
    from app.tools.tool_output import OUTPUT_CUT

    monkeypatch.setattr("app.tools.workspace_tools.MAX_TOOL_OUTPUT", 35)
    for name in ["a" * 12, "b" * 12, "c" * 12]:
        (tmp_path / name).touch()
    result = WorkspaceTools(tmp_path).call("readDir", "{}")
    assert result.output == "项目目录结构：\n" + "a" * 12 + OUTPUT_CUT
    assert result.truncated and len(result.output) <= 35

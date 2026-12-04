import os
import subprocess

import pytest

from app.builder.fixed_npm import FixedBuildError
from app.builder.prepare_legacy_vue import ProxyEnvironment, prepare_legacy_vue


@pytest.mark.parametrize("path,data,error", [
    (".env.test", b"synthetic only", "LEGACY_VUE_PROTECTED_PATH"),
    ("coverage/index.html", b"synthetic only", "LEGACY_VUE_PROTECTED_PATH"),
    ("main.js", b"const demo = 'http://signed.invalid/file?q-signature=synthetic'", "LEGACY_VUE_PROTECTED_CONTENT"),
    ("main.js", b"const password = 'synthetic-example'", "LEGACY_VUE_PROTECTED_CONTENT"),
    ("dist", b"not a directory", "LEGACY_VUE_PROTECTED_PATH"),
])
async def test_legacy_vue_refuses_unsafe_source_before_container(tmp_path, path, data, error):
    source = tmp_path / "source"
    source.mkdir()
    (source / "package.json").write_bytes(b"{}")
    bad_file = source / path
    bad_file.parent.mkdir(parents=True, exist_ok=True)
    bad_file.write_bytes(data)
    with pytest.raises(FixedBuildError, match=error):
        await prepare_legacy_vue("123", source, tmp_path / "123", ProxyEnvironment(None, None, None))
    assert bad_file.read_bytes() == data
    assert not (tmp_path / "123").exists()


async def test_legacy_vue_rejects_hardlink_and_never_writes_inside_source(tmp_path):
    source = tmp_path / "source"
    source.mkdir()
    project = source / "package.json"
    project.write_bytes(b"{}")
    os.link(project, source / "linked.json")
    settings = ProxyEnvironment(None, None, None)
    with pytest.raises(FixedBuildError, match="LEGACY_VUE_UNSAFE_ENTRY"):
        await prepare_legacy_vue("123", source, tmp_path / "123", settings)
    with pytest.raises(FixedBuildError, match="LEGACY_VUE_UNSAFE_OUTPUT"):
        await prepare_legacy_vue("123", source, source / "123", settings)
    assert not (source / "123").exists()
    assert not (tmp_path / "123").exists()


async def test_legacy_vue_rejects_links_even_at_excluded_directories(tmp_path):
    source = tmp_path / "source"
    source.mkdir()
    (source / "package.json").write_bytes(b"{}")
    if os.name == "nt":
        subprocess.run(["cmd.exe", "/c", "mklink", "/J", str(source / "dist"), str(tmp_path)],
                       check=True, capture_output=True)
    else:
        (source / "dist").symlink_to(tmp_path, target_is_directory=True)
    with pytest.raises(FixedBuildError, match="LEGACY_VUE_UNSAFE_ENTRY"):
        await prepare_legacy_vue("123", source, tmp_path / "123", ProxyEnvironment(None, None, None))
    assert not (tmp_path / "123").exists()

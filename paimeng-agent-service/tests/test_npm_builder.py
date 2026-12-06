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

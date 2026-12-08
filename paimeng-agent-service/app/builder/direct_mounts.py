import csv
import io
import os
import re
import shutil
import stat
import subprocess
from pathlib import Path, PureWindowsPath

from app.tools.workspace_paths import WorkspaceError, checked_info, private_name, safe_parts, workspace_entries

NODE_UID = 1000
NODE_GID = 1000


def host_source(workspace: Path, path: Path) -> str:
    host_output = os.environ.get("PAIMENG_DOCKER_OUTPUT_HOST")
    if not host_output:
        return str(path)
    root = Path(os.environ.get("PAIMENG_WORKSPACE_ROOT", "")).resolve(strict=True) / "code_output"
    relative = workspace.resolve(strict=True).relative_to(root) if workspace.is_relative_to(root) else None
    host = PureWindowsPath(host_output)
    if (
        not (host.is_absolute() or Path(host_output).is_absolute()) or relative is None or len(relative.parts) != 1
        or re.fullmatch(r"vue_project_[1-9][0-9]*", relative.name) is None
    ):
        raise WorkspaceError("构建容器只能映射单个 Vue 应用工作目录")
    return host.joinpath(*relative.parts, *path.relative_to(workspace).parts).as_posix()


def bind(workspace: Path, source: Path, target: str, *, writable: bool = False) -> list[str]:
    fields = ["type=bind", f"source={host_source(workspace, source)}", f"target={target}"]
    if not writable:
        fields.append("readonly")
    result = io.StringIO()
    csv.writer(result, lineterminator="").writerow(fields)
    return ["--mount", result.getvalue()]


def prepare(workspace: Path) -> list[str]:
    # 删除旧产物和依赖前由调用方完成持久失效，阻断旧缓存或旧产物参与本轮校验。
    for name in ("node_modules", "dist"):
        directory = workspace / name
        if os.path.lexists(directory):
            if not stat.S_ISDIR(checked_info(directory).st_mode):
                raise WorkspaceError(f"{name} 必须是普通目录")
            shutil.rmtree(directory)
        directory.mkdir()
        if os.name == "posix" and os.geteuid() == 0:
            os.chown(directory, NODE_UID, NODE_GID)

    permissions = set()
    masks = ["--tmpfs", "/workspace/.git:ro,nosuid,nodev,noexec,mode=0555"]
    mask = workspace / ".git" / "paimeng-empty"
    for _, path, _ in workspace_entries(workspace, source=True, vue=True):
        permissions.add((path, "r"))
        permissions.update((parent, "rx") for parent in path.parents if parent.is_relative_to(workspace))
    for directory, folders, names in workspace.walk(follow_symlinks=False):
        for name in folders + names:
            path = directory / name
            if path in (workspace / ".git", workspace / "node_modules", workspace / "dist") or private_name(name):
                if name in folders:
                    folders.remove(name)
                if not private_name(name):
                    continue
                relative = path.relative_to(workspace).as_posix()
                safe_parts(relative)
                if stat.S_ISDIR(checked_info(path).st_mode):
                    masks.extend(["--tmpfs", f"/workspace/{relative}:ro,nosuid,nodev,noexec,mode=0555"])
                else:
                    if not os.path.lexists(mask):
                        mask.touch(exist_ok=False)
                        mask.chmod(0o444)
                    if checked_info(mask, regular_only=True).st_size != 0:
                        raise WorkspaceError("私密文件的容器遮蔽入口无效")
                    masks.extend(bind(workspace, mask, f"/workspace/{relative}"))

    if os.name == "posix" and os.geteuid() == 0:
        for path, access in sorted(permissions):
            info = checked_info(path)
            shift = 6 if info.st_uid == NODE_UID else 3 if info.st_gid == NODE_GID else 0
            required = 5 if access == "rx" else 4
            if (info.st_mode >> shift) & required == required:
                continue
            try:
                subprocess.run(
                    ["setfacl", "-m", f"u:{NODE_UID}:{access}", "--", str(path)],
                    check=True, timeout=5, stdout=subprocess.DEVNULL, stderr=subprocess.DEVNULL,
                )
            except (OSError, subprocess.SubprocessError):
                raise WorkspaceError("无法仅为构建用户授予源码读取权限") from None
    return masks

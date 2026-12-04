import asyncio
import hashlib
import ipaddress
import json
import re
from collections.abc import Awaitable, Callable
from dataclasses import dataclass
from pathlib import Path
from time import monotonic
from typing import Protocol
from urllib.parse import urlsplit
from uuid import UUID

from app.builder.npm_builder import (
    BUILD_CONTAINER_PREFIX, BUILD_TIMEOUT, INSTALL_TIMEOUT, _docker_output, _run_container,
)
from app.tools.workspace_tools import scan_workspace

REGISTRY = "https://registry.npmjs.org"
_PACKAGE_NAME = r"(?:@[a-z0-9][a-z0-9._-]*/)?[a-z0-9][a-z0-9._-]*"
_NAME = re.compile(_PACKAGE_NAME)
_TARBALL = re.compile(rf"/{_PACKAGE_NAME}/-/[a-zA-Z0-9._+-]+\.tgz")
_RANGE = re.compile(r"[a-zA-Z0-9*~^<>=.][a-zA-Z0-9*~^<>=. |+\t-]*")
_DOCKER_NAME = re.compile(r"[a-zA-Z0-9][a-zA-Z0-9_.-]*")
_DNS_NAME = re.compile(r"[a-z0-9][a-z0-9-]{0,62}")
_DEPENDENCIES = ("dependencies", "devDependencies", "optionalDependencies", "peerDependencies")
_NPM_FLAGS = ("--ignore-scripts", "--no-audit", "--no-fund", "--no-update-notifier",
              "--fetch-retries=0", "--replace-registry-host=npmjs",
              "--userconfig=/tmp/paimeng-npm-user", "--globalconfig=/tmp/paimeng-npm-global")


class FixedBuildError(Exception):
    def __init__(self, code: str):
        super().__init__(code)
        self.code = code


class NpmProxySettings(Protocol):
    @property
    def paimeng_npm_build_network(self) -> str | None: ...

    @property
    def paimeng_npm_proxy_container(self) -> str | None: ...

    @property
    def paimeng_npm_proxy_url(self) -> str | None: ...


@dataclass(frozen=True)
class NpmProxy:
    network: str
    origin: str
    host_entry: str

    @classmethod
    async def discover(cls, settings: NpmProxySettings) -> "NpmProxy":
        network = settings.paimeng_npm_build_network or ""
        container = settings.paimeng_npm_proxy_container or ""
        origin = (settings.paimeng_npm_proxy_url or "").rstrip("/")
        try:
            url = urlsplit(origin)
            if (
                not _DOCKER_NAME.fullmatch(network) or not _DOCKER_NAME.fullmatch(container)
                or url.scheme != "http" or not _DNS_NAME.fullmatch(url.hostname or "")
                or origin != f"http://{url.hostname}:{url.port}" or url.port is None
            ):
                raise ValueError
            buffer = bytearray()
            async with asyncio.timeout(5):
                result = await _docker_output(
                    ["network", "inspect", "--format", "{{json .}}", network], buffer.extend,
                )
            if result != 0:
                raise ValueError
            inspected = json.loads(buffer)
            if (
                inspected["Driver"] != "bridge" or inspected["Internal"] is not True or inspected["EnableIPv6"]
                or inspected["Options"].get("com.docker.network.bridge.gateway_mode_ipv4") != "isolated"
            ):
                raise ValueError
            targets = []
            for endpoint in inspected["Containers"].values():
                if endpoint["Name"] == container:
                    targets.append(ipaddress.IPv4Interface(endpoint["IPv4Address"]).ip)
                elif not endpoint["Name"].startswith(BUILD_CONTAINER_PREFIX):
                    raise ValueError
            if len(targets) != 1:
                raise ValueError
        except (OSError, TimeoutError, ValueError, AttributeError, KeyError, TypeError):
            raise FixedBuildError("NPM_PROXY_UNAVAILABLE") from None
        return cls(network, origin, f"{url.hostname}:{targets[0]}")


def _object(path: Path, error_code: str) -> dict:
    try:
        data = json.loads(path.read_bytes())
    except (OSError, ValueError, RecursionError):
        raise FixedBuildError(error_code) from None
    if not isinstance(data, dict):
        raise FixedBuildError(error_code)
    return data


def _registry_spec(spec: str) -> bool:
    spec = spec.strip()
    if spec.startswith("npm:"):
        name, sep, version = spec[4:].rpartition("@")
        return bool(sep and _NAME.fullmatch(name) and not version.lstrip().startswith("npm:") and _registry_spec(version))
    return spec == "" or spec not in {".", ".."} and bool(_RANGE.fullmatch(spec))


def _validate_dependencies(package: dict) -> None:
    for field in _DEPENDENCIES:
        deps = package.get(field, {})
        if not isinstance(deps, dict) or not all(
            _NAME.fullmatch(name) and isinstance(spec, str) and _registry_spec(spec) for name, spec in deps.items()
        ):
            raise FixedBuildError("NPM_SOURCE_NOT_ALLOWED")
    overrides = [package.get("overrides", {})]
    while overrides:
        value = overrides.pop()
        if isinstance(value, dict):
            overrides.extend(value.values())
        elif not isinstance(value, str) or not (
            _registry_spec(value) or value.startswith("$") and _NAME.fullmatch(value[1:])
        ):
            raise FixedBuildError("NPM_SOURCE_NOT_ALLOWED")


def _check_manifest(workspace: Path) -> bytes | None:
    manifest = _object(workspace / "package.json", "NPM_PACKAGE_INVALID")
    if "workspaces" in manifest or (workspace / "npm-shrinkwrap.json").exists() or (workspace / "node_modules").exists():
        raise FixedBuildError("NPM_SOURCE_NOT_ALLOWED")
    _validate_dependencies(manifest)
    config = workspace / ".npmrc"
    if not config.exists():
        return None
    try:
        original = config.read_bytes()
        lines = original.decode("utf-8").splitlines()
    except (ValueError, OSError):
        raise FixedBuildError("NPM_CONFIG_NOT_ALLOWED") from None
    for line in lines:
        line = line.strip()
        if line and not line.startswith(("#", ";")) and line not in {
            f"registry={REGISTRY}", f"registry={REGISTRY}/",
        }:
            raise FixedBuildError("NPM_CONFIG_NOT_ALLOWED")
    # 使用临时副本和平台配置，避免联网阶段读取项目级覆盖项。
    config.unlink()
    return original


def _tarball_path(value: str, proxy: NpmProxy) -> str:
    for origin in (REGISTRY, proxy.origin):
        if value.startswith(f"{origin}/"):
            path = value[len(origin):]
            if _TARBALL.fullmatch(path):
                return path
    raise FixedBuildError("NPM_SOURCE_NOT_ALLOWED")


def _rewrite_lockfile(lockfile: Path, proxy: NpmProxy, target: str) -> None:
    lock = _object(lockfile, "NPM_LOCKFILE_INVALID")
    packages = lock.get("packages")
    if lock.get("lockfileVersion") not in {2, 3} or not isinstance(packages, dict) or "" not in packages:
        raise FixedBuildError("NPM_LOCKFILE_INVALID")
    records = [(record, False) for record in packages.values()]
    legacy = lock.get("dependencies", {})
    if not isinstance(legacy, dict):
        raise FixedBuildError("NPM_LOCKFILE_INVALID")
    records.extend((record, True) for record in legacy.values())
    while records:
        package, is_legacy = records.pop()
        if not isinstance(package, dict):
            raise FixedBuildError("NPM_LOCKFILE_INVALID")
        if package.get("link"):
            raise FixedBuildError("NPM_SOURCE_NOT_ALLOWED")
        version = package.get("version")
        if version is not None and (not isinstance(version, str) or not _registry_spec(version)):
            raise FixedBuildError("NPM_SOURCE_NOT_ALLOWED")
        if "resolved" in package:
            url = package["resolved"]
            integrity = package.get("integrity")
            if not isinstance(url, str) or not isinstance(integrity, str) or not integrity:
                raise FixedBuildError("NPM_LOCKFILE_INVALID")
            package["resolved"] = target + _tarball_path(url, proxy)
        if is_legacy:
            children = package.get("dependencies", {})
            requires = package.get("requires", {})
            if not isinstance(children, dict):
                raise FixedBuildError("NPM_LOCKFILE_INVALID")
            _validate_dependencies({"dependencies": requires})
            records.extend((record, True) for record in children.values())
        else:
            _validate_dependencies(package)
    lockfile.write_text(json.dumps(lock, ensure_ascii=False, indent=2) + "\n", encoding="utf-8", newline="")


async def normalize_lockfile(lockfile: Path, settings: NpmProxySettings) -> None:
    # 独立预验证必须保留旧锁的依赖约束。异常旧锁不能靠重新解析版本来隐藏。
    proxy = await NpmProxy.discover(settings)
    _rewrite_lockfile(lockfile, proxy, REGISTRY)


async def build_vue(
    workspace: Path, build_id: UUID, phase: str, lockfile_hash: str | None, settings: NpmProxySettings,
    mark_container_use: Callable[[], Awaitable[None]],
) -> Path:
    npmrc = _check_manifest(workspace)
    lockfile = workspace / "package-lock.json"
    original_lock = lockfile.read_bytes() if lockfile.is_file() else None
    if phase == "build" and (original_lock is None or not lockfile_hash):
        raise FixedBuildError("NPM_LOCKFILE_REQUIRED")
    if lockfile_hash and (original_lock is None or hashlib.sha256(original_lock).hexdigest() != lockfile_hash):
        raise FixedBuildError("NPM_LOCKFILE_HASH_MISMATCH")
    proxy = await NpmProxy.discover(settings)
    prepare = phase == "prepare"
    if lockfile.exists():
        try:
            _rewrite_lockfile(lockfile, proxy, proxy.origin)
        except FixedBuildError as exc:
            if not prepare or exc.code != "NPM_LOCKFILE_INVALID":
                raise
            lockfile.unlink()
    action = ["install", "--package-lock-only"] if prepare else ["ci"]
    deadline = monotonic() + INSTALL_TIMEOUT
    await mark_container_use()
    installed = await _run_container(
        workspace, "prepare" if prepare else "install",
        ["npm", *action, *_NPM_FLAGS, f"--registry={proxy.origin}/"],
        INSTALL_TIMEOUT, build_id=build_id, proxy_network=proxy.network, proxy_host=proxy.host_entry,
    )
    if not installed.success:
        if installed.step == "container":
            raise FixedBuildError("BUILD_ENVIRONMENT_UNAVAILABLE")
        if "EUSAGE" in installed.log and not prepare:
            raise FixedBuildError("NPM_LOCKFILE_INVALID")
        raise FixedBuildError("NPM_DEPENDENCY_INSTALL_FAILED")
    if prepare:
        # 归档标准 registry URL，锁文件可在不同节点的代理上重建。
        _rewrite_lockfile(lockfile, proxy, REGISTRY)
        return lockfile

    scan_workspace(workspace)
    assert original_lock is not None
    lockfile.write_bytes(original_lock)
    if npmrc is not None:
        (workspace / ".npmrc").write_bytes(npmrc)
    remaining = int(deadline - monotonic())
    if remaining <= 0:
        raise FixedBuildError("NPM_DEPENDENCY_INSTALL_FAILED")
    rebuilt = await _run_container(
        workspace, "lifecycle", ["npm", "rebuild", "--offline"], remaining, build_id=build_id,
    )
    if not rebuilt.success:
        raise FixedBuildError("NPM_LIFECYCLE_FAILED")
    scan_workspace(workspace)
    dist = workspace / "dist"
    if dist.exists() or dist.is_symlink():
        # 源码或生命周期预置的 dist 不能作为本次构建结果。
        raise FixedBuildError("BUILD_OUTPUT_PREEXISTING")
    built = await _run_container(workspace, "build", ["npm", "run", "build"], BUILD_TIMEOUT, build_id=build_id)
    if not built.success:
        raise FixedBuildError("NPM_BUILD_FAILED")
    return dist

import json
import ntpath
import os
import stat
from codecs import getincrementaldecoder
from pathlib import Path, PurePosixPath, PureWindowsPath
from uuid import UUID

from pydantic import BaseModel, ConfigDict, Field, ValidationError

from app.agent.reasoning import THINK_TAG
from app.process_record import MAX_TOOL_OUTPUT
from app.routing.type_router import CodeGenType
from app.tools.sensitive_urls import SensitiveURLs, safe_text_end
from app.tools.text_normalization import TextNormalizer
from app.tools.workspace_paths import WorkspaceError, private_name, source_path
from app.tools.tool_output import OUTPUT_CUT, ToolResult, prepare_tool_output, read_boundary, safe_text

PROTECTED_NAMES = frozenset({
    "package.json", "package-lock.json", "yarn.lock", "pnpm-lock.yaml",
    "vite.config.js", "vite.config.ts", "vue.config.js", "tsconfig.json",
    "tsconfig.app.json", "tsconfig.node.json", "index.html", "main.js", "main.ts",
    "app.vue", ".gitignore", "readme.md",
})
IGNORED_NAMES = frozenset({
    "node_modules", ".git", "dist", "build", ".ds_store", ".env", "target",
    ".mvn", ".idea", ".vscode", "coverage",
})
IGNORED_EXTENSIONS = frozenset({".log", ".tmp", ".cache", ".lock"})
FILE_PROBE_BYTES = 65_536


def generation_workspace(
    root: Path | None, mode: CodeGenType, app_id: int, task_id: UUID, *, direct: bool = False,
) -> Path:
    if root is None or not root.is_absolute():
        raise WorkspaceError("PAIMENG_WORKSPACE_ROOT 必须配置为绝对路径")
    directory = root.resolve()
    parts = ("code_output", f"{mode}_{app_id}") if direct else ("code_staging", f"{mode}_{app_id}", str(task_id))
    for name in parts:
        directory /= name
        if directory.is_symlink() or directory.is_junction() or not directory.is_dir():
            raise WorkspaceError("应用工作目录不存在或经过链接" if direct else "本轮临时目录不存在或经过链接")
    return directory


def _check_entry(info: os.stat_result, *, allow_hardlinks: bool = False) -> None:
    if stat.S_ISREG(info.st_mode):
        if info.st_nlink > 1 and not allow_hardlinks:
            raise WorkspaceError("工作区包含硬链接")
    elif not stat.S_ISDIR(info.st_mode):
        raise WorkspaceError("工作区包含不支持的文件类型")


def resolve_safe_path(workspace: Path, relative_path: str, *, allow_hardlinks: bool = False) -> Path:
    windows = PureWindowsPath(relative_path)
    posix = PurePosixPath(relative_path.replace("\\", "/"))
    if windows.anchor or posix.is_absolute() or ".." in posix.parts:
        raise WorkspaceError("只允许使用本轮临时目录内的相对路径")
    if any(ntpath.isreserved(part) for part in posix.parts):
        raise WorkspaceError("路径包含保留名称或字符")

    if any(part.casefold() == ".git" or private_name(part) for part in posix.parts):
        raise WorkspaceError("不能访问 Git 元数据或私密路径")
    root = workspace.resolve(strict=True)
    candidate = root.joinpath(*posix.parts)
    target = candidate.resolve()
    if not target.is_relative_to(root):
        raise WorkspaceError("路径指向本轮临时目录外")
    if any(part.casefold() == ".git" or private_name(part) for part in target.relative_to(root).parts):
        raise WorkspaceError("不能访问 Git 元数据或私密路径")
    try:
        _check_entry(target.stat(), allow_hardlinks=allow_hardlinks)
    except FileNotFoundError:
        if candidate.is_symlink() or candidate.is_junction():
            raise WorkspaceError("路径指向不存在的链接目标") from None
    return target


def scan_workspace(workspace: Path) -> None:
    """逐项检查文件类型与链接目标，不递归进入链接目录。"""
    pending = [workspace]
    hardlinks: dict[tuple[int, int], tuple[int, int]] = {}
    while pending:
        for entry in pending.pop().iterdir():
            if entry.is_symlink() or entry.is_junction():
                resolve_safe_path(workspace, entry.relative_to(workspace).as_posix(), allow_hardlinks=True).stat()
                continue
            info = entry.lstat()
            _check_entry(info, allow_hardlinks=True)
            if stat.S_ISDIR(info.st_mode):
                pending.append(entry)
            elif info.st_nlink > 1:
                # esbuild 等依赖会在工作区内创建硬链接。所有链接都在本轮目录中才允许交付。
                if not info.st_ino:
                    raise WorkspaceError("无法核验工作区硬链接")
                key = (info.st_dev, info.st_ino)
                count, expected = hardlinks.get(key, (0, info.st_nlink))
                if info.st_nlink != expected:
                    raise WorkspaceError("工作区硬链接在核验期间发生变化")
                hardlinks[key] = count + 1, expected
    if any(count != expected for count, expected in hardlinks.values()):
        raise WorkspaceError("工作区包含链接到本轮临时目录外的硬链接")


class _Arguments(BaseModel):
    model_config = ConfigDict(extra="forbid", strict=True)


class _FileArguments(_Arguments):
    relativeFilePath: str = Field(min_length=1, description="文件的相对路径")


class _WriteArguments(_FileArguments):
    content: str = Field(description="完整文件内容")


class _ModifyArguments(_FileArguments):
    oldContent: str = Field(min_length=1, description="要替换的原文，必须与文件内内容一致")
    newContent: str = Field(description="替换后的内容")


class _DirectoryArguments(_Arguments):
    relativeDirPath: str | None = Field(default=None, description="目录相对路径，为空时读取项目根目录")


TOOL_ARGUMENTS = {
    "writeFile": (_WriteArguments, "写入或完整覆盖指定文件"),
    "readFile": (_FileArguments, "读取指定文件"),
    "modifyFile": (_ModifyArguments, "用新内容替换文件中的指定原文"),
    "deleteFile": (_FileArguments, "删除指定文件，核心文件受保护"),
    "readDir": (_DirectoryArguments, "读取指定目录的项目结构"),
    "exit": (_Arguments, "文件变更已完成，请求结束工具调用"),
}

TOOL_SCHEMAS = [
    {"type": "function", "name": name, "description": description, "parameters": arguments.model_json_schema()}
    for name, (arguments, description) in TOOL_ARGUMENTS.items()
]
HTML_TOOLS = frozenset({"writeFile", "readFile", "modifyFile", "exit"})
MUTATION_TOOLS = frozenset({"writeFile", "modifyFile", "deleteFile"})


def _read_file_text(path: Path) -> tuple[str, str]:
    decoder = getincrementaldecoder("utf-8")()
    normalizer = TextNormalizer()
    pieces = []
    remaining = MAX_TOOL_OUTPUT
    with path.open("rb") as file:
        while remaining:
            chunk = file.read(remaining)
            text = decoder.decode(chunk, final=len(chunk) < remaining)
            pieces.append(normalizer.push(text))
            if len(chunk) < remaining:
                return "".join(pieces) + normalizer.finish(), ""
            remaining -= len(text)
        initial = "".join(pieces)
        minimum_boundary = safe_text_end(initial)
        remaining = FILE_PROBE_BYTES
        while remaining:
            size = min(4096, remaining)
            chunk = file.read(size)
            text = decoder.decode(chunk, final=len(chunk) < size)
            pieces.append(normalizer.push(text))
            if len(chunk) < size:
                return "".join(pieces) + normalizer.finish(), ""
            visible = "".join(pieces)
            if safe_text_end(visible) > minimum_boundary:
                # 已找到越过原读界的分隔符，后面的未闭合字符不再用于展示。
                return read_boundary(visible, limited=True)
            remaining -= len(chunk)
    return read_boundary("".join(pieces), limited=True)


def _check_file_text(text: str) -> None:
    if THINK_TAG.search(text):
        raise WorkspaceError("文件内容包含推理标记，请仅提交文件源码")


class WorkspaceTools:
    def __init__(
        self, workspace: Path, mode: CodeGenType = "vue_project", *, sensitive_urls: SensitiveURLs | None = None,
        direct: bool = False,
    ):
        self.workspace = workspace
        self.mode = mode
        self.direct = direct
        self.sensitive_urls = sensitive_urls or SensitiveURLs()
        self.file_mutation_count = 0

    def _validate_content(self, content: str) -> None:
        _check_file_text(content)
        if self.sensitive_urls.contains(content):
            raise WorkspaceError("文件内容包含私有图片地址，请使用 publishImage 返回的公开素材地址")

    def schemas(self) -> list[dict]:
        if self.mode == "html":
            return [schema for schema in TOOL_SCHEMAS if schema["name"] in HTML_TOOLS]
        return TOOL_SCHEMAS

    def call(self, name: str, raw_arguments: str) -> ToolResult:
        result = self._call(name, raw_arguments)
        return prepare_tool_output(name, result, self.sensitive_urls)

    def _call(self, name: str, raw_arguments: str) -> ToolResult:
        try:
            if name not in TOOL_ARGUMENTS:
                raise WorkspaceError("未知工具")
            if self.mode == "html" and name not in HTML_TOOLS:
                raise WorkspaceError("HTML 模式不提供此工具")
            schema, _ = TOOL_ARGUMENTS[name]
            arguments = schema.model_validate(json.loads(raw_arguments))
            result = self._execute(name, arguments)
            if name in MUTATION_TOOLS and not result.is_error:
                self.file_mutation_count += 1
            return result
        except (ValidationError, json.JSONDecodeError):
            message = "工具参数格式错误，请按工具定义重试"
        except WorkspaceError as exc:
            message = str(exc)
        except FileNotFoundError:
            message = "指定文件或目录不存在"
        except (OSError, RuntimeError, ValueError) as exc:
            message = f"文件操作失败（{type(exc).__name__}）"
        return ToolResult(f"错误：{message}", message, is_error=True)

    def _execute(self, name: str, arguments: _Arguments) -> ToolResult:
        if name == "exit":
            return ToolResult("不要继续调用工具，可以输出最终结果了", "已结束文件操作")
        if isinstance(arguments, _DirectoryArguments):
            target = self._resolve(arguments.relativeDirPath or "")
            output, truncated = self._directory(target)
            return ToolResult(output, f"已读取目录 {arguments.relativeDirPath or '.'}", truncated=truncated)
        assert isinstance(arguments, _FileArguments)
        relative = arguments.relativeFilePath
        if self.mode == "html" and PurePosixPath(relative.replace("\\", "/")).as_posix() != "index.html":
            raise WorkspaceError("HTML 模式只允许操作根目录的 index.html")
        target = self._resolve(relative)
        if self.mode == "html" and target.relative_to(self.workspace.resolve()).as_posix() != "index.html":
            raise WorkspaceError("HTML 模式只允许操作根目录的 index.html")
        if isinstance(arguments, _WriteArguments):
            self._validate_content(arguments.content)
            target.parent.mkdir(parents=True, exist_ok=True)
            target.write_text(arguments.content, encoding="utf-8", newline="")
            message = f"文件写入成功：{relative}"
            return ToolResult(message, message)
        if not target.is_file():
            raise WorkspaceError("指定路径不存在或不是文件")
        if name == "readFile":
            text, suffix = _read_file_text(target)
            return prepare_tool_output(
                name, ToolResult(text, f"已读取文件 {relative}"), self.sensitive_urls, suffix=suffix,
            )
        if name == "deleteFile":
            source_name = PureWindowsPath(relative).name.lower()
            if source_name in PROTECTED_NAMES or target.name.lower() in PROTECTED_NAMES:
                raise WorkspaceError("不允许删除核心文件")
            target.unlink()
            message = f"文件删除成功：{relative}"
            return ToolResult(message, message)
        assert isinstance(arguments, _ModifyArguments)
        with target.open(encoding="utf-8", newline="") as file:
            original = file.read()
        if arguments.oldContent not in original:
            raise WorkspaceError("文件中未找到要替换的内容")
        updated = original.replace(arguments.oldContent, arguments.newContent)
        self._validate_content(updated)
        target.write_text(updated, encoding="utf-8", newline="")
        message = f"文件修改成功：{relative}"
        return ToolResult(message, message)

    def _resolve(self, relative: str) -> Path:
        target = resolve_safe_path(self.workspace, relative)
        if self.direct and target != self.workspace:
            relative_target = target.relative_to(self.workspace).as_posix()
            if not source_path(relative_target, vue=self.mode == "vue_project"):
                raise WorkspaceError("该路径由构建服务管理")
            candidate = self.workspace
            for part in PurePosixPath(relative.replace(chr(92), "/")).parts:
                candidate /= part
                if candidate.is_symlink() or candidate.is_junction():
                    raise WorkspaceError("工作区文件工具不访问链接")
        return target

    def _directory(self, target: Path) -> tuple[str, bool]:
        if not target.is_dir():
            raise WorkspaceError("指定路径不存在或不是目录")
        paths = ["项目目录结构："]
        size = len(paths[0])
        for directory, folders, filenames in target.walk(follow_symlinks=False):
            folders[:] = sorted(
                name for name in folders
                if name.lower() not in IGNORED_NAMES and not private_name(name) and not (directory / name).is_junction()
            )
            for name in sorted(folders + filenames):
                if name.lower() in IGNORED_NAMES or private_name(name) or Path(name).suffix.lower() in IGNORED_EXTENSIONS:
                    continue
                path = safe_text((directory / name).relative_to(target).as_posix(), self.sensitive_urls)
                if size + len(path) + 1 > MAX_TOOL_OUTPUT:
                    while size + len(OUTPUT_CUT) > MAX_TOOL_OUTPUT:
                        size -= len(paths.pop()) + 1
                    return "\n".join(paths) + OUTPUT_CUT, True
                paths.append(path)
                size += len(path) + 1
        return "\n".join(paths), False

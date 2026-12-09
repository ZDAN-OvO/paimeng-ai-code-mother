import re

HASH = r"(?<![A-Za-z0-9])[0-9a-fA-F]{7,40}(?![A-Za-z0-9])"
UUID = r"[0-9a-fA-F]{8}(?:-[0-9a-fA-F]{4}){3}-[0-9a-fA-F]{12}"
ROLLBACK = re.compile(
    r"(?:回滚|恢复|还原|回退|退回)(?:网站|页面|源码|代码|工作区)?"
    r"\s*(?:到|至|为)\s*(?:(?:指定的?|历史|旧的?)?\s*(?:版本|提交|快照)\s*)?[：:#\s]*"
    rf"(?P<target>{HASH})"
)
DROP = re.compile(rf"(?:删除|丢弃|清除)\s*(?:指定的?|这条)?\s*收存(?:记录)?[：:#\s]*(?P<target>{UUID})")
DISCARD = re.compile(r"(?:放弃|丢弃|丢掉|舍弃|撤销|取消)\s*(?!收存)")
PATH = re.compile(
    r"(?<![A-Za-z0-9_./@+-])(?:[A-Za-z0-9_@+-]+/)+[A-Za-z0-9_.@+-]+(?![A-Za-z0-9_./@+-])"
    r"|(?<![A-Za-z0-9_./@+-])[A-Za-z0-9_@+-]+(?:\.[A-Za-z0-9_@+-]+)+(?![A-Za-z0-9_./@+-])"
)
LITERAL = re.compile(rf"(?:{UUID}|{HASH}|[\w./@+ -]+)")
QUOTATIONS = re.compile(r"""```[\s\S]*?(?:```|$)|「([^」]*)」|『([^』]*)』|“([^”]*)”|‘([^’]*)’|"([^"\n]*)"|`([^`\n]*)`|'([^'\n]*)'""")
AMBIGUOUS = re.compile(
    r"不要|不用|不需要|不打算|不必|不应|不能|不可|不想|不允许|不同意|不建议|不会|不再|不予|别|禁止|切勿|拒绝|无需|"
    r"没有授权|没有要求|并非|无须|不包括|不包含|不涉及|除外|"
    r"(?:不|未|无意)(?:再|要)?(?:回滚|恢复|还原|回退|放弃|丢弃|删除)|"
    r"如果|要是|假如|假设|假定|假使|倘若|若要|若能|仅当|除非|否则|只要|万一|一旦|"
    r"比如|例如|举例|示例|假装|模拟|演示|引用|转述|提到|曾说|刚才说|之前(?:说|要求)|"
    r"如何|怎么|会怎样|会发生|会不会|能不能|能否|可不可以|是否|为什么|请解释|请说明|告诉我|想知道|考虑|讨论|"
    r"或者|还是|二选一|任选|也可以|(?:^|[\s，,])或(?:[\s，,]|$)"
)
KEEP = re.compile(r"保留|保持|留下|继续用")
ROLLBACK_INTENT = re.compile(r"回滚|恢复|还原|回退|退回")
DISCARD_SCOPE = re.compile(r"未提交(?:的)?(?:内容|修改|改动|变更)?|(?:工作区|本地)(?:中的?|的)?(?:修改|改动|变更)")


def _request_text(message: str) -> tuple[str, dict[str, str]]:
    """只保留引用中的单个对象标识。引述的整句话不能成为授权。"""
    literals = {}

    def replace(match: re.Match) -> str:
        text = next((group.strip() for group in match.groups() if group is not None), "")
        if not LITERAL.fullmatch(text):
            return " "
        if re.fullmatch(HASH, text) or re.fullmatch(UUID, text):
            return " " + text + " "
        if "/" in text or "." in text:
            key = f"【路径{len(literals)}】"
            literals[key] = text
            return key
        return " "

    unquoted = "\n".join(line for line in message.splitlines() if not line.lstrip().startswith(">"))
    return QUOTATIONS.sub(replace, unquoted), literals


def _commands(message: str, pattern: re.Pattern, identifiers: str) -> set[str]:
    text, _ = _request_text(message)
    if AMBIGUOUS.search(text) or re.search(r"[“”‘’「」『』`\"]", text):
        return set()
    if pattern.search(text) is None:
        return set()
    return {target.lower() for target in re.findall(identifiers, text)}


def rollback_allowed(message: str, target: str, history: list[str], *, current_turn: bool = False) -> bool:
    if current_turn and not ROLLBACK_INTENT.search(message):
        return True
    targets = _commands(message, ROLLBACK, HASH)
    if not targets:
        return False
    return all([commit for commit in history if commit.startswith(request)] == [target] for request in targets)


def drop_allowed(message: str, identifier: str) -> bool:
    return _commands(message, DROP, UUID) == {identifier}


def discard_allowed(message: str, paths: set[str]) -> bool:
    text, literals = _request_text(message)
    if AMBIGUOUS.search(text) or re.search(r"[“”‘’「」『』`\"]|之外|以外|除去", text):
        return False
    authorized = set()
    preserved = set()

    def paths_in(clause: str) -> set[str]:
        return set(PATH.findall(clause)) | {path for label, path in literals.items() if label in clause}

    for sentence in re.split(r"[。；;！!？?\n]+", text):
        continuations = False
        for clause in re.split(r"[，,]+", sentence):
            candidates = paths_in(clause)
            if KEEP.search(clause):
                if DISCARD.search(clause) and candidates:
                    return False
                preserved.update(candidates)
                continuations = False
            elif DISCARD.search(clause) and DISCARD_SCOPE.search(clause):
                authorized.update(candidates)
                continuations = True
            elif continuations and not re.sub(r"[\s、和及与，,]+", "", re.sub(
                r"【路径[0-9]+】", "", PATH.sub("", clause),
            )):
                authorized.update(candidates)
            else:
                continuations = False
    return bool(paths) and authorized == paths and not paths.intersection(preserved)

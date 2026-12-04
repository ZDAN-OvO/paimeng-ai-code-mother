"""核对 Java Surefire 和 Python JUnit XML 中的必跑用例。"""

import argparse
from collections import defaultdict
import json
from pathlib import Path
import sys
import xml.etree.ElementTree as ET


def check(language: str, reports: list[Path], required: list[str]) -> list[str]:
    if not required or not reports:
        return [f"{language} 缺少必跑清单或测试报告"]

    cases: dict[str, list[bool]] = defaultdict(list)
    for report in reports:
        for case in ET.parse(report).iter("testcase"):
            test_id = f"{case.get('classname')}#{case.get('name')}"
            excluded_tags = {"skipped", "error", "failure", "flakyError", "flakyFailure"}
            cases[test_id].append(not any(child.tag in excluded_tags for child in case))

    errors = []
    for test_id in required:
        results = cases.get(test_id)
        if not results:
            errors.append(f"{language} 缺少必跑用例 {test_id}")
        elif not all(results):
            errors.append(f"{language} 必跑用例未通过 {test_id}")
    return errors


def main() -> int:
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("manifest", type=Path, help="按语言保存 classname#name 的 JSON 清单")
    parser.add_argument("--java", required=True, type=Path, help="Java Surefire 报告目录")
    parser.add_argument("--python", required=True, type=Path, action="append", help="Python JUnit XML 报告，可重复指定")
    args = parser.parse_args()

    try:
        required = json.loads(args.manifest.read_text(encoding="utf-8"))
        errors = check("java", sorted(args.java.glob("TEST-*.xml")), required["java"])
        errors.extend(check("python", args.python, required["python"]))
    except (OSError, ValueError, KeyError, TypeError, ET.ParseError) as exc:
        print(f"无法核对测试报告 {exc}", file=sys.stderr)
        return 1

    if errors:
        print("\n".join(errors), file=sys.stderr)
        return 1
    print(f"必跑用例全部通过，Java {len(required['java'])} 项，Python {len(required['python'])} 项")
    return 0


if __name__ == "__main__":
    sys.exit(main())

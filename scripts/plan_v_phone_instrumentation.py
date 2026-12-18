"""Validate and run the exact marked phone instrumentation inventory."""
import argparse
import json
import re
from pathlib import Path

ROOT = Path(__file__).resolve().parent.parent
MANIFEST = Path(__file__).with_name("plan_v_phone_instrumentation_manifest.json")


def cases():
    manifest = json.loads(MANIFEST.read_text())
    if manifest.get("version") != 1 or not isinstance(manifest.get("cases"), list):
        raise ValueError("unsupported instrumentation inventory")
    selected = manifest["cases"]
    if not selected or len(selected) != len(set(selected)):
        raise ValueError("empty or duplicate named instrumentation cases")
    for item in selected:
        match = re.fullmatch(r"([A-Za-z_][A-Za-z0-9_.]*)#([A-Za-z_][A-Za-z0-9_]*)", item)
        if not match:
            raise ValueError(f"invalid test identity: {item}")
        class_name, method = match.groups()
        source = ROOT / "app/src/androidTest/java" / Path(*class_name.split("."))
        source = source.with_suffix(".kt")
        if not source.is_file():
            raise ValueError(f"missing instrumentation source: {class_name}")
        declared = re.findall(r"@Test\b(?:(?!@Test).){0,300}?\bfun\s+([A-Za-z_][A-Za-z0-9_]*)\s*\(",
                              source.read_text(), re.S)
        if method not in declared:
            raise ValueError(f"manifest case is not a declared @Test: {item}")
    return selected


def parse_statuses(text):
    current = {}
    completed = []
    for line in text.splitlines():
        if line.startswith("INSTRUMENTATION_STATUS: "):
            field = line[len("INSTRUMENTATION_STATUS: "):]
            key, sep, value = field.partition("=")
            if sep:
                current[key] = value
        elif line.startswith("INSTRUMENTATION_STATUS_CODE: "):
            code = line.rsplit(" ", 1)[-1]
            if code in {"0", "-2", "-3", "-4"}:
                completed.append((current.get("class", ""), current.get("test", ""), code))
            current = {}
    return completed


def verify(text, expected=None):
    expected = cases() if expected is None else expected
    expected_pairs = [tuple(item.split("#", 1)) for item in expected]
    actual = parse_statuses(text)
    if len(actual) != len(expected_pairs):
        raise ValueError(f"instrumentation emitted {len(actual)} terminal cases; expected {len(expected_pairs)}")
    if any(code != "0" for _, _, code in actual):
        raise ValueError("instrumentation contains failed, skipped or ignored case")
    observed = [(class_name, method) for class_name, method, _ in actual]
    if len(observed) != len(set(observed)) or set(observed) != set(expected_pairs):
        raise ValueError("missing, duplicate or unexpected named instrumentation case")
    footer = re.findall(r"(?m)^OK \((\d+) tests?\)\s*$", text)
    if footer != [str(len(expected_pairs))] or re.search(r"FAILURES!!!|INSTRUMENTATION_FAILED|INSTRUMENTATION_ABORTED|Process crashed", text):
        raise ValueError("instrumentation footer or failure marker is invalid")
    return len(expected_pairs)


def main():
    parser = argparse.ArgumentParser()
    group = parser.add_mutually_exclusive_group(required=True)
    group.add_argument("--list", action="store_true")
    group.add_argument("--verify", type=Path)
    args = parser.parse_args()
    if args.list:
        print(",".join(cases()))
    else:
        count = verify(args.verify.read_text(errors="replace"))
        print(f"PLAN_V_PHONE_INSTRUMENTATION_PASS namedCases={count}")


if __name__ == "__main__":
    main()

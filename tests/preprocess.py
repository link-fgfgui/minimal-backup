#!/usr/bin/env python3
"""Minimal Stonecutter comment-switch preprocessor for scripts that compile raw sources.

Handles the subset used by this repository:
  //? if <version comparison> {   ...   //?} else {   ...   //?}
Both plain branches and the /* */ wrapped 1.20.1 style are supported.
"""
import os
import re
import shutil
import sys


def vkey(value):
    return tuple(int(part) if part.isdigit() else 0
                 for part in re.split(r"[.\-]", value))


def compare(left, right):
    a, b = vkey(left), vkey(right)
    width = max(len(a), len(b))
    a += (0,) * (width - len(a))
    b += (0,) * (width - len(b))
    return (a > b) - (a < b)


def evaluate(condition, version):
    match = re.match(r"^(>=|<=|>|<|==|=)?\s*([0-9][0-9A-Za-z.\-]*)$", condition.strip())
    if not match:
        raise SystemExit("unsupported condition: " + condition)
    operator = match.group(1) or "=="
    result = compare(version, match.group(2))
    return {
        "==": result == 0, "=": result == 0,
        ">=": result >= 0, "<=": result <= 0,
        ">": result > 0, "<": result < 0,
    }[operator]


def uncomment(line, state):
    """Strip one layer of block-comment wrapping from an active branch."""
    stripped = line.lstrip()
    indent = line[:len(line) - len(stripped)]
    if not state["wrapped"]:
        if stripped.startswith("/*") and not stripped.startswith("/**"):
            state["wrapped"] = True
            stripped = stripped[2:]
        else:
            return line
    if stripped.startswith("*/"):
        state["wrapped"] = False
        stripped = stripped[2:]
    elif stripped.startswith("*"):
        stripped = stripped[1:]
        if stripped.startswith(" "):
            stripped = stripped[1:]
    return indent + stripped


def process(text, version):
    output = []
    stack = []

    def active():
        return all(entry["active"] for entry in stack)

    for raw in text.splitlines(True):
        line = raw.rstrip("\n")
        stripped = line.strip()
        if "//? if " in line and stripped.endswith("{"):
            condition = line.split("//? if ", 1)[1].rsplit("{", 1)[0].strip()
            parent = active()
            stack.append({"active": parent and evaluate(condition, version),
                          "parent": parent, "wrapped": False})
            continue
        if "//?} else {" in line:
            entry = stack.pop()
            stack.append({"active": entry["parent"] and not entry["active"],
                          "parent": entry["parent"], "wrapped": False})
            continue
        if "//?}" in line:
            stack.pop()
            continue
        if not active():
            continue
        if stack:
            line = uncomment(line, stack[-1])
        output.append(line + "\n")
    return "".join(output)


def main():
    source, destination, version = sys.argv[1:4]
    if os.path.exists(destination):
        shutil.rmtree(destination)
    for root, _dirs, files in os.walk(source):
        relative = os.path.relpath(root, source)
        target = destination if relative == "." else os.path.join(destination, relative)
        os.makedirs(target, exist_ok=True)
        for name in files:
            if not name.endswith(".java"):
                continue
            path = os.path.join(root, name)
            with open(path, encoding="utf-8") as handle:
                text = handle.read()
            text = process(text, version)
            with open(os.path.join(target, name), "w", encoding="utf-8") as handle:
                handle.write(text)


if __name__ == "__main__":
    main()

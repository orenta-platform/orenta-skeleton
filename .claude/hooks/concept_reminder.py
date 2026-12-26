"""Claude Code hook: remind the actor to apply the concept, and record that the hook ran.

Emits one short line with the location and version read from .claude/concept.json. It never
blocks (exit code is always 0), changes nothing but its own local log, and never records the
content of a message, a tool input or a tool result.
"""

import datetime
import json
import os
import re
import sys
from pathlib import Path

EVENTS = ("SessionStart", "UserPromptSubmit", "SubagentStart", "PostToolUse", "PostToolUseFailure")
LOCATION = re.compile(r"https://[^\s\"'<>]{1,200}")
VERSION = re.compile(r"[\w][\w .:-]{0,63}")


def project_dir():
    configured = os.environ.get("CLAUDE_PROJECT_DIR")
    return Path(configured) if configured else Path(__file__).resolve().parents[2]


def read_input():
    try:
        data = json.loads(sys.stdin.buffer.read().decode("utf-8", "replace"))
    except Exception:
        return {}
    return data if isinstance(data, dict) else {}


def read_concept(root):
    """Return (location, version); None stands for a value that is missing or unusable."""
    try:
        data = json.loads((root / ".claude" / "concept.json").read_text(encoding="utf-8"))
        values = data.get("location"), data.get("version")
    except Exception:
        return None, None
    return tuple(
        value if isinstance(value, str) and pattern.fullmatch(value) else None
        for value, pattern in zip(values, (LOCATION, VERSION))
    )


def reminder(location, version):
    return "Wende das Konzept auf diesen Schritt an. Ort: {}. Fassung: {}.".format(
        location or "fehlt (.claude/concept.json prüfen)",
        version or "fehlt (.claude/concept.json prüfen)",
    )


def record(root, event, data, version):
    folder = root / ".claude" / "hook-log"
    folder.mkdir(parents=True, exist_ok=True)
    tool = data.get("tool_name")
    entry = {
        "time": datetime.datetime.now().astimezone().isoformat(timespec="seconds"),
        "event": event,
        "actor": "subagent" if data.get("agent_id") else "main",
        "tool": re.sub(r"[^\w.:-]", "_", tool)[:100] if isinstance(tool, str) else None,
        "version": version,
    }
    with open(folder / "hooks.jsonl", "a", encoding="utf-8") as log:
        log.write(json.dumps(entry, ensure_ascii=False) + "\n")


def main():
    data = read_input()
    argument = sys.argv[1] if len(sys.argv) > 1 else None
    event = argument if argument in EVENTS else data.get("hook_event_name")
    if event not in EVENTS:
        return
    root = project_dir()
    location, version = read_concept(root)
    output = {"hookSpecificOutput": {"hookEventName": event,
                                     "additionalContext": reminder(location, version)}}
    # ASCII output, so that the console encoding cannot make printing fail.
    print(json.dumps(output), flush=True)
    record(root, event, data, version or "fehlt")


if __name__ == "__main__":
    try:
        main()
    except BaseException:  # a hook must never block or fail the session
        pass
    sys.exit(0)

"""Claude Code hook: remind the actor to apply the concept, and record that the hook ran.

Emits one short line with the link to the signpost read from .claude/concept.json; the
signpost lists where the concept and all other documents are. It never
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


def project_dir():
    configured = os.environ.get("CLAUDE_PROJECT_DIR")
    return Path(configured) if configured else Path(__file__).resolve().parents[2]


def read_input():
    try:
        data = json.loads(sys.stdin.buffer.read().decode("utf-8", "replace"))
    except Exception:
        return {}
    return data if isinstance(data, dict) else {}


def read_location(root):
    """Return the link to the signpost, or None if it is missing or unusable."""
    try:
        data = json.loads((root / ".claude" / "concept.json").read_text(encoding="utf-8"))
        value = data.get("location")
    except Exception:
        return None
    return value if isinstance(value, str) and LOCATION.fullmatch(value) else None


def reminder(location):
    return "Wende das Konzept auf diesen Schritt an. Wegweiser: {}.".format(
        location or "fehlt (.claude/concept.json prüfen)")


def record(root, event, data):
    folder = root / ".claude" / "hook-log"
    folder.mkdir(parents=True, exist_ok=True)
    tool = data.get("tool_name")
    entry = {
        "time": datetime.datetime.now().astimezone().isoformat(timespec="seconds"),
        "event": event,
        "actor": "subagent" if data.get("agent_id") else "main",
        "tool": re.sub(r"[^\w.:-]", "_", tool)[:100] if isinstance(tool, str) else None,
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
    output = {"hookSpecificOutput": {"hookEventName": event,
                                     "additionalContext": reminder(read_location(root))}}
    # ASCII output, so that the console encoding cannot make printing fail.
    print(json.dumps(output), flush=True)
    record(root, event, data)


if __name__ == "__main__":
    try:
        main()
    except BaseException:  # a hook must never block or fail the session
        pass
    sys.exit(0)

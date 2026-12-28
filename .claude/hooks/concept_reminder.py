"""Claude Code hook: remind the actor to apply the concept, and record that the hook ran.

Emits one short line with the link to the table of contents. Location, text and events come from
.claude/reflexes.json, which the plugin repo-reflex reads as well; the table of contents lists where
the concept and all other documents are. PostToolBatch stands for "after each step": it fires
once before the next request to the model, not once per tool. The hook never
blocks (exit code is always 0), changes nothing but its own local log, and never records the
content of a message, a tool input or a tool result.
"""

import datetime
import json
import os
import re
import sys
from pathlib import Path

EVENTS = ("SessionStart", "UserPromptSubmit", "SubagentStart", "PostToolBatch")
DEFAULT_TEXT = "Wende das Konzept auf diesen Schritt an. Inhaltsverzeichnis: {location}."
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


def read_reflexes(root):
    """Return the content of the reflex file, or an empty dict if it is missing or broken."""
    try:
        data = json.loads((root / ".claude" / "reflexes.json").read_text(encoding="utf-8"))
    except Exception:
        return {}
    return data if isinstance(data, dict) else {}


def reminder(reflexes):
    location, text = reflexes.get("location"), reflexes.get("text")
    if not (isinstance(location, str) and LOCATION.fullmatch(location)):
        location = "fehlt (.claude/reflexes.json prüfen)"
    if not (isinstance(text, str) and "{location}" in text):
        text = DEFAULT_TEXT
    return text.replace("{location}", location)


def record(root, event, data):
    folder = root / ".claude" / "hook-log"
    folder.mkdir(parents=True, exist_ok=True)
    entry = {
        "time": datetime.datetime.now().astimezone().isoformat(timespec="seconds"),
        "event": event,
        "actor": "subagent" if data.get("agent_id") else "main",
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
    reflexes = read_reflexes(root)
    chosen = reflexes.get("events")
    if isinstance(chosen, list) and event not in chosen:
        return
    output = {"hookSpecificOutput": {"hookEventName": event,
                                     "additionalContext": reminder(reflexes)}}
    # ASCII output, so that the console encoding cannot make printing fail.
    print(json.dumps(output), flush=True)
    record(root, event, data)


if __name__ == "__main__":
    try:
        main()
    except BaseException:  # a hook must never block or fail the session
        pass
    sys.exit(0)

"""Generic reflex hook. What to say and what to look for comes from a file in a GitHub repository.

source.json names the repository, ref and path. That file is data and is never executed. It has two parts:

1. Reminder: {"location": "<link>", "text": "... {location} ...", "events": ["<hook event>"]}
2. Handover (optional): {"handover": {"marker": ["<string>"], "text": "... {missing} ... {location} ...",
   "checks": {"Stop": [{"name": "<label>", "line": ["<string>", ...]}], "SubagentStop": [...]}}}

A check is met when one line of the final message, or of a tool input of the same work, holds all its strings.
At the end of a work that used tools, in a session where a marker occurred in a tool input, the hook names the
missing checks once. It never denies anything, and it cannot tell whether what is written is true.

Between the calls it keeps, per session and actor, only whether a marker occurred, whether tools were used and
which checks were met; never the content of a message or a tool call. The exit code is always 0.
"""

import hashlib
import json
import os
import re
import subprocess
import sys
import time
from pathlib import Path

REMINDERS = ("SessionStart", "UserPromptSubmit", "SubagentStart", "PostToolBatch")
HANDOVERS = ("Stop", "SubagentStop")
LOCATION = re.compile(r"https://[^\s\"'<>]{1,200}")
MAX_AGE = 300
MAX_TEXT = 1000
STATE_DAYS = 7
ROOT = Path(__file__).resolve().parents[1]
DATA = Path(os.environ.get("CLAUDE_PLUGIN_DATA") or Path.home() / ".cache" / "repo-reflex")


def source_url():
    source = json.loads((ROOT / "source.json").read_text(encoding="utf-8"))
    parts = (source["repository"], source["ref"], source["path"])
    if not all(re.fullmatch(r"[\w.-]+(/[\w.-]+)*", part) and ".." not in part for part in parts):
        raise ValueError("source.json")
    return "https://raw.githubusercontent.com/{}/{}/{}".format(*parts)


def strings(value):
    return isinstance(value, list) and bool(value) and all(isinstance(v, str) and v for v in value)


def parse(raw):
    """Return the usable part of the file; raise if the reminder is broken, drop a broken handover."""
    data = json.loads(raw)
    if not LOCATION.fullmatch(data["location"]) or "{location}" not in data["text"]:
        raise ValueError("location or text")
    result = {"location": data["location"], "text": data["text"],
              "events": [event for event in REMINDERS if event in data["events"]]}
    handover = data.get("handover")
    try:
        checks = {event: handover["checks"].get(event, []) for event in HANDOVERS}
        if (strings(handover["marker"]) and "{missing}" in handover["text"]
                and all(isinstance(c["name"], str) and strings(c["line"]) for cs in checks.values() for c in cs)):
            result["handover"] = {"marker": handover["marker"], "text": handover["text"], "checks": checks}
    except (TypeError, KeyError, AttributeError):
        pass
    return result


def write(path, content):
    try:
        path.parent.mkdir(parents=True, exist_ok=True)
        part = path.with_name("{}.{}.tmp".format(path.name, os.getpid()))
        part.write_text(json.dumps(content), encoding="utf-8")
        os.replace(part, path)
    except OSError:
        pass


def load(url, event):
    """Return the parsed file, or None if there is neither a reply nor a stored copy."""
    copy, tried = DATA / "reflexes.json", DATA / "last-try"
    stored = None
    try:
        saved = json.loads(copy.read_text(encoding="utf-8"))
        stored = parse(json.dumps(saved["data"])) if saved["url"] == url else None
    except Exception:
        pass
    try:
        recent = 0 <= time.time() - tried.stat().st_mtime < MAX_AGE
    except OSError:
        recent = False
    if recent and (stored is not None or event not in ("SessionStart", "UserPromptSubmit")):
        return stored
    try:
        DATA.mkdir(parents=True, exist_ok=True)
        tried.touch()
    except OSError:
        pass
    try:
        reply = subprocess.run(["curl", "-fsS", "--proto", "=https", "--max-time", "4",
                                "--max-filesize", "20000", url],
                               capture_output=True, timeout=6, check=True).stdout
        data = parse(reply)
    except Exception:
        return stored
    write(copy, {"url": url, "data": data})
    return data


def state_path(payload, agent):
    key = "{}\n{}".format(payload.get("session_id"), agent or "main")
    return DATA / "state" / (hashlib.sha256(key.encode()).hexdigest()[:32] + ".json")


def read_state(path):
    try:
        state = json.loads(path.read_text(encoding="utf-8"))
        return {"marker": bool(state["marker"]), "tools": bool(state["tools"]), "met": list(state["met"])}
    except Exception:
        return {"marker": False, "tools": False, "met": []}


def drop_old_states():
    try:
        for path in (DATA / "state").iterdir():
            if time.time() - path.stat().st_mtime > STATE_DAYS * 86400:
                path.unlink()
    except OSError:
        pass


def texts(value):
    """Yield every string inside a tool input."""
    if isinstance(value, str):
        yield value
    elif isinstance(value, dict):
        for item in value.values():
            yield from texts(item)
    elif isinstance(value, list):
        for item in value:
            yield from texts(item)


def met(check, lines):
    return any(all(part in line for part in check["line"]) for line in lines)


def track(event, payload, handover):
    """Update the state before a reminder: a new message starts a new work, a batch adds to it."""
    path = state_path(payload, payload.get("agent_id"))
    state = read_state(path)
    if event == "SessionStart":
        drop_old_states()
        return
    if event in ("UserPromptSubmit", "SubagentStart"):
        state["tools"], state["met"] = False, []
    elif event == "PostToolBatch":
        found = [text for call in payload.get("tool_calls") or [] for text in texts(call.get("tool_input"))]
        lines = [line for text in found for line in text.splitlines()]
        state["tools"] = True
        state["marker"] = state["marker"] or any(m in text for m in handover["marker"] for text in found)
        checks = [check for cs in handover["checks"].values() for check in cs]
        state["met"] = sorted(set(state["met"]) | {c["name"] for c in checks if met(c, lines)})
    write(path, state)


def missing_at_handover(event, payload, handover):
    if payload.get("stop_hook_active"):
        return []
    agent = payload.get("agent_id") if event == "SubagentStop" else None
    if event == "SubagentStop" and not (agent and payload.get("agent_type")):
        return []  # an internal agent of Claude Code
    if event == "Stop" and any(task.get("status") == "running" and task.get("type") != "shell"
                               for task in payload.get("background_tasks") or []):
        return []  # the work is not finished, it waits for an agent
    state = read_state(state_path(payload, agent))
    marker = state["marker"] or read_state(state_path(payload, None))["marker"]
    if not (state["tools"] and marker):
        return []
    lines = (payload.get("last_assistant_message") or "").splitlines()
    return [c["name"] for c in handover["checks"][event] if c["name"] not in state["met"] and not met(c, lines)]


def say(event, text):
    print(json.dumps({"hookSpecificOutput": {
        "hookEventName": event,
        "additionalContext": "[repo-reflex {}] {}".format(event, text[:MAX_TEXT])}}))


def main():
    event = sys.argv[1] if len(sys.argv) > 1 else ""
    if event not in REMINDERS + HANDOVERS:
        return
    try:
        payload = json.loads(sys.stdin.read())
    except ValueError:
        payload = {}
    if not isinstance(payload, dict):
        payload = {}
    data = load(source_url(), event)
    if data is None:
        if event in ("SessionStart", "UserPromptSubmit"):
            say(event, "Die Hinweise aus dem Repo konnten nicht geladen werden (Ort: source.json im Plugin).")
        return
    handover = data.get("handover")
    if event in HANDOVERS:
        missing = missing_at_handover(event, payload, handover) if handover else []
        if missing:
            say(event, handover["text"].replace("{missing}", ", ".join(missing))
                .replace("{location}", data["location"]))
        return
    if handover:
        try:
            track(event, payload, handover)
        except Exception:  # the reminder matters more than the state
            pass
    if event in data["events"]:
        say(event, data["text"].replace("{location}", data["location"]))


if __name__ == "__main__":
    try:
        main()
    except Exception:  # a reflex must never block or fail the session
        pass
    sys.exit(0)

"""Generic reflex hook. What to say and what to look for comes from a file in a GitHub repository.

source.json names the repository, ref and path. That file is data and is never executed. It has two parts:

1. Reminder: {"location": "<link>", "text": "... {location} ...", "events": ["<hook event>"]}
2. Answer check (optional): {"answer": {"marker": ["<string>"], "text": "... {missing} ... {location} ...",
   "checks": [{"name": "<label>", "line": ["<string>", ...]}]}}

A check is met when one line of the answer holds all its strings. In a session where a marker occurred in a
tool input, the hook names the missing checks once per answer (Stop). It never denies anything, and it cannot
tell whether what is written is true. Reports of agents are not checked: they are delivered before SubagentStop,
so an addition would not reach whoever gave the task.

Between the calls it keeps one empty file per session in which a marker occurred, and never any content of a
message or a tool call. The exit code is always 0.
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
    """Return the usable part of the file; raise if the reminder is broken, drop a broken answer check."""
    data = json.loads(raw)
    if not LOCATION.fullmatch(data["location"]) or "{location}" not in data["text"]:
        raise ValueError("location or text")
    result = {"location": data["location"], "text": data["text"],
              "events": [event for event in REMINDERS if event in data["events"]]}
    answer = data.get("answer")
    try:
        if (strings(answer["marker"]) and "{missing}" in answer["text"] and answer["checks"]
                and all(isinstance(c["name"], str) and strings(c["line"]) for c in answer["checks"])):
            result["answer"] = {key: answer[key] for key in ("marker", "text", "checks")}
    except (TypeError, KeyError):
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


def marker_file(payload):
    return DATA / "state" / hashlib.sha256(str(payload.get("session_id")).encode()).hexdigest()[:32]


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


def note_marker(payload, answer):
    """Remember that this session works on something the marker stands for."""
    for call in payload.get("tool_calls") or []:
        if any(marker in text for text in texts(call.get("tool_input")) for marker in answer["marker"]):
            path = marker_file(payload)
            path.parent.mkdir(parents=True, exist_ok=True)
            path.touch()
            return


def missing_in_answer(payload, answer):
    if payload.get("stop_hook_active") or not marker_file(payload).exists():
        return []
    lines = (payload.get("last_assistant_message") or "").splitlines()
    return [check["name"] for check in answer["checks"]
            if not any(all(part in line for part in check["line"]) for line in lines)]


def say(event, text):
    print(json.dumps({"hookSpecificOutput": {
        "hookEventName": event,
        "additionalContext": "[repo-reflex {}] {}".format(event, text[:MAX_TEXT])}}))


def main():
    event = sys.argv[1] if len(sys.argv) > 1 else ""
    if event not in REMINDERS + ("Stop",):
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
    answer = data.get("answer")
    if event == "Stop":
        missing = missing_in_answer(payload, answer) if answer else []
        if missing:
            say(event, answer["text"].replace("{missing}", ", ".join(missing))
                .replace("{location}", data["location"]))
        return
    try:
        if event == "SessionStart":
            drop_old_states()
        elif event == "PostToolBatch" and answer:
            note_marker(payload, answer)
    except Exception:  # the reminder matters more than the check
        pass
    if event in data["events"]:
        say(event, data["text"].replace("{location}", data["location"]))


if __name__ == "__main__":
    try:
        main()
    except Exception:  # a reflex must never block or fail the session
        pass
    sys.exit(0)

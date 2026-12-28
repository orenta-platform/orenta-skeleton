"""Generic reflex hook. What to say and what to look for comes from a file in a GitHub repository.

source.json names the repository, ref and path. That file is data and is never executed. This script knows no
rule and no list, and its only own text says that the file could not be loaded. The file has three parts:

1. Reminder: {"location": "<link>", "text": "... {location} ...", "events": ["<hook event>"]}
2. Answer check (optional), at the end of an answer of the main conversation (Stop):
   {"answer": {"marker": ["<string>"], "text": "... {missing} ... {location} ...", "checks": [<check>]}}
3. Agent check (optional):
   {"agent": {"marker": ["<string>"],
              "during": {"after": <batches>, "text": "... {count} ...", <check>},
              "handover": {"text": "... {agent} ... {missing} ...", "checks": [<check>]}}}
   "during" tells the agent itself that a line is missing since that many batches of tool calls.
   "handover" looks at the report and at what the agent wrote with its tools, and tells the main conversation
   what is missing there, before the report is used.

A check is {"name": "<label>", "line": ["<string>"], "any": ["<string>"], "not": ["<string>"],
"each": ["<string>"]}. A line matches when it holds all of "line", one of "any" and none of "not"; case does not
matter. Without "each" one matching line is enough. With "each" every one of these strings must stand, as a whole
word, in a matching line or in a list directly below it.

Checks run only in a session, or for an agent, where a marker occurred in a tool input. The hook never denies
anything, and it cannot tell whether what is written is true. Between the calls it keeps, besides the file from
the repository, only marks, counts and strings that come from that file, never the content of a message or a
tool call. The exit code is always 0.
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
MAX_TEXT = 2000
MAX_NAMED = 8
STATE_DAYS = 7
REPORT_TOOL = "SubagentHandback"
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


def valid_check(check):
    keys = [key for key in ("line", "any", "not", "each") if key in check]
    return isinstance(check["name"], str) and ("line" in keys or "any" in keys) and all(strings(check[k]) for k in keys)


def valid_part(part, name):
    """Return the optional part "answer" or "agent" if all of it is usable, else None."""
    try:
        if name == "answer":
            groups = [part]
        else:
            during = part["during"]
            if not (valid_check(during) and type(during["after"]) is int and during["after"] > 0
                    and "{count}" in during["text"]):
                return None
            groups = [part["handover"]]
        good = strings(part["marker"]) and all(
            "{missing}" in group["text"] and group["checks"] and all(valid_check(c) for c in group["checks"])
            for group in groups)
        return part if good else None
    except (TypeError, KeyError):
        return None


def parse(raw):
    """Return the usable parts of the file; raise if the reminder is broken, drop a broken check."""
    data = json.loads(raw)
    if not LOCATION.fullmatch(data["location"]) or "{location}" not in data["text"]:
        raise ValueError("location or text")
    result = {"location": data["location"], "text": data["text"],
              "events": [event for event in REMINDERS if event in data["events"]]}
    for name in ("answer", "agent"):
        part = valid_part(data.get(name), name)
        if part:
            result[name] = part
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


def digest(*parts):
    return hashlib.sha256("\n".join(str(part) for part in parts).encode()).hexdigest()[:32]


def marker_file(payload):
    return DATA / "state" / digest(payload.get("session_id"))


def agent_file(payload):
    return DATA / "state" / (digest(payload.get("session_id"), payload.get("agent_id")) + ".agent")


def notice_file(payload, own="*"):
    return "{}.{}.notice".format(digest(payload.get("session_id")), own)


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


def written(payload):
    """Return the lines of all tool inputs of a batch; a written-out \\n (printf, JSON in a command) ends one too."""
    calls = payload.get("tool_calls") or []
    return [line for call in calls for text in texts(call.get("tool_input"))
            for line in text.replace("\\n", "\n").splitlines()]


def has_marker(lines, part):
    return any(marker in line for line in lines for marker in part["marker"])


def touch(path):
    path.parent.mkdir(parents=True, exist_ok=True)
    path.touch()


def matching(check, lines):
    """Return the matching lines; for "each" also the items of a list directly below one."""
    result, listing = [], False
    for line in lines:
        low = line.casefold()
        if (all(part.casefold() in low for part in check.get("line", []))
                and ("any" not in check or any(part.casefold() in low for part in check["any"]))
                and not any(part.casefold() in low for part in check.get("not", []))):
            result.append(line)
            listing = "each" in check
        elif listing and re.match(r"\s*([-*•]|\d+[.)])\s", line):
            result.append(line)
        elif line.strip():
            listing = False
    return result


def found(checks, lines):
    """Return what the checks find: their names, or those of their "each" strings that are there."""
    result = set()
    for check in checks:
        hits = matching(check, lines)
        if "each" not in check:
            result |= {check["name"]} if hits else set()
        else:
            result |= {each for each in check["each"]
                       if any(re.search(r"(?<!\w){}(?!\w)".format(re.escape(each)), line) for line in hits)}
    return result


def missing(checks, have):
    result = []
    for check in checks:
        if "each" not in check:
            result += [] if check["name"] in have else [check["name"]]
            continue
        absent = [each for each in check["each"] if each not in have]
        if absent:
            more = len(absent) - MAX_NAMED
            result.append("{} {}{}".format(check["name"], ", ".join(absent[:MAX_NAMED]),
                                           ", … (+{})".format(more) if more > 0 else ""))
    return result


def missing_in_answer(payload, answer):
    if payload.get("stop_hook_active") or not marker_file(payload).exists():
        return []
    lines = (payload.get("last_assistant_message") or "").splitlines()
    return missing(answer["checks"], found(answer["checks"], lines))


def read_agent(payload):
    try:
        state = json.loads(agent_file(payload).read_text(encoding="utf-8"))
        return {"marker": bool(state["marker"]), "batches": int(state["batches"]), "since": int(state["since"]),
                "found": list(state["found"]), "reported": bool(state["reported"])}
    except Exception:
        return {"marker": False, "batches": 0, "since": 0, "found": [], "reported": False}


def follow_agent(event, payload, agent):
    """Keep track of an agent at work; return what to tell it, or an empty string."""
    state = read_agent(payload)
    if event == "SubagentStart":  # also when it is resumed: a new work
        write(agent_file(payload), {"marker": state["marker"], "batches": 0, "since": 0, "found": [],
                                    "reported": False})
        return ""
    lines = written(payload)
    during = agent["during"]
    state["marker"] = state["marker"] or has_marker(lines, agent)
    state["batches"] += 1
    state["since"] = 0 if found([during], lines) else state["since"] + 1
    state["found"] = sorted(set(state["found"]) | found(agent["handover"]["checks"], lines))
    write(agent_file(payload), state)
    if state["reported"]:  # what was written together with the report comes to light only now
        leave_notice(payload, agent, state, new=False)
    if (state["marker"] or marker_file(payload).exists()) and state["since"] and not state["since"] % during["after"]:
        return during["text"].replace("{count}", str(state["since"]))
    return ""


def leave_notice(payload, agent, state, new):
    """Write the notice for the main conversation, or correct one that it has not read yet."""
    path = DATA / "state" / notice_file(payload, digest(payload.get("agent_id")))
    absent = missing(agent["handover"]["checks"], state["found"])
    if absent and (new or path.exists()):
        write(path, {"agent": "{} {}".format(payload.get("agent_type"), payload.get("agent_id")), "missing": absent})
    elif not absent and path.exists():
        path.unlink()


def check_report(payload, agent, report, last):
    """Look at a report together with the work before it; "last" is the closing text when the agent stops."""
    state = read_agent(payload)
    if not state["batches"] or not (state["marker"] or marker_file(payload).exists()):
        return
    new = not (last and state["reported"])
    state["found"] = sorted(set(state["found"]) | found(agent["handover"]["checks"], report.splitlines()))
    state["reported"] = True
    write(agent_file(payload), state)
    leave_notice(payload, agent, state, new)


def take_notices(payload, agent, room):
    """Return the notices left by agents of this session, as many as fit, and remove those."""
    result = []
    for path in sorted((DATA / "state").glob(notice_file(payload)), key=lambda path: path.stat().st_mtime):
        try:
            notice = json.loads(path.read_text(encoding="utf-8"))
            text = agent["handover"]["text"].replace("{agent}", notice["agent"]) \
                .replace("{missing}", "; ".join(notice["missing"]))
            if result and len(text) + 1 > room:
                break  # the others come with the next reminder
            path.unlink()
            result.append(text)
            room -= len(text) + 1
        except Exception:
            continue
    return result


def say(event, text):
    print(json.dumps({"hookSpecificOutput": {
        "hookEventName": event,
        "additionalContext": "[repo-reflex {}] {}".format(event, text[:MAX_TEXT])}}))


def main():
    event = sys.argv[1] if len(sys.argv) > 1 else ""
    if event not in REMINDERS + ("Stop", "SubagentStop", "PreToolUse"):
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
    answer, agent = data.get("answer"), data.get("agent")
    if event == "Stop":
        absent = missing_in_answer(payload, answer) if answer else []
        if absent:
            say(event, answer["text"].replace("{missing}", ", ".join(absent))
                .replace("{location}", data["location"]))
        return
    if event == "PreToolUse":  # only looks at the report; says nothing and decides nothing
        report = (payload.get("tool_input") or {}).get("message")
        if agent and payload.get("tool_name") == REPORT_TOOL and payload.get("agent_id") and isinstance(report, str):
            check_report(payload, agent, report, last=False)
        return
    if event == "SubagentStop":  # an empty type is an internal agent of Claude Code
        if agent and payload.get("agent_id") and payload.get("agent_type"):
            check_report(payload, agent, payload.get("last_assistant_message") or "", last=True)
        return
    parts = [data["text"].replace("{location}", data["location"])] if event in data["events"] else []
    try:
        parts += extra(event, payload, answer, agent, MAX_TEXT - len("".join(parts)) - 1)
    except Exception:  # the reminder matters more than the checks
        pass
    if parts:
        say(event, " ".join(parts))


def extra(event, payload, answer, agent, room):
    """Update the marks and return what has to be said besides the reminder."""
    if event == "SessionStart":
        drop_old_states()
        return []
    if event == "PostToolBatch":
        lines = written(payload)
        if any(has_marker(lines, part) for part in (answer, agent) if part) and not payload.get("agent_id"):
            touch(marker_file(payload))
    if not agent:
        return []
    if payload.get("agent_id"):
        told = follow_agent(event, payload, agent) if event in ("SubagentStart", "PostToolBatch") else ""
        return [told] if told else []
    return take_notices(payload, agent, room) if event in ("UserPromptSubmit", "PostToolBatch") else []


if __name__ == "__main__":
    try:
        main()
    except Exception:  # a reflex must never block or fail the session
        pass
    sys.exit(0)

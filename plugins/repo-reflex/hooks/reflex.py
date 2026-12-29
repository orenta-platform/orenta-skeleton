"""Run hooks that a file in a GitHub repository describes as data.

This script only knows how to look, remember, count and speak. Which hooks there are, what they look for and what
they say is in the file that source.json names. That file is data: it is parsed as JSON and never executed, and
nothing in it can start a program, name a path or open an address. See README.md for its fields.

It reads the event from stdin. Between the calls it keeps, per session and per agent, only names, counters and
strings that come from the file, never the content of a message or a tool call. The exit code is always 0.
"""

import hashlib
import json
import os
import re
import subprocess
import sys
import time
from pathlib import Path

SPEAK = ("SessionStart", "UserPromptSubmit", "UserPromptExpansion", "SubagentStart", "PreToolUse", "PostToolUse",
         "PostToolUseFailure", "PostToolBatch", "Stop", "SubagentStop", "PostModelSwitch")
# How Claude Code wants to hear a refusal differs from event to event.
DENY_PERMISSION = ("PreToolUse", "PreSkillShellCommand", "PreModelSwitch")
DENY_DECISION = ("PermissionRequest",)
DENY_BLOCK = ("UserPromptSubmit", "UserPromptExpansion", "TaskCreated", "TaskCompleted", "TeammateIdle",
              "ConfigChange", "PreCompact", "Elicitation", "ElicitationResult")
DENY = DENY_PERMISSION + DENY_DECISION + DENY_BLOCK
SILENT = ("Setup", "InstructionsLoaded", "MessageDisplay", "PermissionDenied", "Notification", "StopFailure",
          "Interrupt", "CwdChanged", "DirectoryAdded", "FileChanged", "PostCompact", "SessionEnd")
# WorktreeCreate and WorktreeRemove are left out: a hook there replaces what git does.
EVENTS = tuple(dict.fromkeys(SPEAK + DENY + SILENT))
FETCH = ("SessionStart", "UserPromptSubmit", "PostToolBatch")  # only these ask GitHub; others must be quick
FRESH = ("SessionStart", "UserPromptSubmit")  # these fetch the file again even if the last try just failed
DELIVER = ("UserPromptSubmit", "PostToolBatch")  # here the main conversation hears what was left for it
SOURCES = ("input", "answer", "prompt", "event")
COMMON = ("session_id", "transcript_path", "agent_transcript_path", "cwd", "permission_mode", "hook_event_name",
          "agent_id")
LISTS = ("on", "tools", "if_found", "if_missing", "if_kept", "if_not_kept", "keep", "mark", "forget", "count", "reset")
TEXTS = ("say", "tell_main", "deny")
FIELDS = LISTS + TEXTS + ("note", "who", "read", "if_every")
MAX_AGE = 300
MAX_TEXT = 2000
MAX_NAMED = 8
STATE_DAYS = 7
ROOT = Path(__file__).resolve().parents[1]
DATA = Path(os.environ.get("CLAUDE_PLUGIN_DATA") or Path.home() / ".cache" / "repo-reflex")
STATE = DATA / "state"


# --- the file ---------------------------------------------------------------------------------------------------

def source_url():
    source = json.loads((ROOT / "source.json").read_text(encoding="utf-8"))
    parts = (source["repository"], source["ref"], source["path"])
    if not all(re.fullmatch(r"[\w.-]+(/[\w.-]+)*", part) and ".." not in part for part in parts):
        raise ValueError("source.json")
    return "https://raw.githubusercontent.com/{}/{}/{}".format(*parts)


def strings(value):
    return isinstance(value, list) and bool(value) and all(isinstance(v, str) and v for v in value)


def pattern_error(pattern):
    if not isinstance(pattern, dict) or not isinstance(pattern.get("name"), str):
        return "name fehlt"
    unknown = set(pattern) - {"name", "line", "any", "not", "each", "note"}
    if unknown:
        return "unbekanntes Feld " + ", ".join(sorted(unknown))
    if not all(strings(pattern[key]) for key in ("line", "any", "not", "each") if key in pattern):
        return "line, any, not und each sind Listen von Texten"
    return "" if "line" in pattern or "any" in pattern else "line oder any fehlt"


def hook_error(hook, patterns):
    if not isinstance(hook, dict):
        return "kein Objekt"
    unknown = set(hook) - set(FIELDS)
    if unknown:
        return "unbekanntes Feld " + ", ".join(sorted(unknown))
    if not all(strings(hook[key]) for key in LISTS if key in hook):
        return ", ".join(key for key in LISTS if key in hook and not strings(hook[key])) + ": Liste von Texten erwartet"
    if not all(isinstance(hook[key], str) and hook[key] for key in TEXTS if key in hook):
        return "say, tell_main und deny sind Texte"
    wrong = set(hook.get("on", ["?"])) - set(EVENTS)
    if wrong:
        return "on: unbekanntes Ereignis " + ", ".join(sorted(wrong))
    if hook.get("who", "main") not in ("main", "agent"):
        return "who ist main oder agent"
    if "read" in hook and hook["read"] not in SOURCES:
        return "read ist " + ", ".join(SOURCES)
    named = [name for key in ("if_found", "if_missing", "keep") for name in hook.get(key, [])]
    if set(named) - set(patterns):
        return "unbekanntes Muster " + ", ".join(sorted(set(named) - set(patterns)))
    if ("if_found" in hook or "keep" in hook) and "read" not in hook:
        return "if_found und keep brauchen read"
    every = hook.get("if_every")
    if every is not None and not (isinstance(every, dict) and set(every) == {"counter", "n"} and type(every["n"]) is int
                                  and every["n"] > 0 and isinstance(every["counter"], str)):
        return "if_every braucht counter und n"
    cannot = [event for event in hook["on"] if event not in DENY]
    if "deny" in hook and cannot:
        return "deny geht nicht bei " + ", ".join(cannot)
    cannot = [event for event in hook["on"] if event not in SPEAK + ("PreCompact",)]
    if "say" in hook and cannot:
        return "say geht nicht bei {}, nimm tell_main".format(", ".join(cannot))
    if "tell_main" in hook and hook.get("who") != "agent" and any(event in SPEAK for event in hook["on"]):
        return "tell_main braucht hier who: agent"
    return ""


def loose_names(hooks):
    """Return names that a hook asks for but no hook ever remembers or counts: usually a slip of the pen."""
    kept = {name for hook in hooks for key in ("keep", "mark") for name in hook.get(key, [])}
    counted = {name for hook in hooks for name in hook.get("count", [])}
    asked = {name for hook in hooks for key in ("if_kept", "if_not_kept") for name in hook.get(key, [])}
    return sorted(asked - kept) + sorted({hook["if_every"]["counter"] for hook in hooks if "if_every" in hook} - counted)


def parse(raw):
    """Return texts, patterns, usable hooks and what could not be understood. Raise if it is no such file."""
    data = json.loads(raw)
    if not isinstance(data["hooks"], list) or not isinstance(data.get("patterns", {}), dict):
        raise ValueError("hooks or patterns")
    errors, patterns, hooks = [], {}, []
    for name, pattern in data.get("patterns", {}).items():
        error = pattern_error(pattern)
        if error:
            errors.append("patterns.{}: {}".format(name, error))
        else:
            patterns[name] = pattern
    for number, hook in enumerate(data["hooks"], 1):
        error = hook_error(hook, patterns)
        if error:
            errors.append("hooks, Nr. {}: {}".format(number, error))
        else:
            hooks.append(hook)
    loose = loose_names(hooks)
    if loose and not errors:
        errors.append("nirgends gemerkt oder gezählt: " + ", ".join(loose))
    unknown = [key for key, value in data.items() if not isinstance(value, str)
               and key not in ("patterns", "hooks", "events")]
    if unknown:
        errors.append("unbekannter Teil " + ", ".join(unknown))
    texts = {key: value for key, value in data.items() if isinstance(value, str)}
    return {"texts": texts, "patterns": patterns, "hooks": hooks, "errors": errors}


def write(path, content):
    try:
        path.parent.mkdir(parents=True, exist_ok=True)
        part = path.with_name("{}.{}.tmp".format(path.name, os.getpid()))
        part.write_text(json.dumps(content), encoding="utf-8")
        os.replace(part, path)
    except OSError:
        pass


def load(url, event):
    """Return the parsed file, or None if there is neither a usable reply nor a stored copy."""
    copy, tried = DATA / "file.json", DATA / "last-try"
    stored = None
    try:
        saved = json.loads(copy.read_text(encoding="utf-8"))
        stored = parse(saved["raw"]) if saved["url"] == url else None
    except Exception:
        pass
    try:
        recent = 0 <= time.time() - tried.stat().st_mtime < MAX_AGE
    except OSError:
        recent = False
    if event not in FETCH:
        return stored
    if recent and (stored is not None or event not in FRESH):
        return stored
    try:
        DATA.mkdir(parents=True, exist_ok=True)
        tried.touch()
    except OSError:
        pass
    try:
        raw = subprocess.run(["curl", "-fsS", "--proto", "=https", "--max-time", "4", "--max-filesize", "100000", url],
                             capture_output=True, timeout=6, check=True).stdout.decode("utf-8")
        data = parse(raw)
    except Exception:
        return stored
    write(copy, {"url": url, "raw": raw})
    return data


# --- looking ----------------------------------------------------------------------------------------------------

def leaves(value):
    """Yield every string inside a tool input."""
    if isinstance(value, str):
        yield value
    elif isinstance(value, dict):
        for item in value.values():
            yield from leaves(item)
    elif isinstance(value, list):
        for item in value:
            yield from leaves(item)


def tool_calls(payload):
    calls = payload.get("tool_calls") if "tool_calls" in payload else [payload] if payload.get("tool_name") else []
    return [call for call in calls if isinstance(call, dict)] if isinstance(calls, list) else []


def read(source, payload, tools):
    """Return the lines a hook looks at. A written-out line end in a tool input (printf, JSON) ends a line too."""
    if source == "input":
        calls = [call for call in tool_calls(payload) if not tools or call.get("tool_name") in tools]
        return [line for call in calls for text in leaves(call.get("tool_input"))
                for line in text.replace("\\n", "\n").splitlines()]
    if source == "event":  # "field: value" for all that the event itself brings
        return [line for key, value in payload.items() if key not in COMMON
                for text in leaves(value if isinstance(value, (str, dict, list)) else json.dumps(value))
                for line in "{}: {}".format(key, text.replace("\\n", "\n")).splitlines()]
    text = payload.get({"answer": "last_assistant_message", "prompt": "prompt"}.get(source))
    return text.splitlines() if isinstance(text, str) else []


def matching(pattern, lines):
    """Return the matching lines; with "each" also the items of a list below one."""
    result, listing = [], False
    for line in lines:
        low = line.casefold()
        if (all(part.casefold() in low for part in pattern.get("line", []))
                and ("any" not in pattern or any(part.casefold() in low for part in pattern["any"]))
                and not any(part.casefold() in low for part in pattern.get("not", []))):
            result.append(line)
            listing = "each" in pattern
        elif listing and re.match(r"\s*([-*•]|\d+[.)])\s", line):
            result.append(line)
        elif line.strip():
            listing = False
    return result


def found(name, pattern, lines):
    """Return what is there: the name of the pattern, or "name/entry" for each entry of "each"."""
    hits = matching(pattern, lines)
    if "each" not in pattern:
        return {name} if hits else set()
    return {"{}/{}".format(name, each) for each in pattern["each"]
            if any(re.search(r"(?<!\w){}(?!\w)".format(re.escape(each)), line) for line in hits)}


def complete(name, patterns, have):
    """Tell whether a name is there; a pattern with "each" is there when all its entries are."""
    each = patterns.get(name, {}).get("each")
    return name in have or bool(each) and all("{}/{}".format(name, entry) in have for entry in each)


def missing(names, patterns, have):
    """Return, in words, what of these patterns is not in "have"."""
    result = []
    for name in names:
        pattern = patterns.get(name)
        if not pattern:
            continue
        if "each" not in pattern:
            result += [] if name in have else [pattern["name"]]
            continue
        absent = [each for each in pattern["each"] if "{}/{}".format(name, each) not in have]
        if absent:
            more = len(absent) - MAX_NAMED
            result.append("{} {}{}".format(pattern["name"], ", ".join(absent[:MAX_NAMED]),
                                           ", … (+{})".format(more) if more > 0 else ""))
    return result


# --- remembering ------------------------------------------------------------------------------------------------

def digest(*parts):
    return hashlib.sha256("\n".join(str(part) for part in parts).encode()).hexdigest()[:32]


class Memory:
    """What is kept for one actor: the main conversation of a session, or one of its agents."""

    def __init__(self, session, agent=None):
        self.path = STATE / (digest(session, agent) + ".json" if agent else digest(session) + ".json")
        try:
            saved = json.loads(self.path.read_text(encoding="utf-8"))
            self.kept, self.counters = set(saved["kept"]), dict(saved["counters"])
        except Exception:
            self.kept, self.counters = set(), {}
        self.before = self.content()

    def content(self):
        return {"kept": sorted(self.kept), "counters": self.counters.copy()}

    def forget(self, name):
        self.kept = {kept for kept in self.kept if kept != name and not kept.startswith(name + "/")}

    def save(self):
        if self.content() != self.before:
            write(self.path, self.content())


def drop_old_states():
    try:
        for path in STATE.iterdir():
            if time.time() - path.stat().st_mtime > STATE_DAYS * 86400:
                path.unlink()
    except OSError:
        pass


class Lock:
    """Let hooks of tool calls that run side by side take turns; where that is not possible, go on without."""

    def __enter__(self):
        self.file = None
        try:
            import fcntl
            STATE.mkdir(parents=True, exist_ok=True)
            self.file = open(DATA / "lock", "w")
            for _ in range(40):
                try:
                    fcntl.flock(self.file, fcntl.LOCK_EX | fcntl.LOCK_NB)
                    break
                except OSError:
                    time.sleep(0.05)
        except Exception:
            pass

    def __exit__(self, *_):
        if self.file:
            self.file.close()


# --- running the hooks ------------------------------------------------------------------------------------------

def fill(text, values, texts):
    """Put values into a text; a text of the file may itself hold the name of another one."""
    for _ in range(2):
        text = re.sub(r"\{(\w+)\}", lambda m: str(values.get(m[1], texts.get(m[1], m[0]))), text)
    return text


def run(event, payload, data):
    """Run the hooks for this event in the order of the file. Return what to say and why to deny."""
    session, agent = payload.get("session_id"), payload.get("agent_id")
    own = Memory(session, agent)
    shared = Memory(session) if agent else own
    said, denied = [], ""
    for number, hook in enumerate(data["hooks"]):
        tools = hook.get("tools")
        if (event not in hook["on"] or hook.get("who") not in (None, "agent" if agent else "main")
                or tools and not any(call.get("tool_name") in tools for call in tool_calls(payload))):
            continue
        lines = read(hook.get("read"), payload, tools)
        seen = {name: found(name, data["patterns"][name], lines)
                for key in ("if_found", "if_missing", "keep") for name in hook.get(key, [])}
        values = {"agent": "{} {}".format(payload.get("agent_type"), agent) if agent else "", "event": event}
        if not all(complete(name, data["patterns"], seen[name]) for name in hook.get("if_found", [])):
            continue
        kept = [name for name in hook.get("if_kept", []) + hook.get("if_not_kept", [])
                if complete(name, data["patterns"], own.kept) or complete(name, data["patterns"], shared.kept)]
        if not all(name in kept for name in hook.get("if_kept", [])):
            continue
        if any(name in kept for name in hook.get("if_not_kept", [])):
            continue
        if "if_missing" in hook:
            absent = missing(hook["if_missing"], data["patterns"], own.kept.union(*seen.values()))
            if not absent:
                continue
            values["missing"] = "; ".join(absent)
        if "if_every" in hook:
            values["count"] = own.counters.get(hook["if_every"]["counter"], 0)
            if not values["count"] or values["count"] % hook["if_every"]["n"]:
                continue
        for name in hook.get("keep", []):
            own.kept |= seen[name]
        own.kept |= set(hook.get("mark", []))
        if "forget" in hook and agent:
            settle_notices(session, agent, own, data, hook["forget"])
        for name in hook.get("forget", []):
            own.forget(name)
        for name in hook.get("count", []):
            own.counters[name] = own.counters.get(name, 0) + 1
        for name in hook.get("reset", []):
            own.counters.pop(name, None)
        if "say" in hook:
            said.append(fill(hook["say"], values, data["texts"]))
        if "tell_main" in hook and (agent or event not in SPEAK):
            write(STATE / "{}.{}.{}.notice".format(digest(session), digest(agent), number),
                  {"text": hook["tell_main"], "values": values, "agent": agent,
                   "missing": hook.get("if_missing") if agent else None})
        denied = denied or fill(hook.get("deny", ""), values, data["texts"])
    own.save()
    return said, denied


def settle_notices(session, agent, own, data, names):
    """Fix what is still to be said about these patterns, before the agent forgets them."""
    for path in STATE.glob("{}.{}.*.notice".format(digest(session), digest(agent))):
        try:
            notice = json.loads(path.read_text(encoding="utf-8"))
            if not set(notice["missing"] or []) & set(names):
                continue
            absent = missing(notice["missing"], data["patterns"], own.kept)
            if absent:
                notice["values"]["missing"], notice["missing"] = "; ".join(absent), None
                write(path.with_name("{}.{}.notice".format(path.name[:-7], time.time_ns())), notice)
            path.unlink()
        except Exception:
            continue


def take_notices(session, data, room):
    """Return what agents left for the main conversation, as much as fits; the rest comes next time."""
    result = []
    for path in sorted(STATE.glob(digest(session) + ".*.notice"), key=lambda path: path.stat().st_mtime):
        try:
            notice = json.loads(path.read_text(encoding="utf-8"))
            values = notice["values"]
            if notice["missing"]:  # what the agent wrote together with its report was not yet known then
                absent = missing(notice["missing"], data["patterns"], Memory(session, notice["agent"]).kept)
                if not absent:
                    path.unlink()
                    continue
                values["missing"] = "; ".join(absent)
            text = fill(notice["text"], values, data["texts"])
            if result and len(text) + 1 > room:
                break
            path.unlink()
            result.append(text)
            room -= len(text) + 1
        except Exception:
            continue
    return result


def answer(event, text, denied=""):
    """Print what Claude Code expects at this event, or nothing."""
    text = "[repo-reflex {}] {}".format(event, text[:MAX_TEXT]) if text else ""
    denied = "[repo-reflex] " + denied[:MAX_TEXT] if denied else ""
    if event == "PreCompact" and text and not denied:
        print(text)  # plain text here is an instruction for the summary
        return
    result, output = {}, {}
    if text and event in SPEAK:
        output["additionalContext"] = text
    if denied and event in DENY_PERMISSION:
        output.update(permissionDecision="deny", permissionDecisionReason=denied)
    elif denied and event in DENY_DECISION:
        output["decision"] = {"behavior": "deny", "message": denied}
    elif denied and event in DENY_BLOCK:
        result = {"decision": "block", "reason": denied}
    if output:
        result["hookSpecificOutput"] = {"hookEventName": event, **output}
    if result:
        print(json.dumps(result))


def main():
    event = sys.argv[1] if len(sys.argv) > 1 else ""
    if event not in EVENTS:
        return
    try:
        payload = json.loads(sys.stdin.read())
    except ValueError:
        payload = {}
    if not isinstance(payload, dict):
        payload = {}
    if event == "SubagentStop" and not payload.get("agent_type"):
        return  # an internal agent of Claude Code
    data = load(source_url(), event)
    if data is None:
        if event in FRESH:
            answer(event, "Die Hooks aus dem Repo konnten nicht geladen werden (Ort: source.json im Plugin).")
        return
    listens = event in DELIVER and not payload.get("agent_id")
    if not listens and event != "SessionStart" and not any(event in hook["on"] for hook in data["hooks"]):
        return
    with Lock():
        if event == "SessionStart":
            drop_old_states()
        said, denied = run(event, payload, data)
        if event in FRESH and data["errors"]:
            said.append("Nicht verstanden in der Datei im Repo: {}.".format("; ".join(data["errors"][:5])))
        if listens:
            said += take_notices(payload.get("session_id"), data, MAX_TEXT - len(" ".join(said)) - 1)
    if payload.get("stop_hook_active"):
        said = []  # it was said already; never keep Claude going a second time
    answer(event, " ".join(said), denied)


if __name__ == "__main__":
    try:
        main()
    except Exception:  # a hook must never block or fail the session by mistake
        pass
    sys.exit(0)

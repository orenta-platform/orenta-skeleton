"""Tests for the concept reminder hook: python3 -m unittest discover -s .claude/hooks"""

import json
import os
import shutil
import subprocess
import sys
import tempfile
import unittest
from pathlib import Path

HOOKS = Path(__file__).resolve().parent
SCRIPT = HOOKS / "concept_reminder.py"
EVENTS = ("SessionStart", "UserPromptSubmit", "SubagentStart", "PostToolUse", "PostToolUseFailure")
LOCATION = "https://example.org/concept"
SECRET = "DO-NOT-LOG-7f3a"


class ConceptReminderTest(unittest.TestCase):
    def setUp(self):
        temp = tempfile.TemporaryDirectory()
        self.addCleanup(temp.cleanup)
        self.root = Path(temp.name)
        (self.root / ".claude").mkdir()
        self.write_concept({"location": LOCATION, "version": "f1"})

    def write_concept(self, content):
        text = content if isinstance(content, str) else json.dumps(content)
        (self.root / ".claude" / "concept.json").write_text(text, encoding="utf-8")

    def run_hook(self, event, stdin=None):
        if stdin is None:
            stdin = json.dumps({"hook_event_name": event})
        env = dict(os.environ, CLAUDE_PROJECT_DIR=str(self.root))
        result = subprocess.run([sys.executable, "-I", str(SCRIPT), event], input=stdin,
                                capture_output=True, text=True, env=env, check=False)
        self.assertEqual(0, result.returncode, result.stderr)
        self.assertEqual("", result.stderr)
        return result.stdout

    def context(self, event, stdin=None):
        output = json.loads(self.run_hook(event, stdin))
        self.assertEqual({"hookSpecificOutput"}, set(output))
        self.assertEqual(event, output["hookSpecificOutput"]["hookEventName"])
        return output["hookSpecificOutput"]["additionalContext"]

    def log(self):
        path = self.root / ".claude" / "hook-log" / "hooks.jsonl"
        return [json.loads(line) for line in path.read_text(encoding="utf-8").splitlines()]

    def test_every_event_reminds_and_is_recorded(self):
        for event in EVENTS:
            self.assertEqual(
                f"Wende das Konzept auf diesen Schritt an. Ort: {LOCATION}. Fassung: f1.",
                self.context(event))
        self.assertEqual(list(EVENTS), [entry["event"] for entry in self.log()])
        self.assertEqual({"f1"}, {entry["version"] for entry in self.log()})

    def test_actor_and_tool(self):
        self.context("PostToolUse", json.dumps({"tool_name": "Read"}))
        self.context("PostToolUse", json.dumps({"tool_name": "Bash", "agent_id": "a1"}))
        self.assertEqual([("main", "Read"), ("subagent", "Bash")],
                         [(entry["actor"], entry["tool"]) for entry in self.log()])

    def test_no_content_in_log_or_output(self):
        payload = json.dumps({"prompt": SECRET, "tool_name": "Bash", "cwd": SECRET,
                              "tool_input": {"command": SECRET},
                              "tool_response": {"stdout": SECRET}, "error": SECRET})
        for event in EVENTS:
            self.assertNotIn(SECRET, self.run_hook(event, payload))
        self.assertEqual({"time", "event", "actor", "tool", "version"},
                         {key for entry in self.log() for key in entry})
        for path in self.root.rglob("*"):
            if path.is_file():
                self.assertNotIn(SECRET, path.read_text(encoding="utf-8"))

    def test_placeholder_version_is_named(self):
        self.write_concept({"location": LOCATION, "version": "noch nicht angenommen"})
        self.assertIn("Fassung: noch nicht angenommen.", self.context("SessionStart"))

    def test_missing_version_is_named(self):
        for version in (None, "", 7, "two\nlines"):
            self.write_concept({"location": LOCATION, "version": version})
            self.assertIn("Fassung: fehlt", self.context("UserPromptSubmit"))
        self.assertEqual({"fehlt"}, {entry["version"] for entry in self.log()})

    def test_missing_or_broken_concept_file(self):
        for content in ("{broken", "[]", "", None):
            if content is None:
                (self.root / ".claude" / "concept.json").unlink()
            else:
                self.write_concept(content)
            for event in EVENTS:
                line = self.context(event)
                self.assertIn("Ort: fehlt", line)
                self.assertIn("Fassung: fehlt", line)

    def test_broken_input(self):
        for stdin in ("", "not json", "[1]"):
            self.context("PostToolUse", stdin)

    def test_unwritable_log_still_reminds(self):
        (self.root / ".claude" / "hook-log").write_text("a file, not a folder", encoding="utf-8")
        self.assertIn(LOCATION, self.context("SessionStart"))

    def test_unknown_event_is_silent(self):
        self.assertEqual("", self.run_hook("Stop"))

    def test_settings_register_every_event_and_never_fail(self):
        settings = json.loads((HOOKS.parent / "settings.json").read_text(encoding="utf-8"))
        self.assertEqual({"hooks"}, set(settings))
        self.assertEqual(set(EVENTS), set(settings["hooks"]))
        (self.root / ".claude" / "hooks").mkdir()
        installed = self.root / ".claude" / "hooks" / SCRIPT.name
        env = dict(os.environ, CLAUDE_PROJECT_DIR=str(self.root))
        for present in (True, False):
            if present:
                shutil.copy(SCRIPT, installed)
            else:
                installed.unlink()
            for event, groups in settings["hooks"].items():
                self.assertNotIn("matcher", groups[0])
                result = subprocess.run(["sh", "-c", groups[0]["hooks"][0]["command"]], input="{}",
                                        capture_output=True, text=True, env=env, check=False)
                self.assertEqual(0, result.returncode, event)
                self.assertEqual(present, LOCATION in result.stdout, event)


if __name__ == "__main__":
    unittest.main()

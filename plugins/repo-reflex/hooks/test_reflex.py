"""Tests for the reflex hook: python3 -m unittest discover -s plugins/repo-reflex/hooks"""

import json
import os
import subprocess
import sys
import tempfile
import time
import unittest
from pathlib import Path

HERE = Path(__file__).resolve().parent
SCRIPT = HERE / "reflex.py"
CONFIG = HERE.parents[2] / ".claude" / "reflexes.json"
MARKER = "https://claude.ai/artifact/5Z7jQspkE4bCYSw2SrcE91"
STEP = "Schritt 1 | 10:00:00 | erreicht | R102 | keiner | Abstand: keiner | offen: nichts"
SECRET = "DO-NOT-STORE-7f3a"


class ReflexTest(unittest.TestCase):
    def setUp(self):
        temp = tempfile.TemporaryDirectory()
        self.addCleanup(temp.cleanup)
        self.root = Path(temp.name)
        self.served = self.root / "served"
        self.served.write_text(CONFIG.read_text(encoding="utf-8"), encoding="utf-8")
        curl = self.root / "curl"
        curl.write_text('#!/bin/sh\ncat "{}"\n'.format(self.served), encoding="utf-8")
        curl.chmod(0o755)

    def run_hook(self, event, stdin=None, **payload):
        payload = {"session_id": "s", "hook_event_name": event, **payload}
        env = dict(os.environ, CLAUDE_PLUGIN_DATA=str(self.root / "data"),
                   PATH="{}:{}".format(self.root, os.environ["PATH"]))
        result = subprocess.run([sys.executable, "-I", str(SCRIPT), event], env=env, text=True, check=False,
                                input=json.dumps(payload) if stdin is None else stdin, capture_output=True)
        self.assertEqual((0, ""), (result.returncode, result.stderr))
        if not result.stdout:
            return ""
        output = json.loads(result.stdout)["hookSpecificOutput"]
        self.assertEqual(event, output["hookEventName"])
        return output["additionalContext"]

    def batch(self, *inputs, **payload):
        return self.run_hook("PostToolBatch", tool_calls=[
            {"tool_name": "T", "tool_input": i, "tool_response": SECRET} for i in inputs], **payload)

    def test_reminders(self):
        for event in ("SessionStart", "UserPromptSubmit", "SubagentStart", "PostToolBatch"):
            self.assertIn(MARKER, self.run_hook(event))

    def test_missing_line_is_named_once(self):
        self.batch({"url": MARKER})
        self.assertIn("Schrittzeile", self.run_hook("Stop", last_assistant_message="fertig"))
        self.assertEqual("", self.run_hook("Stop", last_assistant_message="fertig", stop_hook_active=True))

    def test_line_must_be_in_the_answer(self):
        self.batch({"url": MARKER, "text": STEP})
        self.assertEqual("", self.run_hook("Stop", last_assistant_message="Text\n*" + STEP + "*"))
        self.assertIn("Schrittzeile", self.run_hook("Stop", last_assistant_message="fertig"))

    def test_line_without_distance_counts(self):
        self.batch({"url": MARKER})
        self.assertEqual("", self.run_hook("Stop", last_assistant_message="Schritt 1 | 10:00:00 | R80 | erfüllt"))
        self.assertNotEqual("", self.run_hook("Stop", last_assistant_message="| Schritt | Aufgabe |"))

    def test_strings_on_different_lines_do_not_count(self):
        self.batch({"url": MARKER})
        self.assertNotEqual("", self.run_hook("Stop", last_assistant_message="Schritt\n | \n10:00"))

    def test_every_answer_after_the_marker_is_checked(self):
        self.batch({"url": MARKER})
        for _ in range(2):  # a new message or the report of an agent
            self.run_hook("UserPromptSubmit")
            self.assertIn("Schrittzeile", self.run_hook("Stop", last_assistant_message="ohne Werkzeug"))

    def test_silent_without_marker(self):
        self.batch({"command": "ls"})
        self.assertEqual("", self.run_hook("Stop", last_assistant_message="fertig"))
        self.batch({"url": MARKER}, session_id="other")
        self.assertEqual("", self.run_hook("Stop", last_assistant_message="fertig"))

    def test_marker_in_a_tool_result_does_not_count(self):
        self.run_hook("PostToolBatch", tool_calls=[{"tool_input": {}, "tool_response": MARKER}])
        self.assertEqual("", self.run_hook("Stop", last_assistant_message="fertig"))

    def test_agents_are_not_checked(self):
        self.batch({"url": MARKER}, agent_id="a1")
        self.assertEqual("", self.run_hook("SubagentStop", agent_id="a1", agent_type="x", last_assistant_message="x"))

    def test_no_content_is_stored(self):
        self.batch({"url": MARKER, "text": SECRET})
        self.run_hook("Stop", last_assistant_message=SECRET)
        for path in (self.root / "data").rglob("*"):
            if path.is_file():
                self.assertNotIn(SECRET, path.read_text(encoding="utf-8"))

    def test_old_file_or_broken_check_keeps_the_reminder(self):
        data = json.loads(CONFIG.read_text(encoding="utf-8"))
        for answer in (None, [], {}, {"marker": [], "text": "{missing}", "checks": []},
                         {"marker": ["x"], "text": "{missing}", "checks": [{"name": "x"}]}):
            data["answer"] = answer
            self.served.write_text(json.dumps(data), encoding="utf-8")
            old = time.time() - 600
            if (self.root / "data").exists():
                os.utime(self.root / "data" / "last-try", (old, old))
            self.assertIn(MARKER, self.batch({"url": MARKER}))
            self.assertEqual("", self.run_hook("Stop", last_assistant_message="x"))

    def test_broken_input(self):
        for stdin in ("", "x", "[1]", '{"tool_calls": 5}', '{"tool_calls": [1]}'):
            self.assertIn(MARKER, self.run_hook("PostToolBatch", stdin=stdin))
            self.assertEqual("", self.run_hook("Stop", stdin=stdin))


if __name__ == "__main__":
    unittest.main()

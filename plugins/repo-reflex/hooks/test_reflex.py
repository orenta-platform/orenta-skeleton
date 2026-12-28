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
STEP = "Schritt 1 | 10:00:00 | erreicht | R102 | erfüllt | Abstand: keiner"
CONFIRMED = "Anwendung bestätigt | 3 Schritte | Reflexliste 1 | Befunde gegen mich: 0"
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

    def test_line_in_the_answer_or_in_a_tool_input(self):
        self.batch({"url": MARKER})
        self.assertEqual("", self.run_hook("Stop", last_assistant_message="Text\n*" + STEP + "*"))
        self.batch({"payload": {"ops": [{"content": "a\n" + STEP}]}})
        self.assertEqual("", self.run_hook("Stop", last_assistant_message="fertig"))

    def test_strings_on_different_lines_do_not_count(self):
        self.batch({"url": MARKER})
        self.assertNotEqual("", self.run_hook("Stop", last_assistant_message="Schritt\n | \nAbstand"))

    def test_new_message_starts_a_new_work(self):
        self.batch({"url": MARKER, "text": STEP})
        self.run_hook("UserPromptSubmit")
        self.assertEqual("", self.run_hook("Stop", last_assistant_message="nur geredet"))
        self.batch({"command": "ls"})
        self.assertIn("Schrittzeile", self.run_hook("Stop", last_assistant_message="fertig"))

    def test_silent_without_marker(self):
        self.batch({"command": "ls"})
        self.assertEqual("", self.run_hook("Stop", last_assistant_message="fertig"))
        self.batch({"url": MARKER}, session_id="other")
        self.assertEqual("", self.run_hook("Stop", last_assistant_message="fertig"))

    def test_marker_in_a_tool_result_does_not_count(self):
        self.run_hook("PostToolBatch", tool_calls=[{"tool_input": {}, "tool_response": MARKER}])
        self.assertEqual("", self.run_hook("Stop", last_assistant_message="fertig"))

    def test_waiting_for_an_agent_is_no_handover(self):
        self.batch({"url": MARKER})
        waiting = [{"type": "subagent", "status": "running"}]
        self.assertEqual("", self.run_hook("Stop", last_assistant_message="läuft", background_tasks=waiting))
        shell = [{"type": "shell", "status": "running"}]
        self.assertNotEqual("", self.run_hook("Stop", last_assistant_message="x", background_tasks=shell))

    def test_subagent(self):
        self.batch({"url": MARKER})
        agent = {"agent_id": "a1", "agent_type": "general-purpose"}
        self.run_hook("SubagentStart", **agent)
        self.assertEqual("", self.run_hook("SubagentStop", last_assistant_message="x", **agent))
        self.batch({"command": "ls"}, agent_id="a1")
        text = self.run_hook("SubagentStop", last_assistant_message="x", **agent)
        self.assertIn("Schrittzeile, Bestätigung", text)
        done = STEP + "\n" + CONFIRMED
        self.assertEqual("", self.run_hook("SubagentStop", last_assistant_message=done, **agent))
        self.assertEqual("", self.run_hook("SubagentStop", last_assistant_message="x", agent_id="a1", agent_type=""))

    def test_no_content_is_stored(self):
        self.batch({"url": MARKER, "text": SECRET})
        self.run_hook("Stop", last_assistant_message=SECRET)
        for path in (self.root / "data").rglob("*"):
            if path.is_file():
                self.assertNotIn(SECRET, path.read_text(encoding="utf-8"))

    def test_old_file_or_broken_handover_keeps_the_reminder(self):
        data = json.loads(CONFIG.read_text(encoding="utf-8"))
        for handover in (None, [], {}, {"marker": [], "text": "{missing}", "checks": {}},
                         {"marker": ["x"], "text": "{missing}", "checks": {"Stop": [{"name": "x"}]}}):
            data["handover"] = handover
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

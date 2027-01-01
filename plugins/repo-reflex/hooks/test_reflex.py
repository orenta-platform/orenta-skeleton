"""Tests for the reflex hook: python3 -m unittest discover -s plugins/repo-reflex/hooks"""

import json
import os
import re
import runpy
import shutil
import subprocess
import sys
import tempfile
import time
import unittest
from pathlib import Path

HERE = Path(__file__).resolve().parent
SCRIPT = HERE / "reflex.py"
CONFIG = HERE.parents[2] / ".claude" / "reflexes.json"
DATA = json.loads(CONFIG.read_text(encoding="utf-8"))
MARKER = DATA["location"]
RULES = ["R7", "R33", "R901"]  # any rules will do: the file does not know which ones the reflex list has
# The forms are taken from the file, which is generated from the concept, so that no form is written here again.
WORD = DATA["patterns"]["schrittzeile"]["line"][0]
CONFIRMED, HEADING = DATA["patterns"]["schrittzeile"]["not"]
JUDGED = DATA["patterns"]["reflexliste"]["line"][0]
CHECK, PARTS = DATA["patterns"]["reflexe_feld"]["any"][0][:-2], DATA["patterns"]["reflexe_feld"]["line"][1:]
VERSION = DATA["patterns"]["bestaetigung"]["any"][3]  # the word before the version and its first digit
LOG = DATA["patterns"]["journale_feld"]["any"][0].split(" ")[0]
LOGS = [form[len(LOG) + 1:] for form in DATA["patterns"]["journale_feld"]["any"] if form.startswith(LOG + " ")]
STEP = WORD + " 1 | 10:00:00 | erreicht | R102 | keiner | Abstand: keiner | offen: nichts"
CHECKED = "{} | {} 53 von 53 {}, 7 {}, {} ergebnis.md".format(STEP, CHECK, *PARTS)
LOGGED = " | {} {}".format(LOG, LOGS[0])
TRACE = "\n".join("{} | {} | Beleg".format(rule, JUDGED) for rule in RULES)
UNCHECKED = ("Unter der Antwort fehlt: Abgleich der Reflexliste. Lies das Konzept und befolge R102. "
             "Inhaltsverzeichnis: " + MARKER + ".")
UNLOGGED = "Es fehlt: Journale. Lies das Konzept und befolge R101. Inhaltsverzeichnis: " + MARKER + "."
JOURNALS = [DATA["patterns"][name]["any"] for name in ("zeitjournal", "history")]
UPDATE, CREATE, BATCH = ("mcp__Claude_Docs__" + name for name in ("update", "create", "batch"))
PLACED = DATA["patterns"]["spur_am_ort"]["name"]
UNPLACED = "Seit der letzten Nachricht fehlt: {}. ".format(PLACED)
SECRET = "DO-NOT-STORE-7f3a"


def bold(name):
    return name, "**" + name + "**", "**" + name[:-1] + "**:"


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
        self.assertNotIn("Schrittzeile", self.stop("Text\n*" + STEP + "*"))
        self.assertIn("Schrittzeile", self.stop("fertig"))

    def test_line_without_distance_counts(self):
        self.batch({"url": MARKER})
        self.assertNotIn("Schrittzeile", self.stop(WORD + " 1 | 10:00:00 | R80 | erfüllt"))
        self.assertIn("Schrittzeile", self.stop("| {} | Aufgabe |".format(WORD)))

    def test_a_mere_list_of_steps_is_no_step_line(self):
        self.batch({"url": MARKER})
        answer = HEADING + " gelesen | Agent beauftragt | offen: Journale"
        self.assertIn("Schrittzeile", self.run_hook("Stop", last_assistant_message=answer))

    def test_order_to_an_agent_is_checked_when_given(self):
        def order(prompt, tool="Agent"):
            return self.run_hook("PreToolUse", tool_name=tool, tool_input={"description": "x", "prompt": prompt})
        self.assertEqual("", order("Lies die README."))  # not yet about the project
        self.batch({"url": MARKER})
        text = order("Lies die README.")
        for part in ("nicht genannt: Schrittzeile; Reflexliste.", MARKER):
            self.assertIn(part, text)
        self.assertIn("nicht genannt: Reflexliste.", order("Gib Schrittzeilen aus."))
        self.assertEqual("", order("Schrittzeilen laufend.\nReflexliste je Eintrag anwenden."))
        self.assertEqual("", order("Lies die README.", "Bash"))
        self.assertIn("Reflexliste", order("Lies die README."))  # each order counts for itself

    def test_strings_on_different_lines_do_not_count(self):
        self.batch({"url": MARKER})
        self.assertIn("Schrittzeile", self.run_hook("Stop", last_assistant_message=WORD + "\n | \n10:00"))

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

    def place(self, *texts, tool=UPDATE, document=JOURNALS[1][0], **agent):
        """Write to a document, without other texts a step line to its place; for the main conversation without agent."""
        return self.run_hook("PostToolBatch", tool_calls=[{"tool_name": tool, "tool_input": {
            "container": {"kind": "project", "id": document}, "payload": {"ops": list(texts or [STEP])}}}], **agent)

    def stop(self, answer, placed=True, **payload):
        """Answer in the main conversation; the step line is at its place, unless the test is about that."""
        if placed:
            self.place()
        return self.run_hook("Stop", last_assistant_message=answer, **payload)

    def test_main_check_is_there(self):
        self.batch({"url": MARKER}, {"content": TRACE})
        for name in bold(CHECK):
            self.assertEqual("", self.stop("Text\n" + CHECKED.replace(CHECK, name) + LOGGED), name)

    def test_main_any_length_of_the_list_counts(self):
        """A new list with more or fewer entries needs no change of the file."""
        self.batch({"url": MARKER, "content": TRACE})
        for count in ("1", "9", "52", "53", "54", "120"):
            self.assertEqual("", self.stop(CHECKED.replace("53", count) + LOGGED), count)

    def test_main_field_is_missing(self):
        self.batch({"url": MARKER, "content": TRACE})
        self.assertEqual("[repo-reflex Stop] " + UNCHECKED, self.stop(STEP + LOGGED))
        # the field belongs into the step line, and all entries count
        self.assertEqual("[repo-reflex Stop] " + UNCHECKED, self.stop(STEP + LOGGED + "\n" + CHECKED.split(" | ")[-1]))
        for answer in [CHECKED.replace(CHECK, "Regeln:"), CHECKED.replace("53", "‹n›"), CHECKED.replace("53", "0")] + [
                CHECKED.replace(part, "x") for part in PARTS]:
            self.assertEqual("[repo-reflex Stop] " + UNCHECKED, self.stop(answer + LOGGED), answer)

    def test_main_field_says_not_checked(self):
        self.batch({"url": MARKER, "content": TRACE})
        no = "nicht " + PARTS[0]
        for field in (no, "{}, nötig: {} x".format(no, ", ".join(PARTS))):
            for name in bold(CHECK):
                text = self.stop("{}{} | {} {}".format(STEP, LOGGED, name, field))
                self.assertEqual("[repo-reflex Stop] " + UNCHECKED, text, name + field)

    def test_main_trace_is_missing(self):
        self.batch({"url": MARKER})
        self.assertEqual("[repo-reflex Stop] " + UNCHECKED, self.stop(CHECKED + LOGGED))
        for text in (CHECKED, self.confirmation(), "{}: 40".format(JUDGED),  # these name judgements, but judge no entry
                     "Schreib je Eintrag «{}», siehe R102.".format(JUDGED)):
            self.batch({"content": text})
            self.assertEqual("[repo-reflex Stop] " + UNCHECKED, self.stop(CHECKED + LOGGED), text)
        self.run_hook("PostToolBatch", tool_calls=[{"tool_input": {}, "tool_response": TRACE}])  # only read
        self.assertEqual("[repo-reflex Stop] " + UNCHECKED, self.stop(CHECKED + LOGGED))

    def test_new_message_forgets_the_old_check(self):
        self.batch({"url": MARKER, "content": TRACE})
        self.assertEqual("", self.stop(CHECKED + LOGGED))
        self.run_hook("UserPromptSubmit")
        self.assertEqual("[repo-reflex Stop] " + UNCHECKED, self.stop(CHECKED + LOGGED))
        self.batch({"content": TRACE})
        self.assertEqual("", self.stop(CHECKED + LOGGED))

    def test_after_compaction_back_to_the_contents(self):
        """The file says where to go; what to do there is written there only."""
        usual = self.run_hook("SessionStart", source="startup")
        for source in ("resume", "clear"):
            self.assertEqual(usual, self.run_hook("SessionStart", source=source))
        text = self.run_hook("SessionStart", source="compact")
        self.assertTrue(text.startswith(usual + " "), text)
        for part in ("verdichtet", "öffne das Inhaltsverzeichnis jetzt neu", "tu, was dort für diesen Fall steht",
                     "bevor du weiterarbeitest oder antwortest"):
            self.assertIn(part, text[len(usual):])
        self.assertEqual(1, text.count("http"))  # one place, named once
        self.batch({"url": MARKER})
        self.assertEqual("", self.text("PreCompact", trigger="auto"))

    def test_one_name_for_the_history_and_no_word_of_the_handover(self):
        """The history had two names; the handover is named by the contents only, as long as there is one."""
        readme = (HERE.parent / "README.md").read_text(encoding="utf-8")
        for text in (CONFIG.read_text(encoding="utf-8"), CONFIG.with_name("repo-reflex.json").read_text(encoding="utf-8"), readme):
            self.assertIsNone(re.search("driftjournal|übergabe|uebergabe", text, re.IGNORECASE))

    def test_main_step_line_at_its_place(self):
        self.batch({"url": MARKER, "content": TRACE + "\n" + STEP})  # written, but into a file
        answer = CHECKED + LOGGED
        self.assertEqual("[repo-reflex Stop] {}Trag sie jetzt dort ein, die ganze Zeile in einer Zelle. "
                         "Inhaltsverzeichnis: {}.".format(UNPLACED, MARKER), self.stop(answer, placed=False))
        self.assertEqual("", self.stop(answer, placed=False, stop_hook_active=True))
        self.place()
        self.assertEqual("", self.stop(answer, placed=False))
        self.run_hook("UserPromptSubmit")  # a new message needs a new line
        self.batch({"content": TRACE})
        self.assertIn(UNPLACED, self.stop(answer, placed=False))
        self.place(**self.AGENT)  # the line of an agent is not the one of the main conversation
        self.assertIn(UNPLACED, self.stop(answer, placed=False))
        self.assertIn(UNPLACED, self.stop("fertig", placed=False))  # together with what is missing in the answer
        self.assertIn("Unter der Antwort fehlt: Schrittzeile.", self.stop("fertig", placed=False))

    def test_what_counts_as_a_step_line_at_its_place(self):
        word, rest = STEP.split(" | ", 1)
        cell = STEP.replace("|", "\\|")
        for silent, tool, document, texts in (
                (True, UPDATE, JOURNALS[1][0], [STEP]), (True, UPDATE, JOURNALS[1][1], ["| 1 | " + cell + " |"]),
                (True, CREATE, JOURNALS[1][0], [STEP]), (True, BATCH, JOURNALS[1][0], ["prose", STEP]),
                (True, UPDATE, JOURNALS[1][0], ["blob", STEP]),
                (False, CREATE, JOURNALS[1][0], ["utterance", STEP]),  # a comment
                (False, BATCH, JOURNALS[1][0], ["blob", STEP]),  # a file made of the document
                (False, UPDATE, JOURNALS[1][0], [word, rest]),  # spread over two cells
                (False, UPDATE, JOURNALS[1][0], ["Korrektur K1"]), (False, UPDATE, JOURNALS[0][0], [STEP]),
                (False, "Write", JOURNALS[1][0], [STEP]), (False, "mcp__Claude_Docs__read", JOURNALS[1][0], [STEP])):
            case = (tool, document, texts)
            self.run_hook("UserPromptSubmit")
            self.batch({"url": MARKER, "content": TRACE})
            self.place(*texts, tool=tool, document=document)
            self.assertEqual("" if silent else UNPLACED, self.stop(CHECKED + LOGGED, placed=False)[19:][:len(UNPLACED)], case)
            self.run_hook("SubagentStart", **self.AGENT)
            self.batch({"url": MARKER}, **self.AGENT)
            self.place(*texts, tool=tool, document=document, **self.AGENT)
            told = "".join(self.batch({"command": "ls"}, **self.AGENT) for _ in range(4))
            self.assertEqual(silent, "Schrittzeile" not in told, case)
            self.report(STEP + "\n" + self.confirmed())  # in the report alone it does not count
            self.assertEqual(silent, "fehlt: " + PLACED + "." not in self.run_hook("UserPromptSubmit"), case)

    def test_agent_journals_by_create_or_batch(self):
        for tool in (CREATE, BATCH):
            for kind, told in (("node", False), ("utterance", True), ("blob", True)):
                self.run_hook("SubagentStart", **self.AGENT)
                self.batch({"url": MARKER}, **self.AGENT)
                for names in JOURNALS:
                    self.place(kind, "x", tool=tool, document=names[0], **self.AGENT)
                self.assertEqual(told, self.told_about_journals(), (tool, kind))

    def test_all_messages_of_one_event_fit(self):
        """What exceeds the limit of the script would be cut without a word."""
        module = runpy.run_path(str(SCRIPT), run_name="module")
        for event in module["SPEAK"] + ("PreCompact",):
            texts = [module["fill"](hook["say"], {}, DATA) for hook in DATA["hooks"] if event in hook["on"] and "say" in hook]
            self.assertLess(sum(len(text) + 1 for text in texts), module["MAX_TEXT"], event)

    def test_no_check_without_the_project(self):
        self.batch({"command": "ls"})
        for answer in ("fertig", STEP, CHECKED, CHECKED + LOGGED):
            self.assertEqual("", self.stop(answer))

    def test_step_line_and_check_missing_give_one_message(self):
        self.batch({"url": MARKER})
        text = self.stop("fertig")
        self.assertEqual(1, text.count("Unter der Antwort fehlt: "))
        self.assertEqual(1, text.count(MARKER))
        self.assertIn("fehlt: Schrittzeile. ", text)
        self.assertTrue(text.endswith("In die Schrittzeile gehören auch: Abgleich der Reflexliste; Journale. "
                                      "Lies das Konzept und befolge R102 und R101."))
        self.assertEqual("", self.stop("fertig", stop_hook_active=True))

    def test_main_journals_field(self):
        self.batch({"url": MARKER, "content": TRACE})
        for field in LOGS:
            self.assertEqual("", self.stop("{} | {} {}".format(CHECKED, LOG, field)), field)
        for name in bold(LOG):
            self.assertEqual("", self.stop("{} | {} {}".format(CHECKED, name, LOGS[0])), name)
        answers = [CHECKED, CHECKED + "\n" + LOGGED, "{} | {} | {} x".format(CHECKED, LOGS[0], LOG)]
        answers += ["{} | {} {}".format(CHECKED, LOG, text) for text in ("", "offen", "mache ich später", "**" + LOGS[0] + "**")]
        answers += ["{} | {} {}x".format(CHECKED, LOG, start) for start in {form[:-1] for form in LOGS if form[-1].isdigit()}]
        for answer in answers:
            self.assertEqual("[repo-reflex Stop] " + UNLOGGED, self.stop(answer), answer)

    def test_numbers_of_findings_old_and_new(self):
        """Findings are numbered per day (M) and from one edition of the concept on in one row (B); both stay valid."""
        self.batch({"url": MARKER, "content": TRACE})
        for number in ("M1-62", "M31-155", "M9-3 bis M9-5", "B1", "B9", "B12", "B347", "B1 bis B3"):
            for name in bold(LOG):
                self.assertEqual("", self.stop("{} | {} {}".format(CHECKED, name, number)), name + number)
        for number in ("M", "B", "B‹n›", "Beide folgen", "C1", "B0"):
            self.assertEqual("[repo-reflex Stop] " + UNLOGGED, self.stop("{} | {} {}".format(CHECKED, LOG, number)), number)

    def test_main_check_and_journals_missing_give_one_message(self):
        self.batch({"url": MARKER})
        self.assertEqual("[repo-reflex Stop] Unter der Antwort fehlt: Abgleich der Reflexliste; Journale. Lies das "
                         "Konzept und befolge R102 und R101. Inhaltsverzeichnis: " + MARKER + ".", self.stop(STEP))

    def write_to(self, *documents, tool="mcp__Claude_Docs__update", **agent):
        self.run_hook("PostToolBatch", tool_calls=[
            {"tool_name": tool, "tool_input": {"container": {"kind": "project", "id": document}, "payload": {"x": "y"}}}
            for document in documents], **(agent or self.AGENT))

    def journals(self, **agent):
        self.write_to(*(names[0] for names in JOURNALS), **agent)

    def told_about_journals(self, **agent):
        """Hand in a report that lacks nothing else; return what the main conversation hears about it."""
        self.report(STEP + "\n" + self.confirmed(), **agent)
        text = self.run_hook("UserPromptSubmit")
        return "Agent general-purpose a1: " + UNLOGGED in text

    def test_agent_journals_written(self):
        for names in zip(*JOURNALS):  # by id and by link
            self.run_hook("SubagentStart", **self.AGENT)
            self.batch({"url": MARKER}, **self.AGENT)
            self.write_to(*names)
            self.assertFalse(self.told_about_journals(), names)

    def test_agent_journals_only_read(self):
        self.batch({"url": MARKER}, **self.AGENT)
        for tool in ("mcp__Claude_Docs__export", "mcp__Claude_Docs__read", "Bash"):
            self.write_to(*(name for names in JOURNALS for name in names), tool=tool)
        self.assertTrue(self.told_about_journals())

    def test_agent_only_one_journal(self):
        for written, other in (JOURNALS, JOURNALS[::-1]):
            self.run_hook("SubagentStart", **self.AGENT)  # new work, new entries
            self.batch({"url": MARKER}, **self.AGENT)
            self.write_to(written[0])
            self.run_hook("PostToolBatch", tool_calls=[{"tool_name": "mcp__Claude_Docs__update", "tool_input": {
                "container": {"id": written[0]}, "payload": "siehe https://claude.ai/artifact/" + other[1]}}], **self.AGENT)
            self.assertTrue(self.told_about_journals(), written)

    def test_agent_journals_without_report_tool_or_late(self):
        self.batch({"url": MARKER}, **self.AGENT)
        self.run_hook("SubagentStop", last_assistant_message=STEP + "\n" + self.confirmed(), **self.AGENT)
        self.assertIn("a1: " + UNLOGGED, self.run_hook("UserPromptSubmit"))
        self.report("x")
        self.journals()  # written together with the report
        self.assertNotIn("Journale", self.run_hook("UserPromptSubmit"))

    def test_agent_without_the_project_needs_no_journals(self):
        self.batch({"command": "ls"}, **self.AGENT)
        self.report("fertig")
        self.assertNotIn("Journale", self.run_hook("UserPromptSubmit"))

    def test_checks_of_main_and_agents_do_not_mix(self):
        self.batch({"url": MARKER, "content": STEP + "\n" + self.confirmed()})
        self.batch({"command": "ls"}, **self.AGENT)
        self.report("fertig")
        text = self.run_hook("UserPromptSubmit")  # what main wrote does not count for the agent
        for part in (PLACED, "Bestätigung", "je Eintrag"):
            self.assertIn(part, text)
        self.batch({"content": TRACE}, **self.AGENT)  # nor the other way round
        self.assertEqual("[repo-reflex Stop] " + UNCHECKED, self.stop(CHECKED + LOGGED))
        self.place(**self.AGENT)
        self.report(self.confirmed())
        self.assertNotIn("hat abgegeben", self.run_hook("UserPromptSubmit"))  # main forgets, the agent does not

    AGENT = {"agent_id": "a1", "agent_type": "general-purpose"}

    def config(self, change):
        data = json.loads(self.served.read_text(encoding="utf-8"))
        change(data)
        self.serve(data)

    def serve(self, data):
        self.served.write_text(json.dumps(data), encoding="utf-8")
        if (self.root / "data" / "last-try").exists():
            old = time.time() - 600
            os.utime(self.root / "data" / "last-try", (old, old))

    def confirmation(self, version=VERSION + "0.12.2026-1"):
        return "{} | 3 {} | {} | ausgelöst: R80 | {}: R7 und 51 weitere".format(CONFIRMED, HEADING[:-1], version, JUDGED)

    def confirmed(self):
        return TRACE + "\n" + self.confirmation()

    def report(self, message, **agent):
        self.assertEqual("", self.run_hook("PreToolUse", tool_name="SubagentHandback",
                                           tool_input={"message": message}, **(agent or self.AGENT)))

    def test_agent_is_told_during_the_work(self):
        self.run_hook("SubagentStart", **self.AGENT)
        told = ["Schrittzeile" in self.batch({"url": MARKER}, **self.AGENT) for _ in range(12)]
        self.assertEqual([6, 12], [i + 1 for i, t in enumerate(told) if t])
        self.place(**self.AGENT)
        self.assertNotIn("Schrittzeile", "".join(self.batch({"command": "ls"}, **self.AGENT) for _ in range(5)))

    def test_incomplete_report_reaches_the_main_conversation_once(self):
        self.batch({"url": MARKER}, **self.AGENT)
        self.report("fertig")
        self.run_hook("SubagentStop", last_assistant_message="", **self.AGENT)
        text = self.run_hook("UserPromptSubmit")
        for part in ("general-purpose a1", PLACED, "Bestätigung", "je Eintrag"):
            self.assertIn(part, text)
        self.assertNotIn("a1", self.run_hook("UserPromptSubmit"))

    def test_complete_report_is_silent(self):
        self.batch({"url": MARKER}, **self.AGENT)
        self.journals()
        self.place(**self.AGENT)
        self.report(STEP + "\n" + self.confirmed())
        self.assertNotIn("a1", self.batch({"command": "ls"}))

    def test_what_the_agent_wrote_before_counts(self):
        self.batch({"url": MARKER}, {"content": STEP + "\n" + self.confirmed()}, **self.AGENT)
        self.journals()
        self.place(**self.AGENT)
        self.report("siehe ergebnis.md")
        self.assertNotIn("a1", self.run_hook("UserPromptSubmit"))

    def test_a_new_list_with_another_version_and_other_rules_is_silent(self):
        """Neither the version nor the rules of the reflex list are in the file, so a new one needs no change."""
        for version in ("0.8-1", "01.01.2027-1", "2"):
            self.run_hook("SubagentStart", **self.AGENT)
            self.batch({"url": MARKER}, {"content": "R386 | {} | Beleg".format(JUDGED)}, **self.AGENT)
            self.journals()
            self.place(**self.AGENT)
            self.report(self.confirmation(VERSION[:-1] + version))
            self.assertNotIn("a1", self.run_hook("UserPromptSubmit"), version)

    def test_the_message_after_a_report_says_only_what_is_missing(self):
        """What is missing and where to read on, nothing about how to go on with the result (R280)."""
        self.batch({"url": MARKER}, **self.AGENT)
        self.journals()
        self.place(**self.AGENT)
        self.report(self.confirmation())
        text = self.run_hook("UserPromptSubmit")
        self.assertTrue(text.endswith("fehlt: {}. Inhaltsverzeichnis: {}.".format(
            DATA["patterns"]["reflexliste"]["name"], MARKER)), text)

    def test_agent_without_report_tool(self):
        self.batch({"url": MARKER}, **self.AGENT)
        self.run_hook("SubagentStop", last_assistant_message="fertig", **self.AGENT)
        self.assertIn("a1", self.batch({"command": "ls"}))

    def test_only_the_missing_check_is_named(self):
        self.batch({"url": MARKER}, **self.AGENT)
        self.place(**self.AGENT)
        self.report(STEP + "\n" + self.confirmation())
        text = self.run_hook("UserPromptSubmit")
        self.assertIn("fehlt: Abgleich der Reflexliste je Eintrag.", text)

    def test_confirmation_needs_a_version(self):
        self.batch({"url": MARKER}, **self.AGENT)
        for version in ("ohne Liste", VERSION[:-1] + "‹Version›", VERSION[:-1].strip()):
            self.run_hook("SubagentStart", **self.AGENT)
            self.batch({"command": "ls"}, **self.AGENT)
            self.place(**self.AGENT)
            self.report(STEP + "\n" + TRACE + "\n" + self.confirmation(version))
            self.assertIn("fehlt: Bestätigung mit der Version der Reflexliste.", self.run_hook("UserPromptSubmit"), version)

    def test_many_reports_at_once_are_all_told(self):
        for i in range(8):
            self.batch({"url": MARKER}, agent_id="b%d" % i, agent_type="t")
            self.report("x", agent_id="b%d" % i, agent_type="t")
        told = [self.run_hook("UserPromptSubmit") for _ in range(4)]
        for i in range(8):
            self.assertEqual(1, sum(text.count("Agent t b%d hat" % i) for text in told))
        self.assertTrue(all(text.endswith(".") for text in told))

    def test_confirmation_is_no_step_line(self):
        self.batch({"url": MARKER}, **self.AGENT)
        line = "{} | 3 {} | Befunde gegen mich: 0\n".format(CONFIRMED, HEADING[:-1])
        self.place(line, **self.AGENT)
        self.report(line + self.confirmed())
        text = self.run_hook("UserPromptSubmit")
        self.assertIn("fehlt: " + PLACED + ".", text)

    def test_other_ways_to_write_the_entries(self):
        entries, head = RULES, STEP + "\n" + self.confirmation() + "\n"
        for i, body in enumerate((JUDGED.capitalize() + ": " + ", ".join(entries),
                                  "**" + JUDGED.capitalize() + "**\n\n" + "\n".join("- " + e for e in entries),
                                  "\n".join("| {} | {} |".format(e, JUDGED) for e in entries))):
            agent = {"agent_id": "c%d" % i, "agent_type": "t"}
            self.batch({"url": MARKER}, **agent)
            self.place(**agent)
            self.report(head + body, **agent)
            self.assertNotIn("abgegeben", self.run_hook("UserPromptSubmit"), body[:30])

    def test_file_written_together_with_the_report(self):
        self.batch({"url": MARKER}, **self.AGENT)
        self.report("siehe Datei")
        self.batch({"content": self.confirmed()}, **self.AGENT)
        self.place(**self.AGENT)
        self.run_hook("SubagentStop", last_assistant_message="", **self.AGENT)
        self.assertNotIn("abgegeben", self.run_hook("UserPromptSubmit"))

    def test_written_out_line_ends(self):
        self.batch({"command": "printf '" + (STEP + "\n" + self.confirmed()).replace("\n", "\\n") + "' > x " + MARKER},
                   **self.AGENT)
        self.place((self.confirmation() + "\n" + STEP).replace("\n", "\\n"), **self.AGENT)
        self.report("siehe x")
        self.assertNotIn("abgegeben", self.run_hook("UserPromptSubmit"))

    def test_second_report_without_a_new_start(self):
        self.batch({"url": MARKER}, **self.AGENT)
        for _ in range(2):
            self.report("x")
            self.assertIn("abgegeben", self.run_hook("UserPromptSubmit"))
            self.run_hook("SubagentStop", last_assistant_message="", **self.AGENT)
            self.assertNotIn("abgegeben", self.run_hook("UserPromptSubmit"))

    def test_nothing_of_the_file_is_in_the_script(self):
        def words(value):
            if isinstance(value, str):
                yield value
            elif isinstance(value, dict):
                for item in value.values():
                    yield from words(item)
            elif isinstance(value, list):
                for item in value:
                    yield from words(item)
        source = SCRIPT.read_text(encoding="utf-8")
        data = json.loads(CONFIG.read_text(encoding="utf-8"))
        data.pop("events")
        for hook in data["hooks"]:
            for key in ("on", "who", "read"):
                hook.pop(key, None)
        for word in words(data):
            if len(word.strip()) > 1 and not word.startswith("{"):
                self.assertNotIn(word, source)

    def test_a_new_list_needs_no_change(self):
        """Whatever the version, the length and the entries of the list are: right work is silent, no check is told."""
        for version, rules in (("25.12.2026-1", ["R33"]), ("31.12.2026-1", ["R33", "R102"]), ("01.01.2027-12", ["R1", "R999"])):
            trace = "\n".join("- **{} Teil 1**: {}; Beleg".format(rule, JUDGED) for rule in rules)
            confirmation = self.confirmation(VERSION[:-1] + version)
            for work, silent in ((trace + "\n" + confirmation, True), (confirmation, False), (trace, False)):
                self.run_hook("SubagentStart", **self.AGENT)
                self.batch({"url": MARKER}, **self.AGENT)
                self.place(**self.AGENT)
                self.report(STEP + "\n" + work)
                self.assertEqual(silent, "hat abgegeben" not in self.run_hook("UserPromptSubmit"), (version, work))

    def test_the_file_names_no_version_and_no_length(self):
        """They have one place, the reflex list; in the file they would need a change with every new list."""
        generated = {name: pattern for name, pattern in DATA["patterns"].items() if "erzeugt" in pattern.get("note", "")}
        text = json.dumps([generated, DATA["ansicht"].split(" Prüfsumme: ")[0]], ensure_ascii=False)
        self.assertEqual([], re.findall(r"\d+\.\d+(?:\.\d+)*|\d+ von \d+|\d+ Einträge|\bR\d{2,}\b", text.replace("(R47)", "")))

    def raw(self, event, **payload):
        return self.full(event, **payload).get("hookSpecificOutput", {})

    def full(self, event, **payload):
        out = self.text(event, **payload)
        return json.loads(out) if out else {}

    def text(self, event, **payload):
        env = dict(os.environ, CLAUDE_PLUGIN_DATA=str(self.root / "data"),
                   PATH="{}:{}".format(self.root, os.environ["PATH"]))
        return subprocess.run([sys.executable, "-I", str(SCRIPT), event], env=env, text=True, check=True,
                              input=json.dumps({"session_id": "s", **payload}), capture_output=True).stdout

    def test_new_hooks_need_only_the_file(self):
        self.serve({"gruss": "Hallo", "patterns": {"push": {"name": "Push", "line": ["git push", "main"]}}, "hooks": [
            {"on": ["PostToolUse"], "tools": ["Bash"], "say": "{gruss} nach Bash"},
            {"on": ["PreToolUse"], "tools": ["Bash"], "read": "input", "if_found": ["push"], "deny": "Nie auf main."},
            {"on": ["UserPromptSubmit"], "count": ["n"]},
            {"on": ["UserPromptSubmit"], "if_every": {"counter": "n", "n": 2}, "say": "Nachricht {count}"}]})
        self.raw("SessionStart")
        call = {"tool_name": "Bash", "tool_input": {"command": "ls"}}
        self.assertEqual("[repo-reflex PostToolUse] Hallo nach Bash", self.raw("PostToolUse", **call)["additionalContext"])
        self.assertEqual({}, self.raw("PostToolUse", tool_name="Read", tool_input={}))
        self.assertEqual({}, self.raw("PreToolUse", **call))
        call["tool_input"]["command"] = "git push origin main"
        denied = self.raw("PreToolUse", **call)
        self.assertEqual(("deny", "[repo-reflex] Nie auf main."),
                         (denied["permissionDecision"], denied["permissionDecisionReason"]))
        self.assertEqual([{}, "Nachricht 2"], [self.raw("UserPromptSubmit"),
                                               self.raw("UserPromptSubmit")["additionalContext"][-11:]])

    def test_the_file_is_never_executed(self):
        trap = self.root / "trap"
        code = "$(touch {0}) `touch {0}` {{__import__}} ; touch {0}".format(trap)
        self.serve({"x": code, "patterns": {}, "hooks": [
            {"on": ["UserPromptSubmit"], "say": "{x} " + code},
            {"on": ["UserPromptSubmit"], "run": "touch {}".format(trap), "say": "nie"},
            {"on": ["UserPromptSubmit"], "command": code}]})
        text = self.run_hook("UserPromptSubmit")
        self.assertIn("$(touch", text)
        self.assertIn("Nr. 2: unbekanntes Feld run", text)
        self.assertIn("Nr. 3: unbekanntes Feld command", text)
        self.assertNotIn("nie", text)
        self.assertFalse(trap.exists())

    def test_mistakes_in_the_file_are_named_and_the_rest_works(self):
        good = {"on": ["UserPromptSubmit"], "say": "gut"}
        bad = [{"on": ["Morgen"], "say": "x"}, {"on": "Stop", "say": "x"}, {"say": "x"}, 5,
               {"on": ["Stop"], "if_missing": ["fehlt"], "say": "x"}, {"on": ["Stop"], "keep": ["p"]},
               {"on": ["Stop"], "deny": "x"}, {"on": ["Stop"], "who": "alle"}, {"on": ["Stop"], "read": "datei"},
               {"on": ["Stop"], "if_every": {"counter": "n", "n": 0}, "say": "x"}, {"on": ["Stop"], "say": 5}]
        for hook in bad:
            self.serve({"patterns": {"p": {"name": "P", "line": ["x"]}}, "hooks": [hook, good]})
            text = self.run_hook("UserPromptSubmit")
            self.assertIn("] gut", text, hook)
            self.assertIn("Nicht verstanden in der Datei im Repo: hooks, Nr. 1", text, hook)
        for pattern in ({}, {"name": "x"}, {"name": "x", "line": []}, {"name": "x", "line": ["a"], "regex": "b"}):
            self.serve({"patterns": {"p": pattern}, "hooks": [good]})
            self.assertIn("patterns.p", self.run_hook("UserPromptSubmit"), pattern)

    def test_unusable_file_keeps_the_last_good_copy(self):
        self.run_hook("UserPromptSubmit")
        for text in ("kaputt", "[]", "{}", '{"hooks": 5}'):
            self.served.write_text(text, encoding="utf-8")
            old = time.time() - 600
            os.utime(self.root / "data" / "last-try", (old, old))
            self.assertIn(MARKER, self.run_hook("UserPromptSubmit"))

    def test_resumed_agent_starts_a_new_work(self):
        self.batch({"url": MARKER, "text": STEP + "\n" + self.confirmed()}, **self.AGENT)
        self.report("eins")
        self.run_hook("SubagentStart", **self.AGENT)
        self.batch({"command": "ls"}, **self.AGENT)
        self.report("zwei")
        self.assertIn("a1", self.run_hook("UserPromptSubmit"))

    def test_agents_do_not_mix(self):
        for name in ("a1", "a2"):
            self.batch({"url": MARKER}, agent_id=name, agent_type="t")
        self.batch({"text": STEP + "\n" + self.confirmed()}, agent_id="a2", agent_type="t")
        self.journals(agent_id="a2", agent_type="t")
        self.place(agent_id="a2", agent_type="t")
        for name in ("a1", "a2"):
            self.report("x", agent_id=name, agent_type="t")
        self.assertEqual("", self.run_hook("Stop", last_assistant_message="x", session_id="other"))
        self.assertNotIn("a1", self.run_hook("UserPromptSubmit", session_id="other"))
        self.assertNotIn("fehlt", self.batch({"command": "ls"}, agent_id="a3", agent_type="t"))
        text = self.run_hook("UserPromptSubmit")
        self.assertIn("t a1", text)
        self.assertNotIn("t a2", text)

    def test_agent_silent_without_marker_or_type(self):
        self.batch({"command": "ls"}, **self.AGENT)
        self.report("x")
        self.batch({"url": MARKER})
        self.run_hook("SubagentStop", last_assistant_message="x", agent_id="a3", agent_type="")
        self.run_hook("PreToolUse", tool_name="Bash", tool_input={"message": "x"}, **self.AGENT)
        self.assertNotIn("hat abgegeben", self.run_hook("UserPromptSubmit"))

    def test_agent_that_used_no_tool_is_not_reported(self):
        self.batch({"url": MARKER})
        self.run_hook("SubagentStart", **self.AGENT)
        self.run_hook("SubagentStop", last_assistant_message="kurz", **self.AGENT)
        self.assertNotIn("hat abgegeben", self.run_hook("UserPromptSubmit"))

    def test_unread_notice_survives_new_work_unchanged(self):
        self.batch({"url": MARKER}, **self.AGENT)
        self.place(**self.AGENT)
        self.report(STEP + "\n" + self.confirmation())
        self.run_hook("SubagentStart", **self.AGENT)
        self.batch({"command": "ls"}, **self.AGENT)
        self.place(**self.AGENT)
        self.report(STEP + "\n" + self.confirmed())
        text = self.run_hook("UserPromptSubmit")
        self.assertEqual(1, text.count("hat abgegeben"))
        self.assertIn("fehlt: Abgleich der Reflexliste je Eintrag.", text)

    def test_agent_sees_what_the_main_conversation_kept(self):
        self.serve({"patterns": {"p": {"name": "P", "line": ["xyz"]}}, "hooks": [
            {"on": ["UserPromptSubmit"], "read": "prompt", "keep": ["p"]},
            {"on": ["PostToolBatch"], "who": "agent", "if_kept": ["p"], "say": "gesehen"}]})
        self.run_hook("UserPromptSubmit", prompt="abc")
        self.assertEqual("", self.batch({"command": "ls"}, **self.AGENT))
        self.run_hook("UserPromptSubmit", prompt="a XYZ")
        self.assertIn("gesehen", self.batch({"command": "ls"}, **self.AGENT))

    def test_pattern_with_each_counts_when_all_entries_are_there(self):
        self.serve({"patterns": {"p": {"name": "P", "any": ["liste"], "each": ["A1", "A2"]}}, "hooks": [
            {"on": ["UserPromptSubmit"], "read": "prompt", "if_found": ["p"], "say": "gefunden"},
            {"on": ["UserPromptSubmit"], "read": "prompt", "keep": ["p"]},
            {"on": ["UserPromptSubmit"], "if_kept": ["p"], "say": "gemerkt"},
            {"on": ["UserPromptSubmit"], "if_not_kept": ["p"], "say": "offen"}]})
        for prompt, expected in (("liste A1", "offen"), ("liste A2", "gemerkt"), ("liste A1, A2", "gefunden gemerkt")):
            self.assertEqual("[repo-reflex UserPromptSubmit] " + expected,
                             self.run_hook("UserPromptSubmit", prompt=prompt))

    def test_missing_entries_of_each_are_named_and_cut(self):
        self.serve({"patterns": {"p": {"name": "P", "any": ["liste"], "each": ["A%d" % i for i in range(1, 12)]}}, "hooks": [
            {"on": ["UserPromptSubmit"], "read": "prompt", "if_missing": ["p"], "say": "fehlt {missing}"}]})
        text = self.run_hook("UserPromptSubmit", prompt="Liste:\n\n- A1\n- A2\n\nA3")  # A3 is no item of the list
        self.assertTrue(text.endswith("fehlt P A3, A4, A5, A6, A7, A8, A9, A10, … (+1)"), text)

    def test_forgetting_something_else_leaves_a_notice_open(self):
        self.serve({"patterns": {"p": {"name": "P", "line": ["xyz"]}}, "hooks": [
            {"on": ["SubagentStop"], "who": "agent", "if_missing": ["p"], "tell_main": "fehlt {missing}"},
            {"on": ["PostToolBatch"], "who": "agent", "read": "input", "keep": ["p"], "mark": ["q"]},
            {"on": ["SubagentStart"], "who": "agent", "forget": ["q"]}]})
        self.run_hook("SubagentStop", last_assistant_message="x", **self.AGENT)
        self.run_hook("SubagentStart", **self.AGENT)
        self.batch({"command": "xyz"}, **self.AGENT)
        self.assertEqual("", self.run_hook("UserPromptSubmit"))

    def test_internal_agent_is_never_reported(self):
        internal = {"agent_id": "a3", "agent_type": ""}
        self.batch({"url": MARKER}, **internal)
        self.run_hook("SubagentStop", last_assistant_message="x", **internal)
        self.assertNotIn("hat abgegeben", self.run_hook("UserPromptSubmit"))

    def test_every_event_is_registered_and_works(self):
        module = runpy.run_path(str(SCRIPT), run_name="module")
        registered = json.loads((SCRIPT.parent / "hooks.json").read_text(encoding="utf-8"))["hooks"]
        self.assertEqual(sorted(module["EVENTS"]), sorted(registered))
        self.assertEqual(33, len(registered))
        self.assertFalse({"WorktreeCreate", "WorktreeRemove"} & set(registered))
        for event, entries in registered.items():
            self.assertTrue(entries[0]["hooks"][0]["command"].endswith("run.sh\" " + event))
        for event in module["EVENTS"]:
            hook = {"on": [event], "read": "event", "if_found": ["p"]}
            hook["say" if event in module["SPEAK"] else "tell_main"] = "gehört {event}"
            self.serve({"patterns": {"p": {"name": "P", "line": ["x_field: wert"]}}, "hooks": [hook]})
            self.raw("SessionStart")
            self.assertEqual({}, self.raw(event, agent_type="a", x_field="anders"))
            said = self.raw(event, agent_type="a", x_field="Wert").get("additionalContext", "")
            self.assertEqual("gehört " + event in said, event in module["SPEAK"], event)
            later = self.run_hook("UserPromptSubmit")
            self.assertEqual("gehört " + event in later, event not in module["SPEAK"], event)

    def test_every_refusal_has_the_form_of_its_event(self):
        module = runpy.run_path(str(SCRIPT), run_name="module")
        for event in module["DENY"]:
            self.serve({"hooks": [{"on": [event], "deny": "nein"}]})
            self.raw("SessionStart")
            result = self.full(event)
            output = result.get("hookSpecificOutput", {})
            if event in ("PreToolUse", "PreSkillShellCommand", "PreModelSwitch"):
                self.assertEqual(("deny", "[repo-reflex] nein"),
                                 (output["permissionDecision"], output["permissionDecisionReason"]))
            elif event == "PermissionRequest":
                self.assertEqual({"behavior": "deny", "message": "[repo-reflex] nein"}, output["decision"])
            else:
                self.assertEqual({"decision": "block", "reason": "[repo-reflex] nein"}, result)
        for event in set(module["EVENTS"]) - set(module["DENY"]):
            self.serve({"hooks": [{"on": [event], "deny": "nein"}]})
            self.assertIn("deny geht nicht bei " + event, self.run_hook("UserPromptSubmit"))
        self.serve({"hooks": [{"on": ["SessionEnd"], "say": "x"}]})
        self.assertIn("say geht nicht bei SessionEnd", self.run_hook("UserPromptSubmit"))

    def test_compaction_gets_plain_instructions(self):
        self.serve({"hooks": [{"on": ["PreCompact"], "say": "Behalte die Spur."}]})
        self.raw("SessionStart")
        self.assertEqual("[repo-reflex PreCompact] Behalte die Spur.\n", self.text("PreCompact", trigger="auto"))

    def test_only_three_events_ask_github(self):
        self.run_hook("UserPromptSubmit")
        old = time.time() - 600
        for event, asks in (("SessionEnd", False), ("Stop", False), ("PostToolBatch", True)):
            os.utime(self.root / "data" / "last-try", (old, old))
            self.run_hook(event)
            self.assertEqual(asks, (self.root / "data" / "last-try").stat().st_mtime > old + 1, event)

    def test_gate_starts_the_script_only_when_needed(self):
        data = self.root / "gate"
        env = dict(os.environ, CLAUDE_PLUGIN_DATA=str(data), PATH="{}:{}".format(self.root, os.environ["PATH"]))

        def gate(event):
            return subprocess.run(["sh", str(SCRIPT.parent / "run.sh"), event], env=env, text=True, check=True,
                                  input=json.dumps({"session_id": "s", "x": "y" * 200000}), capture_output=True).stdout
        self.serve({"hooks": [{"on": ["Stop"], "say": "Ende"}, {"on": ["MessageDisplay"], "note": "ohne"}, {"on": ["SessionStart"], "say": "Anfang"}]})
        self.assertEqual("", gate("Stop"))
        self.assertIn("Anfang", gate("SessionStart"))
        self.assertIn("Ende", gate("Stop"))
        self.assertEqual("", gate("MessageDisplay"))

    def projects(self, *projects, **files):
        """Serve an entry file with these projects; each keyword is the file of one project."""
        (self.root / "curl").write_text('#!/bin/sh\nfor url; do :; done\nexec cat "{}/${{url##*/}}"\n'.format(self.root))
        entry = json.loads((HERE.parent / "source.json").read_text(encoding="utf-8"))["path"].split("/")[-1]
        given = [{"name": name, "repository": "o/r", "ref": "main", "path": name, "active": active,
                  **({"recognise": signs} if signs else {})} for name, active, signs in projects]
        (self.root / entry).write_text(json.dumps({"projects": given}), encoding="utf-8")
        for name, data in files.items():
            (self.root / name).write_text(json.dumps(data), encoding="utf-8")

    def test_projects_decide_where_the_hooks_work(self):
        def speaks(text):
            return {"hooks": [{"on": ["UserPromptSubmit"], "say": text}]}
        self.projects(("a", "always", None), ("b", "recognised", ["zeichen-b"]), ("c", "never", None),
                      a=speaks("A"), b=speaks("B"), c=speaks("C"))
        self.assertEqual("[repo-reflex UserPromptSubmit] A", self.run_hook("UserPromptSubmit", prompt="hallo"))
        self.assertEqual("[repo-reflex UserPromptSubmit] A B", self.run_hook("UserPromptSubmit", prompt="ZEICHEN-B"))
        self.assertEqual("[repo-reflex UserPromptSubmit] A B", self.run_hook("UserPromptSubmit", prompt="hallo"))
        self.assertEqual("[repo-reflex UserPromptSubmit] A", self.run_hook("UserPromptSubmit", session_id="other"))
        self.batch({"url": "x/zeichen-b/y"}, session_id="third")
        self.assertIn("A B", self.run_hook("UserPromptSubmit", session_id="third"))
        self.assertIn("A B", self.run_hook("UserPromptSubmit", session_id="fourth", cwd="/w/zeichen-b"))

    def test_tool_results_do_not_recognise_a_project(self):
        self.projects(("b", "recognised", [SECRET]), b={"hooks": [{"on": ["UserPromptSubmit"], "say": "B"}]})
        self.batch({"url": "x"})
        self.assertEqual("", self.run_hook("UserPromptSubmit"))

    def test_projects_remember_for_themselves(self):
        both = {"hooks": [{"on": ["UserPromptSubmit"], "if_kept": ["x"], "say": "gemerkt {n}"}]}
        marks = {"hooks": [{"on": ["UserPromptSubmit"], "mark": ["x"]}, *both["hooks"]]}
        both["hooks"].append({"on": ["PreToolUse"], "mark": ["x"]})
        self.projects(("a", "always", None), ("b", "always", None), a={"n": "A", **marks}, b={"n": "B", **both})
        self.assertEqual("[repo-reflex UserPromptSubmit] gemerkt A", self.run_hook("UserPromptSubmit"))

    def test_messages_of_agents_reach_the_main_conversation_per_project(self):
        tells = {"hooks": [{"on": ["SubagentStop"], "who": "agent", "tell_main": "{n} {agent}"}]}
        self.projects(("a", "always", None), ("b", "always", None), a={"n": "A", **tells}, b={"n": "B", **tells})
        self.run_hook("UserPromptSubmit")
        self.run_hook("SubagentStop", **self.AGENT)
        text = self.run_hook("UserPromptSubmit")
        self.assertIn("A " + self.AGENT["agent_type"], text)
        self.assertIn("B " + self.AGENT["agent_type"], text)

    def test_a_missing_file_of_one_project_leaves_the_others(self):
        self.projects(("a", "always", None), ("b", "always", None),
                      a={"hooks": [{"on": ["UserPromptSubmit"], "say": "A"}]})
        self.assertEqual("[repo-reflex UserPromptSubmit] A Die Hooks von b konnten nicht geladen werden.",
                         self.run_hook("UserPromptSubmit"))

    def test_no_message_is_lost_when_many_agents_report(self):
        tells = {"hooks": [{"on": ["SubagentStop"], "who": "agent", "tell_main": "<{n} {agent} " + "x" * 400 + ">"}]}
        self.projects(("a", "always", None), ("b", "always", None), a={"n": "A", **tells}, b={"n": "B", **tells})
        self.run_hook("UserPromptSubmit")
        for number in range(6):
            self.run_hook("SubagentStop", agent_id="agent{}".format(number), agent_type="t")
        text = "".join(self.run_hook("UserPromptSubmit") for _ in range(6))
        self.assertEqual((12, 12), (text.count("<"), text.count(">")))
        self.assertEqual("", self.run_hook("UserPromptSubmit"))

    def test_what_is_in_use_is_not_dropped(self):
        self.projects(("b", "recognised", ["zeichen"]), b={"hooks": [{"on": ["UserPromptSubmit"], "say": "B"}]})
        self.assertIn("B", self.run_hook("UserPromptSubmit", prompt="zeichen"))
        old = time.time() - 6 * 86400
        for path in (self.root / "data" / "state").iterdir():
            os.utime(path, (old, old))
        self.run_hook("UserPromptSubmit")
        self.assertTrue(all(path.stat().st_mtime > old + 1 for path in (self.root / "data" / "state").glob("*.json")))

    def test_project_names_do_not_mix_with_the_list_of_projects(self):
        self.projects(("projects", "always", None), ("b", "recognised", ["zeichen"]),
                      projects={"hooks": [{"on": ["UserPromptSubmit"], "mark": ["b"]}]},
                      b={"hooks": [{"on": ["UserPromptSubmit"], "say": "B"}]})
        self.run_hook("UserPromptSubmit")
        self.assertEqual("", self.run_hook("UserPromptSubmit"))

    def test_signs_are_whole_words(self):
        self.projects(("b", "recognised", ["o/r", "firma/"]), b={"hooks": [{"on": ["UserPromptSubmit"], "say": "B"}]})
        self.assertEqual("", self.run_hook("UserPromptSubmit", prompt="foo/rest o/ra"))
        self.assertIn("B", self.run_hook("UserPromptSubmit", prompt="(o/r)"))
        self.assertIn("B", self.run_hook("UserPromptSubmit", prompt="x/firma/repo", session_id="t"))

    def test_entry_can_move_without_a_new_plugin(self):
        entry = json.loads((HERE.parent / "source.json").read_text(encoding="utf-8"))["path"].split("/")[-1]
        self.projects()
        place = {"repository": "o/r", "ref": "main", "path": "neu.json"}
        (self.root / entry).write_text(json.dumps({"moved": place}))
        self.assertIn("der neue Ort", self.run_hook("UserPromptSubmit"))
        new = {"hooks": [{"on": ["UserPromptSubmit"], "say": "neu"}]}
        (self.root / "neu.json").write_text(json.dumps(new))
        self.assertEqual("[repo-reflex UserPromptSubmit] neu", self.run_hook("UserPromptSubmit"))
        (self.root / entry).write_text(json.dumps({"moved": {"repository": "../x", "ref": "a", "path": "b"}}))
        shutil.rmtree(self.root / "data")
        self.assertIn("moved: repository", self.run_hook("UserPromptSubmit"))

    def test_projects_only_in_the_entry(self):
        self.projects(("a", "always", None), a={"projects": [], "moved": {"repository": "o/r", "ref": "m", "path": "x"}})
        self.assertIn("nur im Einstieg", self.run_hook("UserPromptSubmit"))

    def test_too_many_projects(self):
        self.projects(*((str(number), "never", None) for number in range(11)))
        self.assertIn("Nr. 11: höchstens 10", self.run_hook("UserPromptSubmit"))

    def test_events_with_an_action_are_listed_and_renewed(self):
        def listed():
            return (self.root / "data" / "events").read_text(encoding="utf-8").split()
        self.serve({"hooks": [{"on": ["Stop", "SessionEnd"], "count": ["n"]}, {"on": ["Setup"], "note": "x"}]})
        self.run_hook("UserPromptSubmit")
        self.assertEqual(["SessionEnd", "Stop"], listed())
        self.serve({"hooks": [{"on": ["StopFailure"], "count": ["n"]}]})
        self.run_hook("UserPromptSubmit")
        self.assertEqual(["StopFailure"], listed())
        gate = (SCRIPT.parent / "run.sh").read_text(encoding="utf-8")
        self.assertIn("SessionStart | UserPromptSubmit | PostToolBatch)", gate)
        fake = self.root / "python3"  # shows whether the gate starts the script
        fake.write_text("#!/bin/sh\necho started\n")
        fake.chmod(0o755)
        env = dict(os.environ, CLAUDE_PLUGIN_DATA=str(self.root / "data"),
                   PATH="{}:{}".format(self.root, os.environ["PATH"]))
        for event, starts in (("Stop", ""), ("StopFailure", "started\n"), ("PostToolBatch", "started\n")):
            self.assertEqual(starts, subprocess.run(["sh", str(SCRIPT.parent / "run.sh"), event], env=env, text=True,
                                                    input="{}", capture_output=True).stdout, event)

    def test_mistakes_in_projects_are_named(self):
        good = {"name": "a", "repository": "o/r", "ref": "main", "path": "f", "active": "never"}
        for change in ({"name": ""}, {"active": "ja"}, {"active": "recognised"}, {"repository": "../x"},
                       {"path": "/etc/passwd"}, {"ref": "a b"}, {"repository": "https://x.y/z"}, {"run": "x"},
                       {"recognise": "x"}):
            self.serve({"projects": [{**good, **change}]})
            self.assertIn("projects, Nr. 1", self.run_hook("UserPromptSubmit"), change)
        self.serve({"projects": [good, good]})
        self.assertIn("Nr. 2: name doppelt", self.run_hook("UserPromptSubmit"))

    def test_entry_file_names_every_event_and_loads(self):
        module = runpy.run_path(str(SCRIPT), run_name="module")
        place = json.loads((HERE.parent / "source.json").read_text(encoding="utf-8"))["path"]
        entry = module["parse"]((HERE.parents[2] / place).read_text(encoding="utf-8"))
        self.assertEqual([], entry["errors"])
        hooks = json.loads(CONFIG.read_text(encoding="utf-8"))["hooks"] + entry["hooks"]
        self.assertEqual(set(module["EVENTS"] + module["NOT_REGISTERED"]), {on for hook in hooks for on in hook["on"]})
        idle = {on for hook in entry["hooks"] for on in hook["on"] if not set(hook) & set(module["ACTIONS"])}
        used = {on for hook in DATA["hooks"] for on in hook["on"]}
        self.assertEqual(set(), idle & used)  # what is named as unused is not used

    def test_worktree_events_can_be_named_but_not_used(self):
        self.serve({"hooks": [{"on": ["WorktreeCreate"], "note": "Grund"}]})
        self.assertEqual("", self.run_hook("UserPromptSubmit"))
        self.serve({"hooks": [{"on": ["WorktreeCreate"], "count": ["n"]}]})
        self.assertIn("bei WorktreeCreate ist keine Aktion möglich", self.run_hook("UserPromptSubmit"))

    def test_slips_of_the_pen_are_named(self):
        for data in ({"hooks": [{"on": ["Stop"], "if_kept": ["tipp"], "say": "x"}]},
                     {"hooks": [{"on": ["Stop"], "if_every": {"counter": "tipp", "n": 1}, "say": "x"}]},
                     {"hooks": [], "tipp": {}}, {"hooks": [{"on": ["Stop"], "mark": ["tipp"], "tell_main": "x"}]}):
            self.serve(data)
            self.assertIn("Nicht verstanden", self.run_hook("UserPromptSubmit"), data)

    def test_old_states_are_dropped(self):
        self.run_hook("UserPromptSubmit")
        path = self.root / "data" / "state" / "old.json"
        path.parent.mkdir(exist_ok=True)
        path.write_text("{}", encoding="utf-8")
        os.utime(path, (time.time() - 8 * 86400,) * 2)
        self.run_hook("SessionStart")
        self.assertFalse(path.exists())

    def test_tools_side_by_side_lose_nothing(self):
        self.serve({"patterns": {}, "hooks": [{"on": ["PostToolUse"], "count": ["n"]},
                                              {"on": ["Stop"], "if_every": {"counter": "n", "n": 1}, "say": "{count}"}]})
        self.run_hook("UserPromptSubmit")
        env = dict(os.environ, CLAUDE_PLUGIN_DATA=str(self.root / "data"))
        running = [subprocess.Popen([sys.executable, "-I", str(SCRIPT), "PostToolUse"], env=env, text=True,
                                    stdin=subprocess.PIPE) for _ in range(8)]
        for process in running:
            process.stdin.write('{"session_id": "s", "tool_name": "Read"}')
            process.stdin.close()
        for process in running:
            process.wait()
        self.assertEqual("[repo-reflex Stop] 8", self.run_hook("Stop"))

    def test_no_content_is_stored(self):
        self.batch({"url": MARKER, "text": SECRET})
        self.run_hook("Stop", last_assistant_message=SECRET)
        self.batch({"url": MARKER, "text": SECRET}, **self.AGENT)
        self.report(SECRET)
        for path in (self.root / "data").rglob("*"):
            if path.is_file():
                self.assertNotIn(SECRET, path.read_text(encoding="utf-8"))

    def test_broken_input(self):
        for stdin in ("", "x", "[1]", '{"tool_calls": 5}', '{"tool_calls": [1]}'):
            self.assertIn(MARKER, self.run_hook("PostToolBatch", stdin=stdin))
            self.assertEqual("", self.run_hook("Stop", stdin=stdin))


if __name__ == "__main__":
    unittest.main()

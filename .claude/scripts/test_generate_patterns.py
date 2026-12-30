"""Tests for the generated patterns: python3 -m unittest discover -s .claude/scripts"""

import json
import runpy
import tempfile
import unittest
from contextlib import redirect_stderr, redirect_stdout
from io import StringIO
from pathlib import Path

import generate_patterns as script

REFLEX = script.TARGET.parents[1] / "plugins" / "repo-reflex" / "hooks" / "reflex.py"
# Other words than in the concept: the script must take them from the source, and this is no second place of a form.
CONCEPT = """Geltende Fassung: 9.9

# Vorlagen

## Ergebnis des Agenten (R1)

```
# Bericht ‹Nummer›

## Etappen
Etappe ‹n› | ‹hh.mm.ss› | ‹was› | berührt: ‹Nummern›

## Ende
Gelesen und geprüft | ‹n› Etappen | Liste ‹Version› | getan ‹…› | nicht getan ‹…› | entfällt ‹…› | Fehler: ‹n›
Spur | ‹Beginn›
```

## Antwort des Hauptgesprächs (R1)

```
‹Antwort›
‹wie in «Ergebnis des Agenten»› | Punkte: ‹n› von ‹n› gesehen, ‹n› getan, Ort ‹Ort› | Buch: ‹Nummern; ohne «Blatt ‹Nummer›»; sonst «folgt noch»›
```
"""


class GeneratePatternsTest(unittest.TestCase):
    def setUp(self):
        temp = tempfile.TemporaryDirectory()
        self.addCleanup(temp.cleanup)
        self.root = Path(temp.name)
        self.target = self.root / "reflexes.json"
        self.target.write_text(script.TARGET.read_text(encoding="utf-8"), encoding="utf-8")

    def call(self, *more, concept=CONCEPT):
        arguments = ["--target", str(self.target), *more]
        (self.root / "konzept").write_text(concept, encoding="utf-8")
        arguments += ["--konzept", str(self.root / "konzept")]
        with redirect_stdout(StringIO()), redirect_stderr(StringIO()) as errors:
            code = script.main(arguments)
        self.errors = errors.getvalue()
        return code

    def test_the_file_is_what_was_generated(self):
        """Without the sources: notices every change by hand to a generated pattern."""
        data = json.loads(script.TARGET.read_text(encoding="utf-8"))
        view, _, checksum = data["ansicht"].partition(script.SUM)
        named = view.split("die Muster ")[1].split(".")[0].split(", ")
        self.assertEqual(sorted(name for name, pattern in data["patterns"].items()
                                if "erzeugt" in pattern.get("note", "")), sorted(named))
        self.assertEqual(script.checksum({name: data["patterns"][name] for name in named}, view), checksum,
                         "geändert, ohne neu zu erzeugen; siehe README von repo-reflex, «Formen neu erzeugen»")

    def test_forms_come_from_the_sources(self):
        patterns, view = script.generate(CONCEPT)
        for pattern in patterns.values():
            pattern.pop("note")
        self.assertEqual({"name": "Schrittzeile", "line": ["Etappe", " | "], "any": [".", "$(date"],
                          "not": ["Gelesen und geprüft", "Etappen:"]}, patterns["schrittzeile"])
        self.assertEqual(["Gelesen und geprüft", " | "], patterns["bestaetigung"]["line"])
        self.assertEqual(["Liste %d" % digit for digit in range(10)], patterns["bestaetigung"]["any"])
        self.assertEqual({"name": "Abgleich der Reflexliste", "line": ["Etappe", "gesehen", "getan", "Ort"],
                          "any": ["Punkte{} {}".format(end, digit) for end in (":", ":**", "**:") for digit in range(1, 10)]},
                         patterns["reflexe_feld"])
        forms = patterns["journale_feld"]["any"]
        self.assertEqual(3 * (9 + 9 + 9 + 1), len(forms))
        for form in ("Buch: M1", "Buch: B1", "Buch: Blatt 9", "Buch:** folgt noch", "Buch**: M5"):
            self.assertIn(form, forms)
        self.assertEqual({"name": "Abgleich der Reflexliste je Eintrag", "line": ["entfällt"],
                          "any": ["R%d" % digit for digit in range(1, 10)] + ["entfällt**"],
                          "not": ["Gelesen und geprüft", "«entfällt»"]}, patterns["reflexliste"])
        self.assertNotIn("9.9", view)

    def test_a_new_edition_with_the_same_forms_changes_nothing(self):
        self.assertEqual(0, self.call())
        self.assertEqual(0, self.call("--check", concept=CONCEPT.replace("9.9", "10.0") + "\n## Neu\n"))

    def test_only_the_generated_lines_change_and_the_plugin_reads_them(self):
        before = json.loads(self.target.read_text(encoding="utf-8"))
        self.assertEqual(0, self.call())
        after = json.loads(self.target.read_text(encoding="utf-8"))
        generated = script.generate(CONCEPT)[0]
        for name, pattern in after["patterns"].items():
            self.assertEqual(generated.get(name, before["patterns"][name]), pattern)
        self.assertEqual({**before, "patterns": 0, "ansicht": 0}, {**after, "patterns": 0, "ansicht": 0})
        parsed = runpy.run_path(str(REFLEX), run_name="module")["parse"](self.target.read_text(encoding="utf-8"))
        self.assertEqual([], parsed["errors"])

    def test_check_compares_and_writes_nothing(self):
        before = self.target.read_text(encoding="utf-8")
        self.assertEqual(1, self.call("--check"))
        self.assertEqual(before, self.target.read_text(encoding="utf-8"))
        self.assertEqual(0, self.call())
        self.assertEqual(0, self.call("--check"))
        for change in ({"concept": CONCEPT.replace("Etappe ‹", "Stufe ‹")},
                       {"concept": CONCEPT.replace("folgt noch", "offen")}):
            self.assertEqual(1, self.call("--check", **change), change)

    def test_unusable_sources_change_nothing(self):
        before = self.target.read_text(encoding="utf-8")
        for change in ({"concept": CONCEPT.split("## Antwort")[0]}, {"concept": "x"},
                       {"concept": CONCEPT.replace("hh.mm.ss", "Zeit")}, {"concept": CONCEPT.replace("‹Version›", "1")},
                       {"concept": CONCEPT.replace("‹n› von ‹n›", "alle")},
                       {"concept": CONCEPT.replace("«Blatt ‹Nummer›»", "x").replace("«folgt noch»", "x")}):
            self.assertEqual(2, self.call(**change), change)
            self.assertIn("Fehler:", self.errors)
        self.target.write_text(before.replace('"ansicht"', '"x"'), encoding="utf-8")
        self.assertEqual(2, self.call())


if __name__ == "__main__":
    unittest.main()

"""Generate the patterns in .claude/reflexes.json that recognise forms of the concept.

The forms have one place, the templates of the concept; the entries of the reflex list have theirs. This script reads
both from exported Markdown files and writes the patterns from them, so that nobody keeps a second copy by hand. What
it writes is a view. The text "ansicht" in the file names the sources and carries a checksum of the patterns.

  python3 .claude/scripts/generate_patterns.py --konzept FILE --reflexliste FILE [--antwort FILE] [--check]

--antwort is a provisional source for the section ANSWER as long as the concept does not have it.
--check writes nothing and fails if the file is not what the sources give.

What is decided here is only how strictly a form is recognised, for example that the name of a field may be bold.
"""

import argparse
import hashlib
import json
import re
import sys
from pathlib import Path

TARGET = Path(__file__).resolve().parents[1] / "reflexes.json"
RESULT, ANSWER = "Ergebnis des Agenten", "Antwort des Hauptgesprächs"
VIEW, SUM = "ansicht", " Prüfsumme: "
SEPARATOR = " | "
SHELL_TIME = "$(date"  # a step line written by a command does not show its time yet
FINDING = "M"  # first letter of the number of a finding; the templates do not say it
HOLE = "\0"


class SourceError(Exception):
    """A source does not have the form this script can read."""


def need(value, what):
    if not value:
        raise SourceError("nicht gefunden: " + what)
    return value


def section(text, title):
    """Return the form (the code block) below the heading that starts with this title, or an empty string."""
    match = re.search(r"^## {}\b[^\n]*\n+```\n(.*?)\n```".format(re.escape(title)), text, re.M | re.S)
    return match[1] if match else ""


def cells(line):
    """Split a line of a form into its cells and each cell into literal text and placeholders (which may nest)."""
    result, literal, holes, depth = [], "", [], 0
    for char in line + SEPARATOR:
        if char == "‹":
            depth += 1
            if depth == 1:
                literal, holes = literal + HOLE, holes + [""]
                continue
        elif char == "›":
            depth -= 1
            if depth == 0:
                continue
        if depth:
            holes[-1] += char
            continue
        literal += char
        if literal.endswith(SEPARATOR):
            result.append((literal[:-len(SEPARATOR)].strip(), holes))
            literal, holes = "", []
    return result


def line_with(form, fits, what):
    """Return the cells of the only line of a form with exactly one cell that fits, and the number of that cell."""
    found = [(split, [i for i, cell in enumerate(split) if fits(*cell)]) for split in map(cells, form.splitlines())]
    found = [(split, numbers) for split, numbers in found if numbers]
    if len(found) != 1 or len(found[0][1]) != 1:
        raise SourceError("genau eine Stelle erwartet: " + what)
    return found[0][0], found[0][1][0]


def field(form, fits, what):
    """Return the name of a field ("name: ..."), its literal text and its placeholders."""
    split, number = line_with(form, lambda cell, holes: re.match(r"\w+: ", cell) and fits(cell, holes), what)
    name, literal = split[number][0].split(" ", 1)
    return name, literal, split[number][1]


def names(name):
    """Return the ways to write the name of a field, plain and bold."""
    return [name, name + "**", name[:-1] + "**:"]


def read_list(text):
    """Return version, number of entries and rules of the reflex list."""
    version = need(re.search(r"^## Reflexliste, Version (\S+)", text, re.M), "Version der Reflexliste")[1]
    entries = need(re.findall(r"^- \*\*(R\d+)\b", text, re.M), "Einträge der Reflexliste")
    return version, len(entries), sorted(set(entries), key=lambda rule: int(rule[1:]))


def generate(concept, reflex_list, answer=""):
    """Return the patterns and the text that says where they come from."""
    edition = need(re.search(r"^Geltende Fassung: (\S+)", concept, re.M), "Geltende Fassung des Konzepts")[1]
    result = need(section(concept, RESULT), "Vorlage «{}»".format(RESULT))
    own = section(concept, ANSWER)
    if own and answer:
        raise SourceError("Das Konzept hat die Vorlage «{}» schon; --antwort weglassen".format(ANSWER))
    reply = need(own or section(answer, ANSWER), "Vorlage «{}», sonst --antwort angeben".format(ANSWER))
    version, count, rules = read_list(reflex_list)

    heading = need(re.search(r"^## (\S+)\n(?=\S+ ‹n› \| )", result, re.M), "Überschrift über der Schrittzeile")[1]
    step = cells(result.split("## " + heading + "\n")[1].splitlines()[0])
    step_word = need(step[0][0].split(HOLE)[0].strip(), "Wort am Anfang der Schrittzeile")
    clock = need(next((hole for _, holes in step for hole in holes if re.fullmatch(r"hh(\W)mm\1ss", hole)), ""),
                 "Uhrzeit in der Schrittzeile")

    confirmation, start = line_with(result, lambda _, holes: holes == ["Version"], "Bestätigung mit der Version der Liste")
    confirm_word = need(confirmation[0][0], "Wort am Anfang der Bestätigung")
    states = [cell[:-1].strip() for cell, _ in confirmation[start + 1:] if re.fullmatch(r"[^:\0]+ \0", cell)]
    states = need([state for state in states if not any(other != state and other in state for other in states)],
                  "Urteile in der Bestätigung")

    all_of_all = "{0} von {0} ".format(HOLE)
    checked_name, checked, _ = field(reply, lambda cell, _: all_of_all in cell, "Feld mit «‹n› von ‹n› …»")
    checked = checked.replace(HOLE, str(count), 2)
    parts = [part.strip() for part in re.split("[{},]".format(HOLE), checked) if part.strip()]
    verb = parts[0].split()[-1]

    logged_name, _, holes = field(reply, lambda cell, holes: cell.endswith(": " + HOLE) and "«" in holes[0],
                                  "Feld mit Angaben in «…»")
    said = re.findall(r"«([^»]*)»", holes[0])
    values = [FINDING + "‹Nummer›"] + said
    # a number has to follow, otherwise any word with that beginning would do
    values = [value.split("‹")[0] + digit for value in values for digit in ("123456789" if "‹" in value else [""])]

    note = "erzeugt, siehe {}; nicht von Hand ändern".format(VIEW)
    patterns = {
        "schrittzeile": {"name": "Schrittzeile", "note": note, "line": [step_word, SEPARATOR],
                         "any": [clock[2], SHELL_TIME], "not": [confirm_word, heading + ":"]},
        "bestaetigung": {"name": "Bestätigung mit der geltenden Reflexliste " + version, "note": note,
                         "line": [confirm_word, SEPARATOR, version]},
        "reflexe_feld": {"name": "Abgleich der Reflexliste", "note": note, "line": [step_word, *parts],
                         "any": names(checked_name),
                         "not": ["{} nicht {}".format(name, verb) for name in names(checked_name)]},
        "journale_feld": {"name": "Journale", "note": note, "line": [step_word],
                          "any": ["{} {}".format(name, value) for name in names(logged_name) for value in values]},
        "reflexliste": {"name": "Abgleich der Reflexliste zu", "note": note, "any": states, "each": rules},
    }
    view = ("Erzeugt von .claude/scripts/generate_patterns.py, nicht von Hand ändern: die Muster {}. Sie sind eine "
            "Ansicht und kein eigener Ort (R47). Quellen: Konzept {}, Teil «Vorlagen», «{}»; «{}» {}; Reflexliste {} "
            "mit {} Einträgen.").format(
                ", ".join(patterns), edition, RESULT, ANSWER,
                "ebenda" if own else "aus einer vorläufigen Quelle, noch nicht im Konzept", version, count)
    return patterns, view + SUM + checksum(patterns, view)


def checksum(patterns, view):
    """Return a checksum of the patterns and of the text about their sources."""
    return hashlib.sha256(json.dumps([patterns, view], ensure_ascii=False, sort_keys=True).encode()).hexdigest()[:16]


def put(text, patterns, view):
    """Replace the generated lines in the text of the file; everything else stays as it is."""
    for indent, name, value in [("  ", VIEW, view)] + [("    ", *item) for item in patterns.items()]:
        text, hits = re.subn(r'^{}"{}": .*?(,?)$'.format(indent, name),
                             lambda m: '{}"{}": {}{}'.format(indent, name, json.dumps(value, ensure_ascii=False), m[1]),
                             text, flags=re.M)
        if hits != 1:
            raise SourceError("genau eine Zeile «{}» erwartet in {}".format(name, TARGET.name))
    json.loads(text)
    return text


def main(arguments=None):
    parser = argparse.ArgumentParser(description=__doc__, formatter_class=argparse.RawDescriptionHelpFormatter)
    parser.add_argument("--konzept", required=True, type=Path)
    parser.add_argument("--reflexliste", required=True, type=Path)
    parser.add_argument("--antwort", type=Path)
    parser.add_argument("--check", action="store_true")
    parser.add_argument("--target", type=Path, default=TARGET, help=argparse.SUPPRESS)
    given = parser.parse_args(arguments)
    try:
        sources = [path.read_text(encoding="utf-8") if path else ""
                   for path in (given.konzept, given.reflexliste, given.antwort)]
        old = given.target.read_text(encoding="utf-8")
        new = put(old, *generate(*sources))
    except (OSError, ValueError, SourceError) as error:
        print("Fehler:", error, file=sys.stderr)
        return 2
    if given.check:
        print("entspricht den Quellen" if new == old else "entspricht NICHT den Quellen, neu erzeugen")
        return int(new != old)
    given.target.write_text(new, encoding="utf-8")
    print("erzeugt" if new != old else "unverändert")
    return 0


if __name__ == "__main__":
    sys.exit(main())

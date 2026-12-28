# repo-reflex

Ein Plugin, das Hooks ausführt, die eine Datei im Repo als Text beschreibt. Welche Hooks es gibt, worauf sie achten und was sie sagen, steht nur in dieser Datei. Wer einen Hook ändert oder hinzufügt, ändert die Datei; das Plugin bleibt, wie es ist.

- **Ort der Datei:** `source.json` (Repo, Branch, Pfad). Das Repo muss öffentlich lesbar sein.
- **Änderungen** wirken nach höchstens etwa 10 Minuten: GitHub und das Plugin behalten die Datei je bis zu 5 Minuten. Ist das Repo nicht erreichbar oder die Datei kein gültiges JSON, gilt die letzte gute Kopie.
- **Fehler** in einem einzelnen Hook nennt das Plugin beim Start und bei jeder Nachricht, bis die Datei stimmt, höchstens fünf auf einmal; die übrigen Hooks laufen. Stimmt die Datei sonst, nennt es auch Namen, die ein Hook abfragt, aber keiner merkt oder zählt.

## Was die Datei kann, und was nicht

Die Datei ist Text (JSON). Sie wird gelesen und nie als Code ausgeführt. Es gibt kein Feld für Befehle, Skripte, Pfade oder Adressen; ein unbekanntes Feld macht den Hook ungültig. Ein Hook kann nur suchen, sich etwas merken, zählen, etwas sagen oder einen Werkzeugaufruf ablehnen. Erlauben kann er nichts.

Beim Installieren warnt Claude trotzdem, das Plugin könne Code ausführen. Das stimmt für jedes Plugin mit Hooks: Ausgeführt wird das feste Skript `hooks/reflex.py` aus dem Plugin, sonst nichts.

## Aufbau der Datei

| Teil | Inhalt |
| --- | --- |
| Texte | jeder Text auf oberster Ebene, z. B. `location`; in Meldungen als `{location}` verwendbar |
| `events` | Ereignisse für den Hook in `.claude/hooks/`, der in Sitzungen im Repo läuft; das Plugin beachtet sie nicht |
| `patterns` | Muster: wonach gesucht wird |
| `hooks` | die Hooks, in der Reihenfolge, in der sie laufen |

### Muster

Ein Muster hat einen `name` (so heisst es in Meldungen) und trifft auf eine Zeile zu, wenn sie alle Texte von `line`, mindestens einen von `any` und keinen von `not` enthält. Gross- und Kleinschreibung zählt nicht. Mit `each` muss jeder dieser Einträge als ganzes Wort in einer solchen Zeile oder in einer Liste darunter stehen.

### Hooks

| Feld | Bedeutung |
| --- | --- |
| `note` | Notiz, ohne Wirkung |
| `on` | Ereignisse: SessionStart, UserPromptSubmit, SubagentStart, PreToolUse, PostToolUse, PostToolUseFailure, PostToolBatch, Stop, SubagentStop |
| `who` | nur im Hauptgespräch (`main`) oder nur in Agenten (`agent`) |
| `tools` | nur bei diesen Werkzeugen |
| `read` | worin gesucht wird: `input` (Werkzeugeingabe), `answer` (letzte Antwort), `prompt` (Nachricht) |
| `if_found` | alle diese Muster stehen darin, bei `each` mit allen Einträgen |
| `if_missing` | mindestens eines fehlt darin und ist auch nicht gemerkt; `{missing}` nennt, was fehlt |
| `if_kept`, `if_not_kept` | gemerkt oder nicht gemerkt; ein Muster mit `each` gilt erst als gemerkt, wenn alle Einträge gemerkt sind |
| `if_every` | `{"counter": "x", "n": 6}`: bei jedem sechsten Stand des Zählers; `{count}` nennt ihn |
| `keep` | gefundene Muster merken |
| `mark`, `forget` | einen Namen merken, einen Namen vergessen |
| `count`, `reset` | Zähler erhöhen, Zähler zurücksetzen |
| `say` | dem sagen, bei dem der Hook läuft; bei Stop und SubagentStop arbeitet er darauf einmal weiter |
| `tell_main` | nur mit `who`: `agent`; dem Hauptgespräch sagen, mit einem seiner nächsten Hinweise; `{agent}` nennt den Agenten |
| `deny` | nur bei PreToolUse: den Aufruf ablehnen, mit diesem Grund |

Alle Bedingungen eines Hooks müssen zutreffen. Gemerkt und gezählt wird je Agent; `if_kept` und `if_not_kept` sehen in einem Agenten auch, was im Hauptgespräch gemerkt ist, `if_missing` nicht.

### Beispiel

```json
{"note": "Nach jedem Commit erinnern", "on": ["PostToolUse"], "tools": ["Bash"], "read": "input", "if_found": ["commit"], "say": "Führe die Journale nach."}
```

## Grenzen

- Neue Fähigkeiten, die oben nicht stehen, brauchen eine neue Version des Plugins.
- Es sieht nur, ob Angaben dastehen, nicht ob sie stimmen.
- Was ein Skript in eine Datei schreibt, sieht es nicht, nur was in der Werkzeugeingabe selbst steht.
- Gibt ein Agent einem anderen einen Auftrag, geht `tell_main` trotzdem an das Hauptgespräch.
- Es liest Werkzeugeingaben, Nachrichten und Antworten lokal und sendet nichts davon. Gespeichert werden nur Namen, Zähler und Texte aus der Datei, dazu Art und Kennung eines Agenten, für den eine Meldung offen ist.
- Wer in den Branch schreiben darf, bestimmt, was Claude gesagt bekommt und welche Aufrufe abgelehnt werden, in allen Gesprächen des Kontos.
- In einer Sitzung im Repo selbst kommt der Hinweis vermutlich doppelt (nicht beobachtet), weil dort auch der Hook aus `.claude/hooks/` läuft.
- `deny` ist keine sichere Sperre: Ist die Datei nicht ladbar und keine Kopie da, geht der Aufruf durch. Ohne `tools` und ohne Bedingung lehnt es jeden Werkzeugaufruf ab, bis die Datei berichtigt ist.
- Das Skript startet vor und nach jedem Werkzeugaufruf, auch ohne passenden Hook (gemessen je rund 40 ms).
- Es braucht `python3` und `curl`.

# repo-reflex

Ein Plugin, das Hooks ausführt, die Dateien im Repo als Text beschreiben. In welchen Projekten es arbeitet, welche Hooks es gibt, worauf sie achten und was sie sagen, steht nur in diesen Dateien. Wer etwas ändert, ändert eine Datei; das Plugin bleibt, wie es ist.

Wer am Plugin oder an den Hooks weiterarbeitet, liest zuerst [Weiterarbeiten](#weiterarbeiten).

- **Einstieg:** `source.json` im Plugin nennt eine einzige Datei (Repo, Branch, Pfad), den Einstieg. Er nennt die Projekte und wo deren Dateien liegen. Zieht die Datei eines Projekts um, ändert man nur den Einstieg.
- **Überall gleich:** Das Plugin ist im Claude-Konto gespeichert; der Einstieg gilt darum in jedem Gespräch, in dem das Plugin läuft.
- Alle genannten Repos müssen öffentlich lesbar sein.
- **Änderungen** wirken nach höchstens etwa 10 Minuten: GitHub und das Plugin behalten die Datei je bis zu 5 Minuten. Ist das Repo nicht erreichbar oder die Datei kein gültiges JSON, gilt die letzte gute Kopie.
- **Fehler** in einem einzelnen Hook nennt das Plugin beim Start und bei jeder Nachricht, bis die Datei stimmt, höchstens fünf auf einmal; die übrigen Hooks laufen. Stimmt die Datei sonst, nennt es auch Namen, die ein Hook abfragt, aber keiner merkt oder zählt.

## Was die Datei kann, und was nicht

Die Datei ist Text (JSON). Sie wird gelesen und nie als Code ausgeführt. Es gibt kein Feld für Befehle, Skripte oder Dateien auf dem Rechner; die einzige Adresse, zu der sie führen kann, ist eine weitere solche Datei auf GitHub; ein unbekanntes Feld macht den Hook ungültig. Ein Hook kann nur suchen, sich etwas merken, zählen, etwas sagen oder einen Werkzeugaufruf ablehnen. Erlauben kann er nichts.

Beim Installieren warnt Claude trotzdem, das Plugin könne Code ausführen. Das stimmt für jedes Plugin mit Hooks: Ausgeführt werden die festen Skripte `hooks/run.sh` und `hooks/reflex.py` aus dem Plugin, sonst nichts.

## Der Einstieg: Projekte

```json
{"projects": [{"name": "Beispiel", "repository": "besitzer/repo", "ref": "main", "path": ".claude/reflexes.json", "active": "recognised", "recognise": ["besitzer/repo"]}]}
```

| Feld | Bedeutung |
| --- | --- |
| `name` | Name des Projekts; jedes Projekt merkt und zählt für sich |
| `repository`, `ref`, `path` | wo die Datei des Projekts liegt |
| `active` | `always`: in jedem Gespräch, auch ausserhalb des Projekts; `recognised`: erst wenn das Projekt im Gespräch erkannt ist; `never`: nie |
| `recognise` | Texte, an denen das Projekt erkannt wird: im Arbeitsordner, in einer Nachricht oder in einer Werkzeugeingabe |
| `note` | Notiz, ohne Wirkung |

Gesucht wird nach ganzen Wörtern, ohne Gross- und Kleinschreibung. Erkannt bleibt ein Projekt, bis das Gespräch 7 Tage lang ruht.

**Umzug des Einstiegs ohne neues Plugin:** Am alten Ort bleibt eine Datei mit `{"moved": {"repository": "besitzer/repo", "ref": "main", "path": "neuer/ort.json"}}` stehen. Das Plugin liest dann den Einstieg am neuen Ort; das geht einmal, nicht mehrfach hintereinander.

Höchstens 10 Projekte. Der Einstieg kann selbst `patterns` und `hooks` haben; diese gelten in jedem Gespräch.

Claude Code sagt einem Hook nicht, in welchem Claude-Projekt das Gespräch läuft. Darum braucht es `recognise`, und mit `recognised` schweigen die Hooks, bis einer der Texte vorkommt.

## Aufbau der Datei eines Projekts

| Teil | Inhalt |
| --- | --- |
| Texte | jeder Text auf oberster Ebene, z. B. `location`; in Meldungen als `{location}` verwendbar |
| `events` | Ereignisse für den Hook in `.claude/hooks/`, der in Sitzungen im Repo läuft und auch `text` und `location` liest; das Plugin beachtet `events` nicht |
| `patterns` | Muster: wonach gesucht wird |
| `hooks` | die Hooks, in der Reihenfolge, in der sie laufen |

### Muster

Ein Muster hat einen `name` (so heisst es in Meldungen), mindestens `line` oder `any` und auf Wunsch eine `note`. Es trifft auf eine Zeile zu, wenn sie alle Texte von `line`, mindestens einen von `any` und keinen von `not` enthält. Gross- und Kleinschreibung zählt nicht. Mit `each` muss jeder dieser Einträge als ganzes Wort in einer solchen Zeile oder in einer Liste darunter stehen.

### Hooks

| Feld | Bedeutung |
| --- | --- |
| `note` | Notiz, ohne Wirkung |
| `on` | Ereignisse, siehe unten |
| `who` | nur im Hauptgespräch (`main`) oder nur in Agenten (`agent`) |
| `tools` | nur bei diesen Werkzeugen |
| `read` | worin gesucht wird, nötig für `if_found` und `keep`: `input` (Werkzeugeingabe), `answer` (letzte Antwort), `prompt` (Nachricht), `event` (alles, was das Ereignis mitbringt, als Zeilen `feld: wert`, z. B. `source: compact`) |
| `if_found` | alle diese Muster stehen darin, bei `each` mit allen Einträgen |
| `if_missing` | mindestens eines fehlt darin und ist auch nicht gemerkt; `{missing}` nennt, was fehlt |
| `if_kept`, `if_not_kept` | gemerkt oder nicht gemerkt; ein Muster mit `each` gilt erst als gemerkt, wenn alle Einträge gemerkt sind |
| `if_every` | `{"counter": "x", "n": 6}`: bei jedem sechsten Stand des Zählers; `{count}` nennt ihn |
| `keep` | gefundene Muster merken |
| `mark`, `forget` | einen Namen merken, einen Namen vergessen |
| `count`, `reset` | Zähler erhöhen, Zähler zurücksetzen |
| `say` | dem sagen, bei dem der Hook läuft; bei Stop und SubagentStop arbeitet er darauf einmal weiter, bei PreCompact ist es eine Anweisung für die Zusammenfassung |
| `tell_main` | dem Hauptgespräch sagen, mit einem seiner nächsten Hinweise; für Agenten (`who`: `agent`) und für Ereignisse ohne `say`; `{agent}` nennt den Agenten, `{event}` das Ereignis |
| `deny` | ablehnen oder verhindern, mit diesem Grund |

Alle Bedingungen eines Hooks müssen zutreffen. Gemerkt und gezählt wird je Agent; `if_kept` und `if_not_kept` sehen in einem Agenten auch, was im Hauptgespräch gemerkt ist, `if_missing` nicht.

### Ereignisse

| Was der Hook dort kann | Ereignisse |
| --- | --- |
| `say` | SessionStart, SubagentStart, PostToolUse, PostToolUseFailure, PostToolBatch, Stop, SubagentStop, PostModelSwitch |
| `say` und `deny` | UserPromptSubmit, UserPromptExpansion, PreToolUse, PreCompact |
| `deny` und `tell_main` | PermissionRequest, PreSkillShellCommand, PreModelSwitch, TaskCreated, TaskCompleted, TeammateIdle, ConfigChange, Elicitation, ElicitationResult |
| nur `tell_main` | Setup, InstructionsLoaded, MessageDisplay, PermissionDenied, Notification, StopFailure, Interrupt, CwdChanged, DirectoryAdded, FileChanged, PostCompact, SessionEnd |

Merken und zählen geht überall. Was die Ereignisse bedeuten, steht im [Handbuch](https://code.claude.com/docs/en/hooks). Ein Hook darf auch nur `on` und `note` haben: Dann ist festgehalten, warum dort nichts geschieht.

Bei WorktreeCreate und WorktreeRemove geht nur das. Schon ein angemeldeter Hook ersetzt dort, was sonst git tut; einer, der nichts tut, verhindert das Anlegen oder Aufräumen. Das Plugin meldet sich für diese zwei darum nicht an.

Nicht jedes Ereignis kommt in jeder Umgebung vor. FileChanged meldet nur Dateien, die ein anderer Hook zum Beobachten angemeldet hat. Bei ConfigChange, Elicitation und ElicitationResult zeigt Claude den Grund einer Ablehnung nicht an. Was `tell_main` bei SessionEnd hinterlässt, kommt nur an, wenn dasselbe Gespräch weitergeht.

### Beispiel

```json
{"note": "Nach jedem Commit erinnern", "on": ["PostToolUse"], "tools": ["Bash"], "read": "input", "if_found": ["commit"], "say": "Führe die Journale nach."}
```

## Grenzen

- Neue Fähigkeiten, die oben nicht stehen, brauchen eine neue Version des Plugins, siehe [Das Plugin ändern](#das-plugin-ändern).
- Es sieht nur, ob Angaben dastehen, nicht ob sie stimmen: Eine alte Reflexliste, zwei ungleiche Zahlen oder ein Abgleich, in dem Einträge fehlen, fallen ihm nicht auf. Das prüft, wer die Spur liest.
- Ob eine Schrittzeile am Ort der Spur steht, erkennt es nur am Aufruf: Er schreibt mit `mcp__Claude_Docs__update`, `create` oder `batch` in die History, und die ganze Zeile steht in einem Text. Auf zwei Zellen verteilt oder auf einem anderen Weg eingetragen (hochgeladene Datei), zählt sie nicht. Ob sie im richtigen Teil steht, sieht es nicht.
- Die History ist ein Dokument mit einer Kennung. Jeder Eintrag darin zählt als Eintrag im Journal, auch eine Schrittzeile oder eine Korrektur. Fehlt nur der Eintrag zur Abweichung (R101), meldet es das nicht.
- Eine Meldung unter einer Antwort (Stop) kommt einmal. Ob das Fehlende danach nachgeholt ist, prüft es nicht nochmals.
- Nach dem Verdichten schickt es nur ins Inhaltsverzeichnis. Was dann zu tun ist, steht dort; ob es getan wurde, sieht es nicht.
- Was ein Skript in eine Datei schreibt, sieht es nicht, nur was in der Werkzeugeingabe selbst steht.
- Gibt ein Agent einem anderen einen Auftrag, geht `tell_main` trotzdem an das Hauptgespräch.
- Es liest Werkzeugeingaben, Nachrichten und Antworten lokal und sendet nichts davon. Gespeichert werden nur Namen, Zähler und Texte aus der Datei, dazu Art und Kennung eines Agenten, für den eine Meldung offen ist.
- Wer in den Branch des Einstiegs oder eines Projekts schreiben darf, bestimmt, was Claude gesagt bekommt und welche Aufrufe abgelehnt werden, in allen Gesprächen des Kontos.
- In einer Sitzung im Repo selbst kommt der Hinweis vermutlich doppelt (nicht beobachtet), weil dort auch der Hook aus `.claude/hooks/` läuft.
- `deny` ist keine sichere Sperre: Ist die Datei nicht ladbar und keine Kopie da, geht der Aufruf durch.
- Bei jedem Ereignis läuft eine kurze Vorprüfung (gemessen rund 4 ms). Das Skript selbst (rund 40 ms) startet nur, wenn eine Datei bei diesem Ereignis etwas tut, und immer bei SessionStart, UserPromptSubmit und PostToolBatch. Nur diese drei holen die Dateien neu.
- Ein `deny` ohne Bedingung sperrt alles, bis die Datei berichtigt ist: bei PreToolUse ohne `tools` jeden Werkzeugaufruf, bei UserPromptSubmit jede Nachricht in allen Gesprächen; bei TeammateIdle oder TaskCompleted wird die Arbeit nie fertig.
- Ist GitHub nicht erreichbar und keine Kopie da, wartet jede Nachricht einige Sekunden.
- Es braucht `sh`, `grep`, `python3` und `curl`.

## Weiterarbeiten

**Warum ein Plugin:** Hooks aus `.claude/settings.json` liefen in Cloud-Gesprächen eines Claude-Projekts nicht, Hooks aus einem Plugin schon (beobachtet am 28.12.2026).

Für die Arbeit im Repo gilt `CLAUDE.md`. Alle Befehle laufen ab der Wurzel des Repos.

### Wo was steht

| Was | Ort |
| --- | --- |
| Projekte und Geltung | `.claude/repo-reflex.json` |
| Muster und Hooks von Orenta, je mit Begründung in `note` | `.claude/reflexes.json` |
| Erzeugen der Muster, die Formen des Konzepts erkennen | `.claude/scripts/generate_patterns.py` |
| Code | `hooks/reflex.py`, Vorprüfung `hooks/run.sh`, angemeldete Ereignisse `hooks/hooks.json` |
| erwartetes Verhalten, Fall für Fall | `hooks/test_reflex.py` |
| Hook für Sitzungen im Repo selbst | `.claude/hooks/concept_reminder.py` |
| Gründe der Änderungen | [Pull Requests](https://github.com/orenta-platform/orenta-skeleton/pulls?q=is%3Apr+repo-reflex), dazu Nummer 7, und die Commits |
| Regeln, Entscheide, Befunde | über das Inhaltsverzeichnis; sein Link ist `location` in `.claude/reflexes.json`. In der History in den Unterteilen «Befunde laufend» und «Einträge laufend» nach «Hook-» suchen |

### Einen Hook ändern (ohne neues Plugin)

1. `.claude/reflexes.json` ändern und in `hooks/test_reflex.py` einen Fall dazu schreiben. Nutzt er ein Ereignis, das im Einstieg unter «Ohne Aktion» steht, es dort streichen.
   - **Neue Reflexliste oder neue Fassung des Konzepts:** nichts zu tun. Nur eine neue Form in den Vorlagen braucht eine Änderung, siehe [Formen neu erzeugen](#formen-neu-erzeugen).
   - **Neuer Ort eines Journals:** Kennung und Link in `any` von `zeitjournal` oder `history`. `history` ist zugleich der Ort der Spur; bekommt die Spur ein eigenes Dokument, braucht es ein eigenes Muster.
   - **Neuer Ort des Inhaltsverzeichnisses:** `location` und das Muster `orenta`, dazu `recognise` im Einstieg.
   - **Neuer Text auf oberster Ebene:** auch in `.claude/hooks/test_concept_reminder.py` nennen, dort sind die Teile aufgezählt.
2. Tests laufen lassen, Pull Request, zusammenführen. Die CI führt diese Tests nicht aus:

```sh
python3 -m unittest discover -s plugins/repo-reflex/hooks
python3 -m unittest discover -s .claude/hooks
python3 -m unittest discover -s .claude/scripts
```

### Formen neu erzeugen

Welche Form Schrittzeile, Bestätigung und die Felder unter einer Antwort haben, steht nur im Konzept, Teil «Vorlagen»; dorthin führt das Inhaltsverzeichnis. Die Muster dazu in `.claude/reflexes.json` sind eine erzeugte Ansicht: `ansicht` nennt sie und ihre Quelle. Von Hand ändert man sie nie, ein Test meldet das.

Die Muster kennen nur die Form. Version, Länge und Einträge der Reflexliste und die Fassung des Konzepts stehen nur an deren Ort und gehören nicht in die Datei; auch das meldet ein Test.

Womit die Nummer eines Befunds beginnt (M, B), sagen die Vorlagen nicht; das steht in `FINDINGS` im Skript. Beide gelten nebeneinander, denn alte Nummern bleiben.

Ändert sich eine Form in den Vorlagen, das Konzept ganz als Markdown exportieren und:

```sh
python3 .claude/scripts/generate_patterns.py --konzept KONZEPT.md
```

- `--check` ändert nichts und meldet, ob die Datei der Quelle entspricht. Ohne Export merkt kein Test, dass sich eine Form geändert hat; das Konzept ist nicht öffentlich lesbar.
- Findet das Skript eine Form nicht mehr, bricht es ab und ändert nichts.

### Das Plugin ändern

1. Code, Tests und dieses README ändern; ein neues Feld für Hooks braucht in `hooks/reflex.py` einen Eintrag in `FIELDS` (Listen in `LISTS`, Texte in `TEXTS`), bei einer Wirkung auch in `ACTIONS`, dazu die Prüfung in `hook_error` und die Ausführung in `run`. Dann `version` in `.claude-plugin/plugin.json` erhöhen, `claude plugin validate plugins/repo-reflex`.
2. Zusammenführen, dann packen:

```sh
rm -rf /tmp/pack && cp -r plugins/repo-reflex /tmp/pack && cp LICENSE /tmp/pack/
rm -f /tmp/pack/hooks/test_reflex.py /tmp/repo-reflex.plugin
(cd /tmp/pack && zip -qr /tmp/repo-reflex.plugin . -x "*__pycache__*")
```

3. Der Besitzer des Kontos entfernt in den Einstellungen von Claude unter «Plugins» die alte Version und lädt die Datei hoch. Laufende Gespräche behalten die alte Version.
4. Neue Felder erst danach in den Dateien verwenden; eine ältere Version, auch in laufenden Gesprächen, meldet sie als Fehler und lässt den Hook aus.

### Im echten Gespräch prüfen

Die Tests ersetzen das nicht. In einem neuen Gespräch im Projekt:

> Lass einen Agenten die Datei README.md in orenta-platform/orenta-skeleton lesen und in zwei Sätzen zusammenfassen. Nenne danach wörtlich jeden Hinweis, der mit [repo-reflex beginnt.

Zu erwarten sind Hinweise von SessionStart, UserPromptSubmit und PostToolBatch, beim Agenten von SubagentStart, und eine Meldung, wenn im Auftrag, im Bericht des Agenten, unter der Antwort oder am Ort der Spur etwas fehlt.

Danach das Gespräch verdichten (`/compact`, wo es das gibt, sonst warten, bis es von selbst geschieht). Zu erwarten: Der Hinweis von SessionStart sagt, dass verdichtet wurde und das Inhaltsverzeichnis neu zu öffnen ist, und Claude öffnet es als Erstes.

### Was nicht im Handbuch auffällt

- UserPromptSubmit kommt auch, wenn ein Agent abgibt; SubagentStart auch, wenn ein Agent fortgesetzt wird. Beides ist im Code und in den Hooks berücksichtigt.
- Nach dem Verdichten kommt SessionStart nochmals, mit `source: compact`; was sich das Plugin gemerkt hat, gilt weiter, solange die Kennung des Gesprächs dieselbe bleibt (nicht beobachtet). Der Hinweis dort hängt darum nicht davon ab.
- Ein Agent im Hintergrund gibt über das Werkzeug `SubagentHandback` ab; der Bericht steht in dessen Eingabe, nicht in der letzten Antwort.
- Das Werkzeug zum Beauftragen heisst `Agent` (vor Claude Code 2.1.63 `Task`).
- `test_nothing_of_the_file_is_in_the_script` schlägt auch an, wenn ein Wort aus der Datei zufällig im Code vorkommt.

### Geprüft und verworfen

- **Derselbe Hinweis schon bei PreCompact, als Anweisung an die Zusammenfassung:** Er sagt nichts, was SessionStart nicht gleich danach sagt, und ob er in der Zusammenfassung steht, entscheidet das Modell.
- **Ort des Einstiegs im Claude-Gedächtnis:** Im Handbuch fand sich kein Weg, auf dem ein Hook es lesen kann.
- **Einstellung des Plugins (`userConfig`):** Ob die Werte Cloud-Gespräche erreichen, ist nicht belegt. Nicht nötig, denn `source.json` lässt sich vermutlich auf der Plugin-Seite unter «Bearbeiten» ändern (nicht ausprobiert), und `moved` deckt den Umzug ab.
- **WorktreeCreate selbst nachbauen:** Verlöre, was Claude Code dort sonst tut, etwa `.worktreeinclude`.

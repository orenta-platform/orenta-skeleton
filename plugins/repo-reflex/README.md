# repo-reflex

Ein Plugin, das Hooks ausführt, die Dateien im Repo als Text beschreiben. In welchen Projekten es arbeitet, welche Hooks es gibt, worauf sie achten und was sie sagen, steht nur in diesen Dateien. Wer etwas ändert, ändert eine Datei; das Plugin bleibt, wie es ist.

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
| `events` | Ereignisse für den Hook in `.claude/hooks/`, der in Sitzungen im Repo läuft; das Plugin beachtet sie nicht |
| `patterns` | Muster: wonach gesucht wird |
| `hooks` | die Hooks, in der Reihenfolge, in der sie laufen |

### Muster

Ein Muster hat einen `name` (so heisst es in Meldungen) und trifft auf eine Zeile zu, wenn sie alle Texte von `line`, mindestens einen von `any` und keinen von `not` enthält. Gross- und Kleinschreibung zählt nicht. Mit `each` muss jeder dieser Einträge als ganzes Wort in einer solchen Zeile oder in einer Liste darunter stehen.

### Hooks

| Feld | Bedeutung |
| --- | --- |
| `note` | Notiz, ohne Wirkung |
| `on` | Ereignisse, siehe unten |
| `who` | nur im Hauptgespräch (`main`) oder nur in Agenten (`agent`) |
| `tools` | nur bei diesen Werkzeugen |
| `read` | worin gesucht wird: `input` (Werkzeugeingabe), `answer` (letzte Antwort), `prompt` (Nachricht), `event` (alles, was das Ereignis mitbringt, als Zeilen `feld: wert`, z. B. `source: compact`) |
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

- Neue Fähigkeiten, die oben nicht stehen, brauchen eine neue Version des Plugins.
- Es sieht nur, ob Angaben dastehen, nicht ob sie stimmen.
- Was ein Skript in eine Datei schreibt, sieht es nicht, nur was in der Werkzeugeingabe selbst steht.
- Gibt ein Agent einem anderen einen Auftrag, geht `tell_main` trotzdem an das Hauptgespräch.
- Es liest Werkzeugeingaben, Nachrichten und Antworten lokal und sendet nichts davon. Gespeichert werden nur Namen, Zähler und Texte aus der Datei, dazu Art und Kennung eines Agenten, für den eine Meldung offen ist.
- Wer in den Branch des Einstiegs oder eines Projekts schreiben darf, bestimmt, was Claude gesagt bekommt und welche Aufrufe abgelehnt werden, in allen Gesprächen des Kontos.
- In einer Sitzung im Repo selbst kommt der Hinweis vermutlich doppelt (nicht beobachtet), weil dort auch der Hook aus `.claude/hooks/` läuft.
- `deny` ist keine sichere Sperre: Ist die Datei nicht ladbar und keine Kopie da, geht der Aufruf durch. Ohne `tools` und ohne Bedingung lehnt es jeden Werkzeugaufruf ab, bis die Datei berichtigt ist.
- Bei jedem Ereignis läuft eine kurze Vorprüfung (gemessen rund 4 ms). Das Skript selbst (rund 40 ms) startet nur, wenn eine Datei bei diesem Ereignis etwas tut, und immer bei SessionStart, UserPromptSubmit und PostToolBatch. Nur diese drei holen die Dateien neu.
- Ein `deny` ohne Bedingung bei UserPromptSubmit sperrt jede Nachricht in allen Gesprächen, bis die Datei berichtigt ist; bei TeammateIdle oder TaskCompleted wird die Arbeit nie fertig.
- Ist GitHub nicht erreichbar und keine Kopie da, wartet jede Nachricht einige Sekunden.
- Es braucht `sh`, `grep`, `python3` und `curl`.

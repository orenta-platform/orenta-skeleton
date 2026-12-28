# repo-reflex

Das Plugin enthält nur die Technik. Was es sagt und worauf es achtet, steht in einer Datei im Repo.

- **Ort der Datei:** `source.json` (Repo, Branch, Pfad). Das Repo muss öffentlich lesbar sein.
- **Änderungen** im Repo wirken nach höchstens etwa 5 Minuten, ohne neues Plugin. Ist das Repo nicht erreichbar, gilt die letzte gute Kopie.

## Hinweis

`location` (Link), `text` (mit `{location}`) und `events`: SessionStart, UserPromptSubmit, SubagentStart, PostToolBatch.

## Kontrolle bei der Abgabe (`handover`)

Am Ende einer Arbeit (Stop, SubagentStop) nennt das Plugin einmal, welche Angaben fehlen.

- `marker`: Nur wenn eine dieser Zeichenfolgen in einer Werkzeugeingabe der Sitzung vorkam, wird geprüft.
- `checks`: Eine Prüfung ist erfüllt, wenn eine Zeile der Antwort oder einer Werkzeugeingabe derselben Arbeit alle Zeichenfolgen von `line` enthält.
- `text`: die Meldung, mit `{missing}` und `{location}`.

Still bleibt es ohne Werkzeugaufruf, ohne `marker`, solange ein Agent noch läuft, und beim zweiten Mal.

## Grenzen

- Es sieht nur, ob die Angaben dastehen, nicht ob sie stimmen.
- Es sperrt nichts. Claude arbeitet nach der Meldung einmal weiter.
- Es liest Werkzeugeingaben und die letzte Antwort lokal. Gespeichert wird je Sitzung und Akteur nur, ob `marker` vorkam, ob Werkzeuge liefen und welche Prüfungen erfüllt sind. Nichts davon wird gesendet.
- Die Datei im Repo wird nur gelesen, nie ausgeführt. Wer in den Branch schreiben darf, bestimmt aber, was Claude gesagt bekommt.
- Es braucht `python3` und `curl`.

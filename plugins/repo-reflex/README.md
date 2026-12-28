# repo-reflex

Das Plugin enthält nur die Technik. Was es sagt und worauf es achtet, steht in einer Datei im Repo.

- **Ort der Datei:** `source.json` (Repo, Branch, Pfad). Das Repo muss öffentlich lesbar sein.
- **Änderungen** im Repo wirken nach höchstens etwa 10 Minuten, ohne neues Plugin: GitHub und das Plugin behalten die Datei je bis zu 5 Minuten. Ist das Repo nicht erreichbar, gilt die letzte gute Kopie.

## Hinweis

`location` (Link), `text` (mit `{location}`) und `events`: SessionStart, UserPromptSubmit, SubagentStart, PostToolBatch.

## Kontrolle der Antwort (`answer`)

Am Ende jeder Antwort im Hauptgespräch (Stop) nennt das Plugin einmal, welche Angaben darin fehlen.

- `marker`: Geprüft wird ab dem Moment, in dem eine dieser Zeichenfolgen in einer Werkzeugeingabe der Sitzung vorkam, danach auch bei anderen Themen. Kommt sieben Tage lang keine davon vor, kann die Prüfung in dieser Sitzung wieder aufhören.
- `checks`: Eine Prüfung ist erfüllt, wenn eine Zeile der Antwort alle Zeichenfolgen von `line` enthält.
- `text`: die Meldung, mit `{missing}` und `{location}`.

## Grenzen

- Es sieht nur, ob die Angaben dastehen, nicht ob sie stimmen; auch eine leere Vorlage der Zeile gilt. Den Abgleich je Eintrag der Reflexliste prüft es nicht.
- Berichte von Agenten prüft es nicht: Sie können schon zugestellt sein, bevor der Hook am Ende eines Agenten läuft.
- Es sperrt nichts. Claude arbeitet nach der Meldung einmal weiter.
- Es liest Werkzeugeingaben und die letzte Antwort lokal. Gespeichert wird je Sitzung nur eine leere Datei, wenn `marker` vorkam. Gesendet wird nichts davon.
- Die Datei im Repo wird nur gelesen, nie ausgeführt. Wer in den Branch schreiben darf, bestimmt aber, was Claude gesagt bekommt.
- In einer Sitzung im Repo selbst kommt der Hinweis vermutlich doppelt (nicht beobachtet), weil dort auch der Hook aus `.claude/hooks/` läuft.
- Es braucht `python3` und `curl`.

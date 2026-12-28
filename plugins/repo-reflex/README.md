# repo-reflex

Das Plugin enthält nur die Technik. Was es sagt, worauf es achtet und welche Liste gilt, steht in einer Datei im Repo.

- **Ort der Datei:** `source.json` (Repo, Branch, Pfad). Das Repo muss öffentlich lesbar sein.
- **Änderungen** im Repo wirken nach höchstens etwa 10 Minuten, ohne neues Plugin: GitHub und das Plugin behalten die Datei je bis zu 5 Minuten. Ist das Repo nicht erreichbar, gilt die letzte gute Kopie.

## Hinweis

`location` (Link), `text` (mit `{location}`) und `events`: SessionStart, UserPromptSubmit, SubagentStart, PostToolBatch.

## Kontrolle der Antwort (`answer`)

Am Ende jeder Antwort im Hauptgespräch (Stop) nennt das Plugin einmal, welche Angaben darin fehlen.

- `marker`: Geprüft wird ab dem Moment, in dem eine dieser Zeichenfolgen in einer Werkzeugeingabe der Sitzung vorkam, danach auch bei anderen Themen. Kommt sieben Tage lang keine davon vor, kann die Prüfung in dieser Sitzung wieder aufhören.
- `checks`: siehe «Prüfungen».
- `text`: die Meldung, mit `{missing}` und `{location}`.

## Kontrolle der Agenten (`agent`)

- `during`: Hat ein Agent `after` Runden mit Werkzeugaufrufen lang keine passende Zeile geschrieben, sagt das Plugin es ihm, danach wieder nach ebenso vielen Runden.
- `handover`: Gibt ein Agent ab, sieht das Plugin in seinem Bericht nach und in dem, was er vorher mit Werkzeugen geschrieben hat. Fehlt etwas, erfährt es das Hauptgespräch mit einem seiner nächsten Hinweise. Der Bericht wird nicht aufgehalten.
- `marker`: Geprüft wird, wenn er in einer Werkzeugeingabe des Agenten oder des Hauptgesprächs vorkam.

## Prüfungen

Eine Zeile passt, wenn sie alle Zeichenfolgen von `line`, mindestens eine von `any` und keine von `not` enthält; Gross- und Kleinschreibung zählt nicht. Ohne `each` genügt eine passende Zeile. Mit `each` muss jeder dieser Einträge als ganzes Wort in einer passenden Zeile oder in einer Liste darunter stehen, auch nach Leerzeilen; fehlende werden genannt.

Gilt eine neue Reflexliste, ändern sich nur ihre Version und ihre Einträge in der Datei, nicht das Plugin.

## Grenzen

- Es sieht nur, ob die Angaben dastehen, nicht ob sie stimmen; auch eine leere Vorlage der Zeile gilt.
- Was ein Skript in eine Datei schreibt, sieht es nicht, nur was in der Werkzeugeingabe selbst steht. Dann kann es Angaben als fehlend melden, die in der Datei stehen; darum heisst die Meldung «Prüfe seine Spur».
- Es prüft jeden Agenten, der Werkzeuge braucht, auch reine Suchagenten.
- Beim Abgleich zählt die Nennung eines Eintrags, auch wenn die Zeile das Gegenteil sagt. Stehen mehrere Fälle derselben Regel in der Liste, unterscheidet es sie nur, wenn die Einträge in der Datei verschieden heissen.
- Gibt ein Agent einem anderen einen Auftrag, geht die Meldung trotzdem an das Hauptgespräch.
- Es sperrt nichts. Nach der Meldung zu einer Antwort arbeitet Claude einmal weiter.
- Es liest Werkzeugeingaben und die letzte Antwort lokal. Gespeichert werden je Sitzung und Agent nur Zähler, Merkmale und Zeichenfolgen aus der Datei im Repo, dazu Art und Kennung eines Agenten, dem etwas fehlt; keine Inhalte. Gesendet wird nichts davon.
- Die Datei im Repo wird nur gelesen, nie ausgeführt. Wer in den Branch schreiben darf, bestimmt aber, was Claude gesagt bekommt.
- In einer Sitzung im Repo selbst kommt der Hinweis vermutlich doppelt (nicht beobachtet), weil dort auch der Hook aus `.claude/hooks/` läuft.
- Es braucht `python3` und `curl`.

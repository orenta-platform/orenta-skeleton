# Übergabe an eine neue Sitzung

**Vorübergehend. Diese Datei wird mit einem Pull Request gelöscht, sobald ihre Erwartung erfüllt ist.**

## Kontext

Nur Orte. Was dort steht, wird dort gelesen und nicht hierher kopiert.

- Konzept: Ort und Fassung in `.claude/concept.json`
- Architektur des Produkts: https://claude.ai/artifact/SABVTmnkuH19WAo2VxPr9J
- Umsetzungsplan mit Stand und MVP 0: in der Architektur

## Aufgabe

In dieser Reihenfolge:

1. Probe, bevor gearbeitet wird:
   - Das Protokoll des Hooks ist vorhanden (`.claude/hook-log/hooks.jsonl`) und hat Einträge dieser Sitzung.
   - Das Konzept ist am Ort lesbar.
   - Die Fassung am Ort ist gleich wie im Repo.

   Geht eines davon nicht, anhalten und dem Auftraggeber melden. Steht im Repo «noch nicht angenommen»,
   gilt die Fassung als nicht gleich.
2. Die Phase Reflexe fertig bauen.
3. MVP 0 nach dem Umsetzungsplan abschliessen.

## Beziehungen

- `.claude/settings.json` und `.claude/hooks/`: der Hook, der bei jedem Schritt Ort und Fassung nennt und
  seine Aufrufe lokal protokolliert.
- `CLAUDE.md`: die Regeln für die Arbeit in diesem Repo.
- Der Pull Request, der diese Datei löscht, schliesst die Übergabe.

## Auftraggeber

Der Eigentümer, in dieser Rolle.

## Akteur

Eine KI: die neue Sitzung von Claude Code in diesem Repo.

## Erwartung

- **Mit wem:** eine neue Sitzung (KI) und der Eigentümer.
- **Wo:** im Repo orenta-skeleton, nach dem Merge dieses Standes.
- **Wodurch und womit:** Der Eigentümer schickt die erste Nachricht, und der Hook läuft.
- **Wann:** ab der ersten Nachricht, bei jedem Schritt.
- **Was:** Die Sitzung bekommt den Ort des Konzepts mit der Fassung, das Protokoll belegt es, und sie weiss
  ohne das frühere Gespräch, was zu tun ist: Probe bestanden, Phase Reflexe fertig gebaut, MVP 0
  abgeschlossen.

# Übergabe an eine neue Sitzung

**Vorübergehend. Diese Datei wird mit einem Pull Request gelöscht, sobald ihre Erwartung erfüllt ist.**

## Kontext

Nur Orte. Was dort steht, wird dort gelesen und nicht hierher kopiert.

- Wegweiser: Link in `.claude/reflexes.json`; er nennt die Orte aller Dokumente

## Aufgabe

In dieser Reihenfolge:

1. Probe, bevor gearbeitet wird:
   - Das Protokoll des Hooks ist vorhanden (`.claude/hook-log/hooks.jsonl`) und hat Einträge dieser Sitzung.
   - Der Wegweiser lässt sich öffnen.
   - Das Konzept ist von dort aus lesbar.
   - Die geltende Fassung steht zuoberst im Konzept; die Sitzung schreibt sie in ihre Spur.

   Geht eines davon nicht, anhalten und dem Auftraggeber melden.
2. Die laufende Arbeit an der Fassung des Konzepts abschliessen; Ort: Wegweiser, Arbeitsdokumente.
3. Die Phase Reflexe fertig bauen.
4. MVP 0 nach dem Umsetzungsplan abschliessen.

## Objekt

Worauf sich die Aufgabe richtet:

- die laufende Arbeit an der Fassung des Konzepts; ihre Übergabe nennt der Wegweiser.
- die Phase Reflexe und MVP 0 des Produkts, wie sie der Umsetzungsplan führt. Er steht in der Architektur;
  dorthin führt der Wegweiser.
- dieses Repo.

Begonnen wird erst, wenn der Eigentümer die Sitzung startet.

## Beziehungen

- `.claude/settings.json` und `.claude/hooks/`: der Hook, der zu Beginn und nach jedem Schritt den
  Wegweiser nennt und seine Aufrufe lokal protokolliert.
- `.claude/reflexes.json`: Ort des Wegweisers, Text und Ereignisse des Hooks; das Plugin repo-reflex
  liest dieselbe Datei.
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
- **Was:** Die Sitzung bekommt den Link des Wegweisers, das Protokoll belegt es, und sie weiss
  ohne das frühere Gespräch, was zu tun ist: Probe bestanden, laufende Arbeit an der Fassung abgeschlossen,
  Phase Reflexe fertig gebaut, MVP 0 abgeschlossen.

## Ort von Ergebnis und Spur

Das Driftjournal und das Zeitjournal; die Orte nennt der Wegweiser.

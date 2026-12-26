# CLAUDE.md – orenta-skeleton

Ort und Fassung des Konzepts stehen in `.claude/concept.json`; zuerst den Einstieg lesen (E93).
Die Architektur des Produkts mit dem Umsetzungsplan: «Orenta: Zielarchitektur»
(https://claude.ai/artifact/SABVTmnkuH19WAo2VxPr9J).
Solange es `docs/uebergabe.md` gibt: diese Übergabe lesen und befolgen.

## Regeln für die Arbeit hier

- Code, Bezeichner, Commits auf Englisch (E19); Texte für den Eigentümer und Dokumentation auf
  Deutsch mit Schweizer Schreibweise (ss, nie ß; R32).
- Keine Geheimnisse, keine privaten Schlüssel, keine Laufzeitdaten im Repo (R1, R3, R16).
- Nie auf `main` pushen: eigener Branch, Pull Request, Merge nur durch den Eigentümer.
- `trust/` ändert nur der Eigentümer (CODEOWNERS, R45).
- Das Skelett enthält keine Fachlogik; Fachliches kommt als signiertes Paket aus der Datenbank (E16, E20).
- Der Maintainer hat festen Code, lädt nie Code aus der Datenbank, spricht nie mit der Datenbank (E25).
- Signiert wird nur vom Eigentümer mit `ssh-keygen -Y sign` vom Stick (E22, R0), Pakete eines Fachmoduls auch mit einem Fachschlüssel in dessen Geltungsbereich, über den Signierdienst auf dem Desktop (E57, E58); nie in CI.
- Images: Native Image statisch mit musl, `FROM scratch`, cosign keyless im Bau-Workflow (R13, E30).
- docker und ssh auf Mac und Flatcar macht der Betreiber, nicht Claude (E26).
- Im öffentlichen Repo stehen keine Werte einer Installation (R68): keine Mailadressen, Adressen, Hostnamen, Pfade des Hosts; CI prüft das (check-public.sh).

## Vor jeder Frage an den Eigentümer

1. Das Konzept auf das anwenden, was ansteht (Einstieg und Kern, siehe Projekt bzw. Ordnung für Agenten).
2. Quellen für Belege: Konfiguration und Labels der Container (`stack_file`), `containers`, `maintainer_status`,
   `maintainer_journal`, GitHub, das Buch, die Datenbank und die Repos (E72).
3. Für Fragen an den Eigentümer: R83.
4. Für Aufträge an Agenten: E73, R63.
5. Abläufe stehen in den Repos (z. B. orenta-infra `docs/ausrollen.md`) und werden Schritt für Schritt abgehakt.

# CLAUDE.md – orenta-skeleton

Wahrheit ist das Dokument «Orenta: Zielarchitektur» (https://claude.ai/artifact/SABVTmnkuH19WAo2VxPr9J),
v. a. Regeln R1–R70, Entscheide E1–E77, Korrekturen K1–K132, «Einrichten und Start», Umsetzungsplan.

## Regeln für die Arbeit hier

- Code, Bezeichner, Commits auf Englisch (E19); Texte für den Eigentümer und Dokumentation auf
  Deutsch mit Schweizer Schreibweise (ss, nie ß; R32).
- Keine Geheimnisse, keine privaten Schlüssel, keine Laufzeitdaten im Repo (R1, R3, R16).
- Nie auf `main` pushen: eigener Branch, Pull Request, Merge nur durch den Eigentümer.
- `trust/` ändert nur der Eigentümer (CODEOWNERS, R45).
- Das Skelett enthält keine Fachlogik; Fachliches kommt als signiertes Paket aus der Datenbank (E16, E20).
- Der Maintainer hat festen Code, lädt nie Code aus der Datenbank, spricht nie mit der Datenbank (E25).
- Signiert wird nur vom Eigentümer mit `ssh-keygen -Y sign` vom Stick (E22, R42), Pakete eines Fachmoduls auch mit einem Fachschlüssel in dessen Geltungsbereich, über den Signierdienst auf dem Desktop (E57, E58); nie in CI.
- Images: Native Image statisch mit musl, `FROM scratch`, cosign keyless im Bau-Workflow (R13, E30).
- docker und ssh auf Mac und Flatcar macht der Betreiber, nicht Claude (E26).
- Im öffentlichen Repo stehen keine Werte einer Installation (R68): keine Mailadressen, Adressen, Hostnamen, Pfade des Hosts; CI prüft das (check-public.sh).

## Vor jeder Frage an den Eigentümer

1. Die fünf Fragen (R46) für das, was ansteht, selbst beantworten: was, mit wem zugleich, wo, wann, wodurch bzw. womit.
2. Jede Antwort an der Quelle belegen, nicht aus dem Gedächtnis oder einer lokalen Kopie: Konfiguration und Labels
   der Container (`stack_file`), `containers`, `maintainer_status`, `maintainer_journal`, GitHub (frisch geholt),
   das Buch im Wortlaut und die Datenbank (bis MVP 1 halten die Repos die Quelle als Behelf, E72).
3. Fragen nur, was danach offen bleibt. In der Frage nennen, was geprüft wurde und wo.
4. Aufträge an Agenten enthalten die Regeln und Belege im Wortlaut, auf die sie sich stützen sollen (E73, R63).
5. Abläufe stehen in den Repos (z. B. orenta-infra `docs/ausrollen.md`) und werden Schritt für Schritt abgehakt.

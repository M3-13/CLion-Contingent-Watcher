# Changelog

## 0.3.0

Funktionsumfang der VS-Code-Erweiterung 0.3.0.

- btw-Fenster (`Strg+Alt+Umschalt+B`): eine Nebenfrage neben dem Chat, ohne den Agenten zu unterbrechen; Kontext aus
  Sitzung, Git-Änderungen und Editor
- Verlauf: Arbeit endet mit deinem eigenen Commit (auch auf main/master) oder einer abgeschlossenen Aufgabe; Tickets
  (PROJ-123, #45, AB#12) aus Commit-Nachricht oder Branch bündeln die Arbeit, optionaler Ticket-Link
  (`{id}`-Vorlage); Aufgaben manuell starten/abschließen (Menü *Tools › Copilot Contingent* oder Dashboard);
  bisherige Einträge bleiben erhalten
- Arbeitstage frei wählbar (z. B. Teilzeit Mo/Di/Do): Budget, Tempo, Prognose und Serie rechnen nur mit diesen Tagen;
  die bisherige Einstellung „Wochenenden mitzählen“ wird übernommen
- Einheitliche Benennung: Credits oder Requests je nach Abrechnung, sonst neutral „Kontingent“ (auch in den Tipps)
- Zuverlässiger Auto-Refresh (auch nach Standby und wenn die IDE im Hintergrund ist), Animation beim manuellen Refresh
- Genauere Prognose: Arbeitstage und Tagesgrenzen in lokaler Zeit, heute zählt als ganzer Budgettag, Tempo der letzten
  7 Tage; keine Warnungen „schneller als geplant“/„reicht nicht“ vor dem ersten vollen Budgettag; „leer am“ erst ab
  einem halben Budgettag Rückstand und nie auf einem freien Tag
- Monatsnamen im Rückblick unabhängig von der Zeitzone, Tempo-Warnung höchstens einmal pro lokalem Tag,
  Zahlenformat passend zur Sprache (z. B. „1.300“)

## 0.2.1

- Fix: Dashboard und btw-Fenster starteten in CLion 2026.3 nicht (`NoClassDefFoundError: JBCefApp`). Seit 2026.x ist
  der eingebettete Browser ein eigenes Plugin; das Plugin erklärt jetzt eine optionale Abhängigkeit darauf und zeigt
  eine Textansicht, falls das Plugin „Web Browser (JCEF)“ deaktiviert ist.

## 0.2.0

Erste Version für CLion (und alle anderen JetBrains-IDEs ab 2025.2). Sie hat den Funktionsumfang
der VS-Code-Erweiterung [Copilot Contingent Watcher 0.2.0](https://github.com/m3-13/vsc-contingent-watcher).

- Statusleiste: Rest, Verbrauch, Prozent oder Tagesbudget, mit Füllstands-Icon (Tachometer, Batterie, Ring, Balken),
  eigener Farbe und Warnhintergrund; Tooltip mit Balken, Tagesbudget, Tempo, Prognose und Spartipp
- Dashboard als Toolwindow mit 4 Tabs (Übersicht, Verlauf, Tipps, Einstellungen); dieselbe Oberfläche wie in
  VS Code, im eingebetteten Browser (JCEF) und mit den Farben des IDE-Themes
- btw-Fenster für Nebenfragen (`Strg+Alt+Umschalt+B`, Kontextmenü „btw: Auswahl erklären“): Kontext aus Editor,
  Auswahl und Problemen, optional einer lokalen Chat-Sitzung; Chat-Modell, einmal gewähltes Modell oder Gratis-Modell
- Warnungen bei Schwellenwerten, Tempo und drohendem Verfall; 24 Stunden stummschalten
- Verlauf: aktive Zeit und Verbrauch pro Git-Branch, Monatsrückblick, Verbrauch pro Modell (optional mit Token)
- AI-Credits oder Premium-Requests, Bedarf (geschätzt), Tagesbudget ohne Wochenenden und mit Reserve
- Anmeldung über das GitHub-Copilot-Plugin, ein GitHub-Konto der IDE oder einen Token; GHE.com und Enterprise Server
- Einstellungsseite unter *Settings › Tools › Copilot Contingent Watcher*, Erste-Schritte-Dialog, Log-Ansicht
- Deutsch und Englisch (folgt der IDE-Sprache oder fest einstellbar)

# Android: gekachelte Zeichen- und Darstellungsengine

## Umfang

Implementiert auf Basis von `6f412c76661d01510df46630d68db43681db5fef` (vorheriger Diagnose-PR). Ausgangspunkt auf main: `5fd70aad76c659dbd62490e72e2b738befc9ca10`.
Zielgerät laut Rückmeldung: Galaxy Tab S10 Ultra, aktuelle One UI. Bisheriger Gerätetest: bei 2× ab etwa Ebene 3 starker Einbruch, ohne 2× erst um Ebene 12. Eine direkte Hardwaremessung dieses Geräts war hier nicht verfügbar.

Die Dokumentauflösung bleibt erhalten. Hohe Qualität ist im Dialog für neue Leinwände wieder standardmäßig aktiviert. Bildimporte behalten ihre eigenen Pixelmaße.

## Umgesetzte Architektur

### Sparse Pixelspeicherung

`PixelTiles` verwaltet 256×256-Pixel-Kacheln. Vollständig leere Kacheln werden nicht gespeichert. Die übrigen Kacheln liegen als native Bitmap vor und werden nur bei Speicherknappheit verlustfrei gepackt (`TilePacker`, im Hintergrund). Kacheln, die nur noch der Verlauf braucht, verwaltet `ColdTiles`; die ältesten werden zuerst gepackt. Früher wurde jede geänderte Kachel sofort komprimiert und zum Anzeigen wieder entpackt.

`Layer.empty` legt keine dokumentgroße Bitmap an. Darstellung, Malen/Radieren, Pixelsicherung, Undo/Redo und Layer-Picking greifen auf Kacheln zu. Unveränderliche Kacheln werden zwischen Ebene, Sicherung und Speichermomentaufnahme geteilt.

Ältere Werkzeuge können weiterhin eine vollständige Bitmap anfordern. Nach abgeschlossenen Aktionen (auch nach dem Transformieren) wird sie wieder in Kacheln überführt. Masken-Stellvertreter behalten die Identität ihrer gemeinsam verwendeten Maskenbitmap.

### Begrenzte Darstellung und Zoomstufen

`TiledCompositor` berechnet je sichtbarer Kachel **ein** fertiges Bild aller Ebenen, annähernd in Bildschirmauflösung und auf mehreren Kernen (`BrushParallel`). Die GPU bekommt damit rund eine Bildschirmfüllung an Texturen, unabhängig von Ebenenzahl und Dokumentauflösung. Vorher waren es bis zu drei Stufen je Kachel in voller Auflösung; ab etwa drei Fotoebenen passte das nicht mehr in den Cache, und jedes Bild wurde komplett neu aufgebaut.

Unveränderte Kacheln werden wiederverwendet. Kacheln des laufenden Bildes werden nie verdrängt. Für die aktive Ebene sind die Anteile darunter und darüber zwischengespeichert. Miniaturen und Zeitraffer verwenden vorhandene Anzeigekacheln mit.

Fehlende Kacheln werden auf mehrere Bilder verteilt (5 ms je Bild); bis dahin steht die passende andere Zoomstufe. Der Anzeigecache verändert weder Dokumentpixel noch Exportauflösung.

### Laufender Strich

`GpuStroke` ist entfernt. Immer derselbe CPU-Pfad malt, und zwar nur die neu hinzugekommenen Tupfer. `BrushEngine` meldet dem Compositor über `LiveTiles.revision` je Kachel eine Änderungsnummer; nur Kacheln mit neuer Nummer werden neu zusammengesetzt.

Wischen bearbeitet die Ebene direkt; große Tupfer werden zeilenweise auf mehrere Kerne verteilt. Nasse und verbrannte Kanten großer Pinsel rechnen mit verkleinertem Alpha (`StrokeEffectsTest`: höchstens 3 von 255 Stufen Abweichung).

`BrushTextures` sperrt nur noch je Textur. Vorher wartete ein beginnender Strich, solange im Hintergrund Texturen für andere Pinselvorschauen entstanden (gemessen bis 320 ms).

Beim Transformieren (auch direkt nach dem Einfügen eines Bildes) zeigt der Bildschirm eine auf höchstens 6 Millionen Pixel verkleinerte Fassung. Übernommen wird immer das Original.

### Stift

- Ungebündelte Eingabe nur für den Stift; die Bewegungsvorhersage läuft einmal je Bild.
- Bei StreamLine bis 0,6 und kleinem Stabilisierungsfenster endet der sichtbare Strich an der Stiftspitze. Stärkere Glättung läuft weiterhin absichtlich nach.
- Die Activity fordert die höchste Bildwiederholrate bei gleicher Auflösung an.

### Kachelnähte

Die Kacheln wurden früher einzeln zugeschnitten und mit eigener Matrix gezeichnet. Sobald die Leinwand auch nur minimal gedreht war, rundete die GPU benachbarte Kanten verschieden, und die dunkle Arbeitsfläche schien als Linie durch. Jetzt werden alle Kacheln in Dokumentkoordinaten mit exakt gemeinsamen Eckpunkten, ohne eigenen Zuschnitt und ohne Kantenglättung gezeichnet; bei sichtbarem Hintergrund liegt außerdem eine deckende Fläche darunter.

Zusätzlich dreht sich die Leinwand beim Zoomen erst ab 5° Fingerdrehung mit und rastet unter 3° Abweichung auf 0/90/180/270° ein.

`TileSeamTest` prüft Zoomstufen, Versätze und Drehungen (auch 0,03°, 0,35°, −0,8° und 17°), auch während eines Strichs. Der Test zeichnet in Software; der GPU-Treiber des Tablets ist damit nicht geprüft.

### Ruhezustand

Ohne Änderung wird nichts neu gezeichnet. Laufende Auswahl- und Transformationsrahmen zeichnen etwa zwölfmal je Sekunde nur fertige Kacheln neu. Acht Sekunden nach der letzten Bedienung gibt die Activity die höchste Bildrate wieder frei. Ebenen-Miniaturen werden nur für geänderte Ebenen erneuert.

### Speicherbudget und Messung

`EngineMemory` begrenzt die verwalteten Arbeitsmengen: ein Achtel des Gerätespeichers unter 3,5 GB, sonst ein Fünftel (128 MiB bis 3 GiB, bei 12 GB rund 2,4 GiB). Davon entfallen höchstens die Hälfte auf ungepackte Kacheln, ein Sechstel (maximal 320 MiB) auf den Anzeigecache und ein Zwölftel auf ungepackten Verlauf.

Undo berücksichtigt Quellpixel, Masken, Caches und Pinselarbeit und bleibt höchstens bei 512 MiB. Unter Speicherdruck wird Verlauf gekürzt. Zusätzliche Ebenen werden anhand tatsächlicher Belegung statt einer vollen Bitmap pro leerer Ebene zugelassen. Zu große Importe/Zeichenarbeiten werden abgewiesen, statt die Dokumentauflösung still zu reduzieren. Android-Speicherwarnungen geben Caches frei und kürzen History.

Diese Grenzen betreffen vom Programm verwaltete Daten und konservative Schätzungen für GPU-Texturen/Kommandos. Sie sind keine harte Obergrenze für den gesamten Prozess oder die vom Grafiktreiber verwalteten GPU-Ressourcen. Temporäre Bitmaps älterer Werkzeuge sind weiterhin ein zu prüfender Bereich.

Testversionen zeigen auf Wunsch (Aktionen › Optionen › Engine-Messwerte anzeigen) Android-Framezeiten, Frames/s während des Zeichnens, p95, GPU-Dauer, Commit-Dauer sowie Java-/Native-Speicher und verwaltete Teilbudgets. Dieselben Angaben erscheinen unter dem Logcat-Tag `Farbwerk-Engine`.

## Projekte und Exporte

Das bestehende interne FWL-Format und das portable PNG-Projektformat bleiben lesbar und schreibbar. Interne Projekte werden kachelweise geladen; leere Ebenen benötigen beim Laden keine volle Bitmap. Speichermomentaufnahmen sind für die Pixel unveränderlich, sodass spätere Striche sie nicht verändern. PNG-Projektexporte materialisieren jeweils eine Ebene; PSD-Exporte geben die temporäre Ebenenansicht nach deren Kodierung wieder auf.

Komplexe Werkzeuge und besondere Mischmodi besitzen weiterhin kompatible CPU-/Bitmap-Fallbacks. Sie sind noch nicht sämtlich in vollständig sparse Algorithmen umgeschrieben. Keine Desktop-Dateien wurden bearbeitet; andere Plattformen und die dort mitgenutzten Quellen wurden auf Wunsch nicht gebaut oder geprüft.

## Automatisierte Validierung

Native Grafiktests mit Robolectric (Android API 34) prüfen:

- 50 leere Ebenen mit 6320×3950 Pixeln belegen 0 Ebenen-Pixelbytes; Metadaten und Ansichtspuffer kommen zusätzlich hinzu.
- Schreiben über Kachelgrenzen, Entfernen leerer Kacheln und unveränderliche Sicherungen.
- Bitgenaue vormultiplizierte Pixel nach Kompression sowie kompatible Bitmap-Bearbeitung.
- FWL-Kodierung und direktes sparse Laden.
- Transparente Undo/Redo-Zustände und gemeinsam verwendete Maskenbitmap.
- Gleichheit von gekachelter und direkter Zusammensetzung, darunter Multiply und sparse Schnittmasken.
- Wiederverwendung unveränderter zusammengesetzter Kacheln.
- Begrenzter dekodierter Cache.
- Anzeigepyramide ohne Reduktion der gespeicherten Auflösung.
- Gleichheit von Live-Anzeige und vollständigem Zusammensetzen während Malen und Wischen.
- Zeichenzeiten bei 4096 × 2560 (`StrokePerformanceTest`, Software-Rendering, keine Tablet-Werte).
- UI-Thread-Zeiten wie auf einem 2960×1848-Bildschirm mit 5920×3696-Leinwand, 3 bis 6 Fotoebenen und größtem Pinsel; dazu Bild einfügen, Ruhe und Verschieben ohne neu berechnete Kacheln (`TabletLoadTest`).
- Hauptansichten als PNG (`ScreensTest`, Ausgabe `app/build/screens`).
- Runde durch internes und portables Projektformat mit 50 Ebenen und detailScale 2.
- Gerätebudget und History-Budget sowie bestehende Auflösungstests.

Lokaler Build: JDK 21, Gradle 8.14.3. Build Tools 36.0.0 werden über ein externes Init-Skript verwendet, da lokal 35.0.0 fehlt. Die vorgesehene Projektversion bleibt unverändert. Die separate Test-APK verwendet VersionCode 19 / `1.0.0-engine-test3`, Paket `at.techgaisi.farbwerk.perftest`, denselben lokalen Testschlüssel wie die vorigen separaten Test-APKs und den Namen „Farbwerk Engine-Test 3“.

Der lokale Tablet-Emulator konnte wegen nicht verfügbarer VM-Beschleunigung in dieser Umgebung nicht starten. Native Unit-Grafiktests ersetzen keine Prüfung des GPU-Treibers auf dem Samsung-Tablet.

## Noch erforderliche Geräteabnahme

1. Test-App aktualisieren. Die normale Farbwerk-Installation bleibt separat.
2. Neue Bildschirm-Leinwand mit hoher Qualität anlegen; sichtbare Pixelmaße im Diagnosefeld prüfen.
3. Auf Ebene 1, 3, 12, 25 und 50 jeweils mehrere Sekunden mit demselben Schwamm und derselben sichtbaren Pinselbreite zeichnen. Ebenen teils leer lassen, teils bemalen; Fotos separat hinzufügen.
4. Diagnosefeld für jeden Stand festhalten: Frames/s, p95, Commit-Dauer, Java/Native-Speicher und Teilbudgets.
5. Dasselbe Projekt speichern, schließen, erneut öffnen; Strichbild, Ebenenreihenfolge, Transparenz, Undo/Redo, Masken und Zoomgrenzen prüfen.
6. Mindestens zehn Minuten weiterzeichnen und Temperatur/Energieverbrauch unter gleichen Geräteeinstellungen vergleichen. Es darf keine fortlaufende Verschlechterung oder wachsender Rückstau entstehen.

Eine bestimmte FPS-Zahl, 50 vollflächige Fotoebenen bei beliebiger Auflösung oder die Behebung von Überhitzung/Akkuverbrauch sind bisher nicht am Gerät nachgewiesen. Die Änderungen bleiben deshalb ein prüfbarer Entwurf.

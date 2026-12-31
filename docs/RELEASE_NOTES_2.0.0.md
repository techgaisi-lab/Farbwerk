# Farbwerk 2.0.0

Version 2.0 bringt eine neue Zeichen- und Darstellungsengine und eine überarbeitete Oberfläche.

## Neu

- **Neue Engine:** Ebenen liegen als Kacheln im Speicher, leere Bereiche kosten keinen Platz. Beim Malen wird nur neu berechnet, was der Strich verändert.
- **Viele Ebenen und große Pinsel:** Jede sichtbare Kachel wird auf mehreren Prozessorkernen zu einem fertigen Bild in Bildschirmauflösung zusammengesetzt. Der Aufwand für die Anzeige hängt kaum noch von der Zahl der Ebenen ab.
- **Eingefügte Bilder:** Verschieben und Skalieren zeigt eine verkleinerte Vorschau. Übernommen wird immer das Original.
- **Stift:** Der sichtbare Strich endet bei üblicher Glättung an der Stiftspitze. Beim Aufsetzen wartet er nicht mehr auf Pinseltexturen, die im Hintergrund entstehen.
- **Oberfläche:** Leisten, Regler, Pinselbibliothek, Pinsel-Studio, Ebenen, Farben, Aktionen und der Dialog für neue Leinwände haben neue Maße und Symbole.

## Behoben

- Dunkle Linien zwischen den Kacheln, wenn die Leinwand leicht gedreht war.
- Volle Neuberechnung der Anzeige in jedem Bild, sobald mehrere große Ebenen sichtbar waren.
- Dauerhaft hohe Bildrate ohne Eingabe. Acht Sekunden nach der letzten Bedienung darf das Gerät sie senken.

## Geändert

- Beim Zoomen dreht sich die Leinwand erst ab 5° Fingerdrehung mit. Unter 3° Abweichung rastet sie wieder gerade ein.
- Farbwerk nutzt auf Geräten mit viel Arbeitsspeicher mehr davon (bei 12 GB bis zu 2,4 GB).

## Bekannte Einschränkungen

- Die Geschwindigkeit wurde am PC mit simulierter Tablet-Auflösung gemessen. Messwerte vom Tablet fehlen noch.
- Nasse und verbrannte Pinselkanten erscheinen erst beim Absetzen.
- Maximale Leinwandgröße 8192 px pro Seite bzw. 25 Megapixel.
- Windows und Linux: kein Stiftdruck, kein MP4-Export.

## Installation

**Android** (ab Android 10): APK auf das Tablet laden und öffnen, Installation aus unbekannten Quellen erlauben. Oder per ADB:

```
adb install -r Farbwerk-2.0.0.apk
```

**Windows:** `Farbwerk-2.0.0.exe` oder `Farbwerk-2.0.0.msi` ausführen.

**Linux** (Debian/Ubuntu, x86-64): `sudo apt install ./farbwerk_2.0.0_amd64.deb`, danach im App-Menü unter Grafik oder per `/opt/farbwerk/bin/Farbwerk`.

Die APK ist debug-signiert.

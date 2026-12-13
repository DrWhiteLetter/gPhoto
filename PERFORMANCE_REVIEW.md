# Performance und Bedienbarkeit der Galerie

Stand 13. Dezember 2026 · Basis v0.1.23 mit den lokalen Wartungsänderungen

## 1. Hohe Priorität – doppelte Arbeit beim Wechsel der Ansicht

[MainActivity.kt](app/src/main/kotlin/com/gphoto/MainActivity.kt#L133) erstellt für die aktive Ansicht die Liste der Kacheln und Überschriften. [changeZoom](app/src/main/kotlin/com/gphoto/MainActivity.kt#L205) berechnet die Zielliste schon zuvor für die Positionierung. Beim Wechsel entsteht dieselbe Liste dann in Compose ein zweites Mal. [galleryEntries](app/src/main/kotlin/com/gphoto/Gallery.kt#L143) bestimmt für jedes datierte Bild in den Übersichten die lokale Zeit. Das passiert auf dem UI-Thread und betrifft auch Bilder weit außerhalb des Bildschirms. Zusätzlich werden nach jeder geladenen Seite die Sortierung und die Zuordnung der Bildschlüssel erneut über den gesamten geladenen Bestand berechnet.

**Empfehlung** Die einmal berechnete Zielliste für Positionierung und Darstellung gemeinsam verwenden. Bei großen Beständen die Berechnung im Hintergrund ausführen. Ergebnisse nur übernehmen, wenn Fotoliste, Filter, Zoom, Sprache und Zeitzone noch aktuell sind. Als Erstes mit schnellem Wechsel zwischen allen drei Ansichten während des Nachladens testen. Bildanker, Datumsgrenzen und die Position der undatierten Fotos müssen erhalten bleiben.

## 2. Hohe Priorität – Wartezeit trotz unvollständiger Vorschauen

[MainActivity.kt](app/src/main/kotlin/com/gphoto/MainActivity.kt#L185) wartet beim Wechsel bis zu 240 ms auf die Vorbereitung. Das ist eine Obergrenze des vorgesehenen Zeitfensters, keine feste Wartezeit. Das Zielfenster umfasst maximal 120 Bilder. [PreviewCache.kt](app/src/main/kotlin/com/gphoto/PreviewCache.kt#L108) hält höchstens 48 Bildidentitäten gesondert vor und lädt maximal 24 fehlende Vorschauen vorab. Das normale Cache-System kann weitere Treffer liefern.

Bei 390 dp Breite und 600 dp nutzbarer Höhe passen rechnerisch rund 12 × 19 Monatskacheln oder 13 × 21 Jahreskacheln auf den Bildschirm, vor Abzug der Jahresüberschriften. Besonders beim Wechsel aus „Alle“ kann die Vorbereitung deshalb gleichzeitig die Reaktion verzögern und sichtbare Lücken übrig lassen.

**Empfehlung** Den Vorlauf aus den tatsächlich sichtbaren Zielzeilen ableiten. Zuerst Anker und angrenzende Zeilen aus dem lokalen Speicher bedienen. Für die übrigen Bilder begrenzt im Hintergrund weiterladen. Vor einer Änderung die Zeit bis zur ersten sichtbaren Reaktion und bis zur vollständigen Belegung separat messen. Zusätzlich Speicherbedarf und Zahl der abgebrochenen Downloads beobachten.

## 3. Mittlere Priorität – Cache-Arbeit verzögert fertige Bilder

[PreviewCache.kt](app/src/main/kotlin/com/gphoto/PreviewCache.kt#L334) komprimiert und speichert gegebenenfalls zusätzliche Varianten, bevor das fertige Bitmap zurückgegeben wird. [GalleryDiskCache.kt](app/src/main/kotlin/com/gphoto/GalleryDiskCache.kt#L39) synchronisiert Lese- und Schreibzugriffe pro Konto. Der erste Schreibzugriff baut einen Index auf und sortiert die vorhandenen Dateien nach Änderungsdatum. Währenddessen warten auch Leser. Das ist ein möglicher Engpass bei gefülltem Cache. Seine Dauer wurde nicht separat gemessen.

**Empfehlung** Die Zeit von der Dekodierung bis zur Anzeige messen. Bei relevantem Anteil das Bitmap zuerst bereitstellen und die Speicherung mit begrenzter Warteschlange nachholen. Abmeldung und Löschen müssen noch ausstehende Schreibvorgänge zuverlässig entwerten.

## 4. Mittlere Priorität – vorübergehende Fehler hinterlassen leere Kacheln

[Preview](app/src/main/kotlin/com/gphoto/MainActivity.kt#L669) setzt bei Ladefehlern den Zustand auf „geladen“. Fehlt eine Ersatzvorschau, zeigen kleine Kacheln keinen Hinweis. Solange die Kachel mit denselben Schlüsseln erhalten bleibt, verhindert der Zustand einen neuen Versuch. Das kann wie ein dauerhaft langsamer Ladevorgang wirken.

**Empfehlung** Mit einer kurz unterbrochenen Verbindung testen, ohne zu scrollen. Nur bei vorübergehenden Fehlern und weiterhin sichtbaren Bildern begrenzt erneut anfragen. Berechtigungsfehler und fehlende Medien getrennt behandeln.

## Messung im Android-Emulator

Android-Debug-Build, synthetische Metadaten mit sechs Stunden Abstand und durchmischter Reihenfolge innerhalb jeder 30er-Seite. Pro Funktion vier Aufwärmdurchläufe und 15 Messungen. Die Tabelle zeigt den Median in Millisekunden. Die Ansichtslisten wurden mit bereits sortierten Daten, deutscher Sprache und der Zeitzone Europe/Berlin erzeugt.

| Geladene Fotos | Sortierung | Monate | Jahre | Alle |
| ---: | ---: | ---: | ---: | ---: |
| 300 | 3,42 | 4,04 | 0,62 | 0,17 |
| 3.000 | 0,62 | 2,40 | 2,13 | 0,94 |
| 10.000 | 2,01 | 7,49 | 7,48 | 3,41 |

Die erste Serie mit 300 Fotos zeigt höhere Zeiten für Sortierung und Monate als die folgende Serie. Laufzeitoptimierungen während des Tests können diesen Vergleich verzerren. Die Messung erfasst weder das Zeichnen der Kacheln noch Bilddekodierung oder Netzwerk. Zwei Listenberechnungen für 10.000 Fotos ergeben rechnerisch rund 15 ms. Bei 60 Hz stehen pro Bild insgesamt 16,7 ms zur Verfügung. Ob beide Berechnungen in dasselbe Bild fallen, wurde nicht gemessen.

## Grenzen

Die Empfehlungen sind Prüfergebnisse. Die Galerie, ihre Gesten, Sortierung und das Layout wurden dafür nicht geändert. Ein Test mit echten iCloud-Daten und großen Beständen auf einem physischen Android-Gerät steht aus.

## Nachtest mit 0.1.24

Die Empfehlungen 1 und 2 sind für den Ansichtswechsel umgesetzt. Die Sortierung beim Nachladen von Seiten bleibt unverändert. Die Punkte 3 und 4 sind offen.

Direkter Vergleich im selben Emulatorlauf mit 10.000 simulierten Fotos, vier Aufwärmdurchläufen und 15 Messungen pro Variante. Für die alte Variante wurde die Liste zweimal erzeugt. Für die neue Variante wurde pro Durchlauf eine neue GalleryProjection angelegt und dieselbe Ansicht zweimal abgerufen.

| Zielansicht | Zwei Berechnungen, Median | Gemeinsame Liste, Median |
| --- | ---: | ---: |
| Monate | 19,69 ms | 10,17 ms |
| Jahre | 18,69 ms | 9,30 ms |
| Alle | 7,56 ms | 3,36 ms |

Die Werte betreffen ausschließlich die Listenberechnung. Die vollständige Wechselzeit und das Nachladen über iCloud wurden hier nicht gemessen. Die Android-Tests prüfen zusätzlich den Bildanker, das Vorladen über die frühere Grenze von 120 Fotos hinaus und die lokale Wiederverwendung ohne Netzwerkabruf.

## Nachtest mit 0.1.25

Für die Punkte 3 und 4 wurden die Speicherung der Vorschauen in den Hintergrund verlegt und begrenzte Wiederholungen für sichtbare Kacheln ergänzt. Die Warteschlange erlaubt zwölf Aufträge einschließlich des aktiven Schreibvorgangs. Bei voller Warteschlange warten weitere Aufträge auf einen Platz. Ein Prozessabbruch kann dazu führen, dass die zuletzt angezeigten Vorschauen beim nächsten Start noch einmal geladen werden müssen.

Der Vergleich verwendet ein lokales Demo-JPEG, eindeutige Foto-IDs und einen anfangs leeren Speicher pro Foto. Der Emulator führte den bisherigen synchronen und den neuen asynchronen Ladepfad abwechselnd im selben Prozess aus. Pro Größe und Verfahren wurden 20 Aufwärmdurchläufe verworfen und 80 Durchläufe ausgewertet. Gemessen wurde die Zeit bis zur Rückgabe des dekodierten Bildes. Anschließend wurde jeweils das Ende der Schreibvorgänge abgewartet und die gespeicherte Variante geprüft.

| Vorschau | Median vorher | Median danach | 95. Perzentil vorher | 95. Perzentil danach |
| --- | ---: | ---: | ---: | ---: |
| 96 px | 3,59 ms | 2,61 ms | 6,11 ms | 4,30 ms |
| 192 px | 2,84 ms | 1,90 ms | 4,45 ms | 4,10 ms |

Die Messung betrifft einzelne Vorschauen ohne Netzwerklatenz, Warteschlangenstau oder anschließende Darstellung durch Compose. Daraus lässt sich keine prozentuale Beschleunigung der gesamten Galerie ableiten.

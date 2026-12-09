# gPhoto – Aufgaben und Prüfstand

Stand 9. Dezember 2026.

- [x] Schwesterprojekt und Fotos-Dienst sichten, Eigenständigkeit und Abnahme planen.
- [x] Kotlin-/Compose-App als `com.gphoto` bauen. Eigene lokale Debug-Signatur und eigener Keystore-geschützter Sitzungsspeicher.
- [x] Die zweisprachige Demo erzeugt 18 Bilder auf dem Gerät. Raster mit zwei Seiten, Detailvorschau und Export über Androids Ordnerauswahl sind abgenommen.
- [x] Apple-Anmeldung, Geräte- und SMS-Code, abgelehnter Code, Wiederaufnahme und Abmeldung mit MockWebServer prüfen.
- [x] Private Mediathek mit mehreren Seiten, wiederholten Asset-IDs, separaten Renditionen, Video-Kennzeichnung, verweigertem Zugriff, ADP-Freigabe und abgelaufener Sitzung per HTTP-Mock prüfen.
- [x] Streaming-Abbruch und Verbindungsabbruch räumen die temporäre Datei auf. Ein fehlgeschlagener Schreibvorgang beim Zielanbieter entfernt im Test das begonnene Dokument.
- [x] Debug-APK bauen, Signatur und 16-KB-ZIP-Ausrichtung verifizieren. Anleitung und Einschränkungen dokumentieren.
- [x] Android-Keystore mit synthetischer Sitzung prüfen. Verschlüsselung, Wiederlesen, manipulierten Ciphertext, getrennte Slots und Schlüsselentzug bei Abmeldung abdecken.
- [x] Demo auf Android automatisiert prüfen. Zwei Seiten, unterschiedliche JPEG-Renditionen und bytegenauen Export mit leerer Staging-Ablage abdecken.
- [ ] Pixel 10a per ADB anschließen und die Demo abnehmen.
- [ ] Apple-Live-Abnahme mit separat freigegebenen Testkonten und synthetischen Fotos durchführen.

## Korrektur in 0.1.1

Der Fotos-Client wertet den expliziten Status für den Webzugriff getrennt von der Gerätefreigabe aus. Ein aktivierter Webzugriff ohne ADP-Anforderung lässt die Fotos-Abfrage auch bei einem PCS-Hinweis in der Dienstbeschreibung zu. Drei zusätzliche HTTP-Mocks prüfen diesen Fall, ausdrücklich deaktivierten Webzugriff und eine fehlende Gerätebenachrichtigung.

Der Nutzer meldete nach dem Update, dass der Zugriff funktioniert. Details zu Kontotyp, Neustart, Umfang der Mediathek und Export liegen für die formale Abnahme noch offen.

## Lokale Prüfnachweise

- `./gradlew :client:test :app:lintDebug :app:assembleDebug` erfolgreich. Zehn HTTP- und Exporttests sowie drei SRP-Tests bestanden. Lint meldete keine Fehler.
- Frischer ARM64-Emulator `gPhotoQA` mit Android 36 und 16-KB-Seitengröße. Demo auf Englisch und Deutsch geöffnet, zweite Seite geladen, Detailbild geprüft und `gPhoto-10.jpg` in einen eigenen Ordner unter Dokumente exportiert. Beide JPEGs waren bytegleich, hatten 1.800 × 1.440 Pixel und hinterließen keine temporäre Datei.
- `apksigner verify` und `zipalign -c -P 16 4` für die lokal installierbare APK erfolgreich. Paketdatei unter `app/build/outputs/apk/debug/app-debug.apk`.
- Vier Instrumentierungstests auf dem separaten Android-36-ARM64-Emulator `gPhotoAcceptance` mit 16-KB-Seitengröße bestanden. Die Tests verwendeten getrennte Slots mit synthetischen Sitzungsdaten. Bei deaktiviertem WLAN und Mobilfunk bestand auch der Demo-Ablauf mit Android-Ordnerauswahl und bytegleichem JPEG-Export.

## Vorschau-Cache in 0.1.3

Drei weitere Android-Tests prüfen die Wiederverwendung je Vorschaugröße, die Verdrängung bei erreichtem Speicherlimit und das Verwerfen einer laufenden Anfrage beim Leeren des Caches. Im Emulator blieb das Raster nach dem Öffnen und Schließen der Detailansicht an derselben Scrollposition. Anschließend ließ sich zum ersten Bild zurückscrollen.

## Bildansicht in 0.1.4

Die Bildansicht zeigt die Vorschau mit Filmstreifen und öffnet die Fotoinfo per Aufwärtswisch oder Schaltfläche. Der HTTP-Mock bestätigt Aufnahmedatum, Originalauflösung und Dateigröße. Im Android-Emulator wurden der Aufwärtswisch, der Bildwechsel per Seitwärtswisch und Filmstreifen und der Export des gewählten Testbildes geprüft.

## Mediathek und Farbschemata in 0.1.5

Die Mediathek zeigt geladene Objekte und ein kompaktes Raster. Im Menü lassen sich größere Miniaturen wählen. Im Android-Emulator wurden das Nachladen von 9 auf 18 Objekte und der Wechsel zwischen fünf und drei Spalten geprüft. Raster, Bildansicht und Fotoinfo folgen dem Systemdesign.

## Symbolleiste und Papierkorb in 0.1.6

Fotoinfo, Originalexport und Papierkorb sind per Symbol erreichbar. Im Demo-Ablauf blieben Foto und Objektzahl nach Abbruch unverändert. Nach Bestätigung sank die Zahl von neun auf acht und die zweite Seite ließ sich vollständig nachladen. Der Export über das Download-Symbol speicherte das ausgewählte JPEG. Drei HTTP-Mocks prüfen die bedingte Aktualisierung, fehlende oder veraltete Revisionen, die Bestätigung des richtigen Assets und den Verzicht auf automatische Wiederholung bei Verbindungsabbruch. Die Live-Prüfung des Verschiebens und der Wiederherstellung setzt ein dafür freigegebenes synthetisches Testobjekt voraus.

## Vorschaubilder und Video in 0.1.7

gPhoto behält komprimierte Vorschaudaten auch dann im Arbeitsspeicher, wenn das dekodierte Bitmap verdrängt wurde. Ein HTTP-Mock bestätigt, dass ein abgelaufener Medienlink über die exakten IDs von Asset und Master erneuert und anschließend wiederverwendet wird. Die Videovorschau verwendet ein Standbild, sofern verfügbar, und kann ein Bild aus einer kleinen Videorendition erzeugen. Android-Instrumentierung prüft den Cache und die Bildextraktion am synthetischen H.264-Clip. Videorenditionen, Größenlimit und Link-Erneuerung sind mit HTTP-Mocks geprüft. Im Emulator wurden das Video-Standbild, Wiedergabe, Pause und das Aufräumen der temporären Datei beim Schließen bestätigt.

## Mehrfachauswahl und Zoom in 0.1.8

Langes Drücken startet die Auswahl. Der Android-Teiledialog erhält die Originale über temporäre Lese-URIs. Die Instrumentierung vergleicht die bereitgestellten Bytes und prüft, dass ein fehlgeschlagener Stapel aufgeräumt wird. Im Demo-Ablauf blieben beide ausgewählten Objekte nach Abbruch im Raster. Nach Bestätigung verschwanden beide. Bei einem Fehler im iCloud-Stapel bleiben die verbleibenden Objekte ausgewählt. Ein Android-Test vergrößert ein Demofoto mit zwei simulierten Berührungen und führt es auf die Ausgangsgröße zurück.

## Automatisches Nachladen beim Einstieg in 0.1.9

Wenn die geladenen Fotos vollständig in den sichtbaren Bereich passen, lädt gPhoto beim Öffnen der Mediathek eine weitere Seite. Das Nachladen pausiert, sobald das Raster über den sichtbaren Bereich hinausreicht oder eine Seite keine neuen Objekte liefert. Auf dem Testemulator lud die Demo bei voller Höhe alle 19 Objekte direkt. Im verkleinerten Fenster blieb sie bei 18 Objekten, weil der Ausschnitt bereits gefüllt war.

## Stabilitätsprüfung in 0.1.10

- Abrufe, Dienstfreigaben und Papierkorbzugriffe laufen außerhalb des UI-Threads. Bei gültigem Medienlink kann der CDN-Transfer parallel zu einem laufenden Seitenabruf starten. Ein fehlgeschlagener Link-Refresh kann die Foto-Freigabe oder Sitzung zurücksetzen.
- Miniaturen und Detailbilder haben getrennte, heapabhängige Cache-Budgets. Gleichzeitige Vorschauanforderungen teilen sich einen Abruf. Beim Verschieben in den Papierkorb wird nur der zugehörige Cache-Eintrag entfernt. Video-Standbilder entstehen aus einer temporären Datei und werden direkt als Bitmap verwendet.
- Im separaten Emulator behielt der pausierte Demo-Clip seine temporäre Datei bei Fotoinfo und Hintergrundwechsel. Beim Verlassen der Bildansicht wurde sie entfernt. Beim Wechsel ins Querformat blieb der Clip pausiert. 21 JVM-Tests und 14 Android-Instrumentierungstests bestanden.
- Mehrfach-Teilen bereitet bis zu zwei Originale gleichzeitig vor. Der Export bewahrt bei fehlgeschlagener Bereinigung den ursprünglichen Fehler. Ist ein Export nach einem Prozessneustart nicht mehr verfügbar, zeigt die App beim Zurückkehren aus der Ordnerauswahl einen lokalisierten Hinweis.
- Für dauerhafte Vorschauen bleibt die Trennung nach Konto und der Umgang mit abgelaufenen Freigaben offen. Die weitergehende Compose- und Paginierungsoptimierung bleibt eine Aufgabe für Messungen an einer großen Testmediathek. Gleichzeitige Apple-Metadatenaufrufe und Änderungen am Sitzungskontext bleiben durch dieselbe Sperre geschützt. Der R8-Release-Build steht noch aus.

## JPEG-Upload in 0.1.11

- [x] Einzelne und mehrere Bilder aus der Android-Teileauswahl empfangen und Upload in die persönliche Mediathek bestätigen lassen.
- [x] Dienstfreigabe, Reservierung, Übertragung ohne Sitzungscookies, Registrierung, Duplikat und unklare Bestätigung mit HTTP-Mocks abdecken.
- [x] In der Android-Instrumentierung unveränderte JPEG-Bytes, abgewiesene PNG-Daten und Bereinigung bei Fehlern prüfen. 24 JVM-Tests und 16 Android-Tests bestanden. Im Emulator erschien gPhoto beim Teilen eines synthetischen JPEGs aus Google Fotos und öffnete die Importbestätigung.
- [ ] Live mit einem separat freigegebenen Apple-Testkonto und synthetischen JPEGs prüfen. Dabei den Upload aus Google Fotos, das Erscheinen der Bilder in der persönlichen Mediathek und den Duplikatfall bestätigen.

## Zurückscrollen in großen Mediatheken in 0.1.12

Miniaturen und Video-Standbilder bleiben für die laufende Mediathek im privaten App-Cache, auch wenn der Arbeitsspeicher dafür voll ist. Beim Abmelden oder Aktualisieren verwirft gPhoto den Dateiindex und räumt die Miniaturen auf. Ein Android-Test lädt 400 synthetische Einträge und liest sie anschließend in umgekehrter Reihenfolge ohne weitere Quellabrufe. Weitere Tests prüfen Verdrängung bei erreichtem Dateibudget, beschädigte Dateien und gezieltes Entfernen. Alle 18 Android-Instrumentierungstests bestanden.

## Noch ausstehende Abnahme

| Prüfung | Voraussetzung | Abnahmekriterien |
|---|---|---|
| Pixel 10a | Das Gerät ist per ADB verbunden und autorisiert. | Debug-APK installieren, Demo starten, zweite Seite öffnen und ein JPEG über die Android-Ordnerauswahl exportieren. |
| Standardkonto | Separat für gPhoto freigegebenes Apple-Testkonto mit ausschließlich synthetischen Fotos und genug Einträgen für zwei Seiten. | Geräte- und SMS-Code, Wiederaufnahme nach Prozessneustart und Abmeldung prüfen. Beide Fotoseiten, Vorschau und Originalexport mit Prüfsumme bestätigen. |
| Erweiterter Datenschutz | Separat für gPhoto freigegebenes Testkonto mit erweitertem Datenschutz und vertrauenswürdigem Apple-Gerät. | Verweigerten und genehmigten Webzugriff getrennt prüfen. Nach Apple-Bestätigung die Mediathek öffnen und ein synthetisches Original exportieren. |

ADB zeigte nur Emulatoren. Ein separates Apple-Testkonto steht aktuell nicht zur Verfügung.

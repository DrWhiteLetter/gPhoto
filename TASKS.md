# gPhoto – Aufgaben und Prüfstand

Stand 8. Dezember 2026.

- [x] Schwesterprojekt und Fotos-Dienst sichten, Eigenständigkeit und Abnahme planen.
- [x] Kotlin-/Compose-App als `com.gphoto` bauen. Eigene lokale Debug-Signatur und eigener Keystore-geschützter Sitzungsspeicher.
- [x] Die zweisprachige Demo erzeugt 18 Bilder auf dem Gerät. Raster mit zwei Seiten, Detailvorschau und Export über Androids Ordnerauswahl sind abgenommen.
- [x] Apple-Anmeldung, Geräte- und SMS-Code, abgelehnter Code, Wiederaufnahme und Abmeldung mit MockWebServer prüfen.
- [x] Private Mediathek mit mehreren Seiten, wiederholten Asset-IDs, separaten Renditionen, Video-Kennzeichnung, verweigertem Zugriff, ADP-Freigabe und abgelaufener Sitzung per HTTP-Mock prüfen.
- [x] Streaming-Abbruch und Verbindungsabbruch räumen die temporäre Datei auf. Ein fehlgeschlagener Schreibvorgang beim Zielanbieter entfernt im Test das begonnene Dokument.
- [x] Debug-APK bauen, Signatur und 16-KB-ZIP-Ausrichtung verifizieren. Anleitung und Einschränkungen dokumentieren.
- [ ] Demo auf physischem Pixel 10a abnehmen. ADB zeigte bei der Abnahme ausschließlich den Emulator.
- [ ] Apple-Live-Abnahme mit separat freigegebenen Testkonten und synthetischen Fotos. Geräte- und SMS-Code, App-Neustart, Abmeldung, Standard- und ADP-Konto, verweigerte und erteilte Freigabe, mehrere Seiten und Bytevergleich des Originals bestätigen.

## Korrektur in 0.1.1

Der Fotos-Client wertet den expliziten Status für den Webzugriff getrennt von der Gerätefreigabe aus. Ein aktivierter Webzugriff ohne ADP-Anforderung lässt die Fotos-Abfrage auch bei einem PCS-Hinweis in der Dienstbeschreibung zu. Drei zusätzliche HTTP-Mocks prüfen diesen Fall, ausdrücklich deaktivierten Webzugriff und eine fehlende Gerätebenachrichtigung.

## Lokale Prüfnachweise

- `./gradlew :client:test :app:lintDebug :app:assembleDebug` erfolgreich. Zehn HTTP- und Exporttests sowie drei SRP-Tests bestanden. Lint meldete keine Fehler.
- Frischer ARM64-Emulator `gPhotoQA` mit Android 36 und 16-KB-Seitengröße. Demo auf Englisch und Deutsch geöffnet, zweite Seite geladen, Detailbild geprüft und `gPhoto-10.jpg` in einen eigenen Ordner unter Dokumente exportiert. Beide JPEGs waren bytegleich, hatten 1.800 × 1.440 Pixel und hinterließen keine temporäre Datei.
- `apksigner verify` und `zipalign -c -P 16 4` für die lokal installierbare APK erfolgreich. Paketdatei unter `app/build/outputs/apk/debug/app-debug.apk`.

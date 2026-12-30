# gPhoto

gPhoto ist eine eigenständige Android-App für iCloud-Fotos und eine lokale Demo. Im Raster lassen sich Fotos seitenweise öffnen und ihre Originale in einen gewählten Android-Ordner speichern. Videos zeigen ein Vorschaubild, sofern eine passende Rendition vorliegt, und lassen sich in der Bildansicht abspielen. Die App verwendet Kotlin, Jetpack Compose und die Android-Sprachauswahl für Deutsch und Englisch.

## Bauen und starten

Vorausgesetzt sind JDK 17 und ein Android SDK mit Plattform 36 und Build Tools 35.0.0 oder neuer. Setze `JAVA_HOME` auf das JDK und `ANDROID_HOME` auf das SDK. Alternativ kann `local.properties` einen lokalen `sdk.dir` enthalten.

```sh
./gradlew :client:test :app:lintDebug :app:assembleDebug
adb install -r app/build/outputs/apk/debug/app-debug.apk
adb shell am start -n com.gphoto/.MainActivity
```

Der erste Build erzeugt einen lokalen Debug-Schlüssel in `.local/`. Die App-ID lautet `com.gphoto`. APK und Schlüssel liegen in von Git ignorierten Verzeichnissen.

Wähle **Demo öffnen**, tippe im Raster auf ein Foto und dann auf das **Download-Symbol**, um das Original zu speichern. Wähle im Android-Dateidialog einen Ordner, etwa einen Unterordner in **Dokumente**.

**Alle**, **Monate** und **Jahre** zeigen ältere Aufnahmen oben und neuere unten. Die Mediathek öffnet bei den neuesten Aufnahmen und lädt beim Hochscrollen automatisch ältere Fotos nach. Beim Wechsel der Ansicht bleibt der sichtbare Zeitraum erhalten. **Jahre** zeigt ein dichtes Fotoraster und fügt Jahresüberschriften für vorhandene Aufnahmen ein. Tippe auf eine Jahresüberschrift, um direkt an dieser Stelle zur Monatsansicht zu wechseln. Über das Kalendersymbol kannst du auch direkt zu einem bestimmten Monat springen. gPhoto speichert Apples Zeitindex vorübergehend für die iCloud-Sitzung und prüft die errechnete Position anhand der aktuellen Aufnahmen. Bei fehlendem oder veraltetem Zeitindex sucht die App über den nach Datum sortierten iCloud-Index und bei Bedarf seitenweise weiter.

Im Menü der Mediathek kannst du größere Miniaturen wählen, das **Original-Seitenverhältnis** für das Raster einschalten und erkannte Bildschirmfotos ausblenden. Die Darstellungsoptionen werden auf dem Gerät gespeichert. Übersicht, Bildansicht und Fotoinfo folgen dem hellen oder dunklen Systemdesign.

Über die Lupe suchst du nach Dateiname oder Aufnahmedatum, etwa `2025-12` oder `Dezember 2025`. Die Suche lädt bei Bedarf weitere Seiten der persönlichen Mediathek. Mit **Fotos**, **Videos** und **Bildschirmfotos** lässt sich die Suche eingrenzen. Die Bildansicht blättert innerhalb der Treffer.

Über das Papierkorb-Symbol verschiebst du das ausgewählte Objekt nach Bestätigung nach „Zuletzt gelöscht“. In der Demo wird das Objekt für die laufende Demo-Sitzung aus dem Raster entfernt. Bei Bedarf kannst du sie direkt in iCloud-Fotos wiederherstellen. [Apple zum Wiederherstellen von Fotos](https://support.apple.com/de-de/guide/icloud/-mm08b49040b5/icloud)

Halte ein Objekt im Raster länger gedrückt, um die Mehrfachauswahl zu starten. Wähle weitere Objekte durch Antippen. Über **Teilen** übergibst du die Originale an die Android-Teileauswahl. **Papierkorb** verschiebt die Auswahl nach Bestätigung. Beim Teilen gelten höchstens 100 Objekte und 256 MiB pro Auswahl. [Android-Teileauswahl](https://developer.android.com/develop/ui/compose/sharing/send)

Ziehe in der Mediathek zwei Finger auseinander oder zusammen. Das Raster folgt der Bewegung und blendet beim Loslassen zur nächsten Rasterstufe über. Eine kurze Geste fährt weich zur bisherigen Größe zurück.

Ziehe zwei Finger auf einem geöffneten Foto auseinander oder zusammen, um es zu vergrößern oder zu verkleinern. Ein vergrößertes Foto lässt sich mit einem Finger verschieben.

In der Bildansicht wechselst du per horizontalem Wisch oder Filmstreifen zum nächsten Foto. Wische auf dem Bild nach oben oder tippe auf das **Info-Symbol**, um die verfügbaren Metadaten zu sehen. Ziehe ein Foto in Ausgangsgröße nach unten, um es zu schließen. Es wird beim Loslassen bis zu seiner Kachel in der Mediathek verkleinert.

gPhoto speichert Miniaturen und die Liste aller bereits geladenen Aufnahmen im privaten App-Cache. Beim erneuten Start prüft die App den Fotozugriff bei Apple, zeigt Liste und Miniaturen lokal und gleicht das neueste Ende ab. Ältere gespeicherte Fotos bestätigt sie dort, wo gerade gescrollt wird. Die Liste enthält keine Medienlinks. Das Raster wählt eine Vorschaugröße passend zur Kachel und zeigt eine kleinere gespeicherte Größe, bis die passende geladen ist. Die zuletzt sichtbar gewordenen Bilder haben Vorrang. Sobald Kapazität frei ist, lädt die App abhängig von der Rasterbreite bis zu 36 Fotos in Scrollrichtung vor. Der Dateicache ist pro Mediathek auf 1 GiB (bei wenig freiem Speicher weniger) und 40.000 Miniaturen begrenzt. Die Vorschauen der neuesten 300 Fotos werden dabei nicht verdrängt. Beim Abmelden werden Liste und iCloud-Vorschauen gelöscht. Läuft die Sitzung ab, bleiben sie gesperrt auf dem Gerät und werden nach einer Anmeldung mit demselben Konto weiterverwendet. Eine neue Revision lädt die Vorschau des geänderten Fotos erneut. Abgelaufene iCloud-Medienlinks erneuert die App für das jeweilige Objekt.

Die Videowiedergabe lädt eine verfügbare Rendition bis 160 MiB vorübergehend in den privaten App-Speicher. Android muss den Codec unterstützen. Die Wiedergabe pausiert in der Fotoinfo und im Hintergrund. Beim Verlassen des Videos wird die temporäre Datei aufgeräumt. Die Demo enthält einen synthetischen H.264-Clip.

## Fotos aus Google Fotos hinzufügen

Wähle in Google Fotos bis zu 20 JPEGs und tippe auf **Teilen → gPhoto → Hochladen**. Falls nötig, melde dich zuerst mit deinem Apple Account an. gPhoto lädt erst nach deiner Bestätigung in die persönliche iCloud-Mediathek. Pro Bild sind bis zu 50 MiB möglich. Die JPEG-Dateien werden so übertragen, wie Android sie an gPhoto übergibt. Nach dem Upload kann es einen Moment dauern, bis Apple die Fotos in der Mediathek anzeigt.

## Android-Tests

Mit einem verbundenen Emulator oder Android-Gerät führt `./gradlew :app:connectedDebugAndroidTest` die Tests für Android Keystore, Demo-Renditionen und den bytegenauen Export aus. Die Tests verwenden ausschließlich lokale Testdaten.

## Stand des Apple-Zugriffs

Apple-Anmeldung mit SRP und 2FA, Wiederaufnahme der verschlüsselten Sitzung, Fotos-Dienstfreigabe und lesender Zugriff sind mit lokalen HTTP-Mocks geprüft. Der undokumentierte Apple-Fotos-Webdienst bleibt bis zur Live-Abnahme experimentell. Das Verschieben nach „Zuletzt gelöscht“ und der JPEG-Upload sind mit HTTP-Mocks geprüft. Der JPEG-Upload verwendet den undokumentierten Dienst `photosupload`. [PyiCloud-Fotos-Dokumentation](https://pyicloud.readthedocs.io/en/latest/services/photos/) Bei erweitertem Datenschutz kann Apple eine Bestätigung auf einem vertrauenswürdigen Gerät für den vorübergehenden Zugriff verlangen. Die Abmeldung löscht die lokale Sitzung. [Apple zum iCloud-Webzugriff](https://support.apple.com/de-de/102630)

[Umsetzungsplan und Quellen](IMPLEMENTATION_PLAN.md) · [Prüfstatus](TASKS.md) · [Lizenzhinweise](licenses/)

# Umsetzungsplan für gPhoto

## Architektur und Reihenfolge

1. Eigenständiges Android-Projekt (Kotlin, Compose, Material 3, SDK 36) mit eigener App-ID und Gradle-Wrapper einrichten.
2. Android-freie Schnittstellen für Apple-Sitzung und Fotos definieren. SRP, 2FA, Cookies und Wiederaufnahme aus gCloud portieren. Sitzungen unter einem eigenen Keystore-Alias im app-privaten Speicher ablegen.
3. Demo und HTTP-Adapter hinter dieselbe Fotoschnittstelle setzen. Die private Mediathek seitenweise abfragen, in der UI über stabile Asset-IDs zusammenführen und Miniatur, Detail und Original getrennt laden.
4. Compose-Raster, Detail, zweisprachige Anmeldung und Feedback anbinden. Original per Android-Dateidialog exportieren. Übertragung zunächst in einer privaten temporären Datei abschließen und bei Fehler oder Abbruch aufräumen.
5. HTTP-Verträge lokal prüfen und den Debug-Build mit synthetischen Bildern im Emulator und auf dem erreichbaren Pixel 10a abnehmen.

## Quellen und Annahmen

- PhotoKit ist Apples Framework für Apple-Plattformen. CloudKit JS arbeitet mit den Containern der jeweiligen App. Der Prototyp folgt dem von PyiCloud beschriebenen privaten Fotos-Webdienst. [PhotoKit](https://developer.apple.com/documentation/photos) · [CloudKit JS](https://developer.apple.com/documentation/cloudkitjs) · [PyiCloud Photos](https://pyicloud.readthedocs.io/en/latest/services/photos/)
- Der PyiCloud-Quellstand `09c5e479` ermittelt `ckdatabasews` und verwendet den privaten Fotos-Container in `PrimarySync`. Die erste Implementierung verwendet den nach Aufnahmedatum geordneten Index ohne ausgeblendete oder gelöschte Fotos, vorwärts ab Rang null. Antwortpaare aus CPLAsset und CPLMaster liefern Asset-ID und Renditionen. Rangfortschritt, Ressourcenfelder, CDN-Hosts und Antwortfehler sind Protokollannahmen bis zur Live-Abnahme. [PyiCloud Fotos-Quellcode](https://github.com/timlaing/pyicloud/blob/09c5e4790469d8b0230dd0ec57b98e4b28892baa/pyicloud/services/photos/service.py)
- Für erweiterten Datenschutz prüft PyiCloud den Webzugriff über `requestWebAccessState`, fordert bei Bedarf Gerätefreigabe an und verwendet `requestPCS` für `photos`. gPhoto macht die Freigabe zur expliziten Benutzeraktion. Der Server meldet, ob erneut auf dem vertrauenswürdigen Gerät bestätigt werden muss. Die Live-Freigabe und das Zeitverhalten bleiben zu prüfen. [PyiCloud Authentifizierung](https://github.com/timlaing/pyicloud/blob/09c5e4790469d8b0230dd0ec57b98e4b28892baa/pyicloud/base.py) · [Apple zum iCloud-Webzugriff](https://support.apple.com/de-de/102630)
- gCloud (Commit `8c18c88`, MIT) liefert die Authentifizierungs- und Keystore-Bausteine. Diagnose und Export folgen den dortigen Prinzipien für feste Fehlerdaten und temporäre Dateien. Die Apple-Anmeldung verwendet SRP sowie Geräte- und SMS-Code. Logout löscht die lokale Sitzung.

## Export auf Android

Die Android-Ordnerauswahl liefert eine temporäre Freigabe für den Zielordner. Die App legt das Zieldokument nach vollständiger Übertragung des Originals an. Fehler und aktiver Abbruch entfernen die Staging-Datei und, falls bereits angelegt, das Teildokument über den Zielanbieter. Nach einem Prozessabbruch räumt der nächste App-Start verbliebene private Staging-Dateien auf. Ein Prozessabbruch während der Kopie zum Zielanbieter kann ein Teildokument im gewählten Ordner hinterlassen.


## Verschieben nach „Zuletzt gelöscht“

gPhoto aktualisiert ausschließlich das ausgewählte CPLAsset in der privaten Zone `PrimarySync`. Die Anfrage setzt nach Bestätigung das Feld `isDeleted` und verwendet die Revision des ausgewählten Assets. Der Eintrag verschwindet aus dem Raster, sobald die Antwort genau dieses Objekt mit gesetztem Feld bestätigt. Bei unklarer Antwort bleibt der Eintrag sichtbar und die App empfiehlt eine Aktualisierung der Mediathek. Der HTTP-Client wiederholt den Schreibvorgang nicht automatisch. Die Wiederherstellung erfolgt über iCloud-Fotos. [PyiCloud Fotos-Quellcode](https://github.com/timlaing/pyicloud/blob/09c5e4790469d8b0230dd0ec57b98e4b28892baa/pyicloud/services/photos/service.py#L2621-L2675) · [Apple zum Wiederherstellen von Fotos](https://support.apple.com/de-de/guide/icloud/-mm08b49040b5/icloud)

## JPEG-Upload aus der Android-Teileauswahl

Die App empfängt einzelne Bilder und eine Mehrfachauswahl als `content://`-URIs. Sie prüft nach Bestätigung das tatsächliche Format und überträgt die unveränderten JPEG-Bytes. Temporäre Dateien liegen im privaten App-Cache und werden nach Gebrauch entfernt. Andere Bildformate und Videos liegen außerhalb dieses Upload-Umfangs. [Android-Teileempfang](https://developer.android.com/develop/ui/compose/sharing/receive)

Der PyiCloud-Quellstand `4d89ae64` beschreibt die Dienstadresse `photosupload` aus der Sitzung, die Reservierung pro Dateigröße, die Übertragung an einen temporären Apple-Endpunkt und die Registrierung in `PrimarySync`. gPhoto sendet an den temporären Endpunkt keine Sitzungscookies. Bei einer bestätigten Registrierung zeigt die App an, dass Apple die Mediathek noch indizieren kann. Bei unklarer Registrierung erfolgt kein automatischer erneuter Upload. Kontofreigabe, Hostnamen und Antwortdetails des undokumentierten Dienstes müssen für gPhoto live separat bestätigt werden. [PyiCloud-Quellcode](https://github.com/timlaing/pyicloud/blob/4d89ae6439294d0224f08641c9f9e84036769aed/pyicloud/services/photos/upload.py)

# Darstellungsregeln der gPhoto-Mediathek

Stand 13. Dezember 2026. Grundlage sind die zuletzt freigegebenen Anforderungen und der Code der Vorabversion **0.1.21**. Der Soll-Teil hält fest, woran die Ansicht gemessen werden soll. Der Ist-Teil beschreibt den Code. Das Verhalten mit einer großen iCloud-Mediathek wurde bisher nicht auf einem echten Gerät verifiziert.

## Soll für Jahre, Monate und Alle

| Bereich | Freigegebene Regel |
| --- | --- |
| Reihenfolge | In allen drei Ansichten stehen ältere Aufnahmen oben und neuere unten. Innerhalb eines Jahres oder Monats gilt dieselbe Reihenfolge. Wenn es Aufnahmen aus 2025 und 2026 gibt, steht 2025 über 2026. |
| Einstieg | Beim Öffnen der Mediathek sind die neuesten Aufnahmen am unteren Ende sichtbar. Das gilt auch beim erneuten Start nach einem Besuch in einem älteren Zeitraum, etwa im März. |
| Jahre | Ein durchgehendes, dichtes Raster zeigt die Fotos selbst. Eine Jahresüberschrift erscheint nur bei Aufnahmen aus diesem Jahr. Ein Jahr ohne Aufnahmen erhält keine Überschrift. |
| Monate | Ein dichtes Raster zeigt die Fotos über Monatswechsel hinweg in durchgehenden Reihen. Eine kompakte Marke mit Monat und Jahr liegt links über der ersten Fotoreihe des Monats und scrollt mit. Die Marke belegt keine eigene Rasterzeile und unterbricht das Fotoraster nicht. Ein Tipp führt zu diesem Abschnitt in **Alle**. |
| Alle | Ein durchgehendes Raster zeigt dieselbe Mediathek ohne Jahres- oder Monatsüberschriften. Reihenfolge und Startposition entsprechen den anderen Ansichten. |
| Hochscrollen | Ältere Aufnahmen werden automatisch oberhalb des sichtbaren Ausschnitts ergänzt. Das erste sichtbare Foto bleibt auf gleicher Höhe, auch wenn darüber die Jahresüberschrift steht. Sobald das Raster gefüllt ist, darf die Jahresansicht ohne weitere Scrollbewegung keine Folge von Ladevorgängen auslösen. Im normalen Ablauf braucht es keinen Button „Vorherige Objekte laden“. |
| Ladegrenze oben | Wenn beim Hochscrollen ältere Fotos fehlen, erscheint nach 150 ms ein Ladekreis oben mittig über dem Raster. Nach einer Sekunde kommt „Ältere Fotos werden geladen …“ hinzu. Die Anzeige verschiebt keine Kacheln. Bei einem Ladefehler ist oben ein erneuter Versuch möglich. Am bestätigten Ende erscheint kurz „Älteste Fotos erreicht“. |
| Ansichtswechsel | Beim Wechsel zwischen **Jahre**, **Monate** und **Alle** bleibt der sichtbare Zeitraum erhalten. Wer am neuesten Ende steht, bleibt dort. Wer bei älteren Fotos steht, bleibt bei diesen Fotos. |
| Jahresüberschrift | Ein Tipp öffnet das Monatsraster an der entsprechenden Stelle. Beim Zurückgehen und erneuten Öffnen werden die bereits geladenen Aufnahmen und verfügbaren Vorschauen wiederverwendet. Der Wechsel löst keine Zeitraum-Suche aus. |
| Kalendersprung | Der Kalender springt gezielt ins gewählte Jahr oder in den gewählten Monat. Von dort können ältere Fotos nach oben und neuere Fotos nach unten nachgeladen werden. |
| Sichtbares Nachladen | Bereits verfügbare Miniaturen sollen beim Öffnen und beim Ansichtswechsel direkt sichtbar sein. Die gewünschte Referenz ist der Eindruck der Fotos-App auf dem iPhone. Ein verbindliches Ladezeit-Ziel wurde bisher nicht festgelegt. |

## Ist in Version 0.1.21

### Reihenfolge, Einstieg und Scrollposition

- Die App fragt zunächst die erste iCloud-Seite mit der vorgesehenen Richtung für neueste Aufnahmen ab. Beim ersten Zugriff der Sitzung vergleicht sie die erste und letzte bekannte Aufnahmezeit dieser Seite. Steigt das Datum dabei an, fragt sie in der anderen Richtung ab. Bei weniger als zwei datierten Aufnahmen oder gleichen Randdaten bleibt sie bei der ursprünglichen Richtung. Im Raster dreht sie die gelieferte Reihenfolge um. Sie sortiert dabei nicht jede Kachel einzeln nach Datum.
- Beim Einstieg und bei **Aktualisieren** positioniert gPhoto das Raster am Ende des neuesten Ausschnitts. Bei einem wiederhergestellten iCloud-Zugang kann zuerst der lokal gespeicherte Ausschnitt der neuesten Aufnahmen erscheinen. Nach Prüfung des Fotozugriffs ersetzt die aktuelle erste iCloud-Seite diesen Ausschnitt. Die zuletzt besuchte ältere Scrollposition wird für diesen Einstieg nicht verwendet.
- In der Nähe des oberen Rands lädt das Raster ältere Seiten. Ist der Ausschnitt kürzer als der sichtbare Bereich, kann die App schon ohne Scrollgeste weitere Seiten anfordern. Nach einem Kalendersprung kann sie am unteren Rand auch neuere Seiten anfordern. Bei einer offenen Bildansicht, aktiver Mehrfachauswahl, laufenden Abfragen oder einer Fehlermeldung pausiert das automatische Nachladen.
- Bei einem Wechsel über die Ansichtsbuttons verwendet das Raster normalerweise die ID des ersten sichtbaren Fotos als Anker. Am neuesten Ende springt es zum Ende der Zielansicht. Beim Zoomen per Geste verwendet es die Kachel in der Nähe des Gestenmittelpunkts. Auf der neuesten Reihe kann es dabei wieder am unteren Ende verankern.
- Ein Tipp auf eine Jahresüberschrift verankert **Monate** am ersten geladenen Foto dieses Jahresabschnitts. Die Android-Zurück-Taste wechselt aus diesem über die Jahresüberschrift geöffneten Monatsraster zurück zu **Jahre**. Ein Tipp auf eine Monatsüberschrift wechselt zu **Alle** an den zugehörigen Abschnitt.

Quellcode [MainActivity.kt](app/src/main/kotlin/com/gphoto/MainActivity.kt), [Gallery.kt](app/src/main/kotlin/com/gphoto/Gallery.kt), [PhotoViewModel.kt](app/src/main/kotlin/com/gphoto/PhotoViewModel.kt), [ApplePhotoLibrary.kt](client/src/main/kotlin/com/gphoto/core/ApplePhotoLibrary.kt).

### Raster und Anzeigeoptionen

| Ansicht | Aufbau | Mindestbreite der Kachel |
| --- | --- | --- |
| Jahre | Dichtestes Raster, Jahresüberschriften | 27 dp |
| Monate | Dichtes Raster, Monatsüberschriften | 34 dp |
| Alle | Standardraster ohne Datumsüberschriften | 72 dp |
| Große Miniaturen | Größere Variante von **Alle** | 116 dp |

- Die Spaltenzahl passt sich der Bildschirmbreite an. In **Jahre** und **Monate** liegen 1 dp zwischen den Kacheln, in den beiden Varianten von **Alle** 3 dp. Die Überschriften nehmen eine ganze Rasterzeile ein. Datum und Überschriften verwenden die Zeitzone und Sprache des Geräts.
- Datumsüberschriften entstehen aus den aktuell angezeigten Aufnahmen. Ein Foto oder Video ohne Aufnahmedatum bleibt als Kachel sichtbar und erzeugt keine eigene Überschrift. Seine Position ergibt sich derzeit aus der von iCloud gelieferten Reihenfolge.
- Standardmäßig sind Kacheln quadratisch und die Vorschau füllt sie durch Beschnitt. Mit **Original-Seitenverhältnis** wird das Bild eingepasst und die Kachelhöhe angepasst. Bei fehlenden Bildmaßen ist die Kachel quadratisch. Die Option **Bildschirmfotos ausblenden** blendet als solche erkannte Bilder aus. Beide Optionen werden lokal gespeichert. Das Farbschema folgt der Systemeinstellung.
- Videos zeigen in **Jahre** und **Monate** ein kleines Wiedergabesymbol. In **Alle** steht auf der Kachel ein Video-Hinweis. Normales Antippen öffnet die Einzelansicht. Langes Drücken startet die Mehrfachauswahl, weitere Tipps ändern die Auswahl.
- Die Zoom-Geste wechselt stufenweise zwischen **Große Miniaturen**, **Alle**, **Monate** und **Jahre**. Eine kurze Geste fährt zur bisherigen Rastergröße zurück.

Quellcode [Gallery.kt](app/src/main/kotlin/com/gphoto/Gallery.kt), [MainActivity.kt](app/src/main/kotlin/com/gphoto/MainActivity.kt), [LibraryControls.kt](app/src/main/kotlin/com/gphoto/LibraryControls.kt).

### Miniaturen und Ladezustände

- Fotos im sichtbaren Bereich werden zuerst angefordert. Das Raster wählt aus vier Vorschaugrößen von 96, 192, 320 und 480 Pixeln an der längsten Seite. Wenn eine andere Größe bereits im Speicher liegt, kann sie sofort erscheinen, während die passende Größe vorbereitet wird.
- Fehlt eine lokal verwendbare Vorschau, lädt gPhoto sie aus iCloud. Bietet iCloud eine URL zum Skalieren an, fordert die App die benötigte Größe direkt an. Ansonsten verwendet sie eine der vorhandenen iCloud-Vorschauen und verkleinert diese bei Bedarf.
- Beim Scrollen lädt gPhoto abhängig von der Spaltenzahl bis zu zwölf weitere Foto-Kacheln in Scrollrichtung vor. Video-Vorschauen werden dabei ausgelassen. Wenn noch kein Bild vorliegt, ist zunächst der Kachelhintergrund sichtbar. Eine neue Vorschau wird kurz eingeblendet. Das erklärt, warum sich bislang ungesehene Kacheln auch in **Jahre** sichtbar füllen können.
- Der lokale Dateicache fasst pro Mediathek bis zu 128 MiB und 2.500 Miniaturdateien. Verschiedene Größen desselben Fotos können mehrere Einträge belegen. Beim Abmelden werden die iCloud-Vorschauen entfernt. Geänderte Fotos erhalten neue Vorschauen.
- Der Startausschnitt speichert die Metadaten von bis zu 300 aktuellen Aufnahmen pro Konto. Nach erfolgreicher Zugriffsprüfung zeigt das Raster lokal verfügbare Vorschauen an. Während iCloud die Liste seitenweise aktualisiert, bleiben noch ungeprüfte Einträge sichtbar. Öffnen und Auswählen sind möglich, sobald iCloud das jeweilige Foto bestätigt hat. Die Zahl der verfügbaren Miniaturen hängt vom Dateicache ab.
- Der Kalendersprung kann „Zeitraum wird gesucht …“ anzeigen und lässt sich abbrechen. Bei einem Zeitraum ohne passende Aufnahmen bleibt der bisherige Ausschnitt sichtbar und die App meldet das Ergebnis. In der normalen Galerie werden Lade-, Leer- und Fehlerzustände angezeigt. Nach einem Fehler gibt es eine Option zum Wiederholen.

Quellcode [PreviewCache.kt](app/src/main/kotlin/com/gphoto/PreviewCache.kt), [GalleryDiskCache.kt](app/src/main/kotlin/com/gphoto/GalleryDiskCache.kt), [MainActivity.kt](app/src/main/kotlin/com/gphoto/MainActivity.kt), [ApplePhotoLibrary.kt](client/src/main/kotlin/com/gphoto/core/ApplePhotoLibrary.kt).

### Suche und Einzelansicht

- Die Lupe öffnet ein eigenes Raster in Standardgröße. Es zeigt Treffer nach Dateiname, Aufnahmedatum oder Medientyp. Treffer erscheinen in der Suchreihenfolge. Weitere Ergebnisse können am unteren Ende nachgeladen werden. Der Filter **Bildschirmfotos** zeigt erkannte Bildschirmfotos auch bei eingeschalteter Option zum Ausblenden.
- Ein geöffnetes Foto oder Video wird in der Einzelansicht dargestellt. Seitliches Wischen und der Filmstreifen wechseln innerhalb der aktuell dargestellten Reihenfolge. Aus der Suche bleibt das Blättern auf die Treffer beschränkt.
- Fotos lassen sich in der Einzelansicht mit zwei Fingern zoomen und vergrößert verschieben. Wischen nach oben oder das Info-Symbol öffnet die Fotoinfo. Herunterziehen eines Fotos in Ausgangsgröße führt zurück zur Kachel, sofern eine Vorschau für die Übergangsanimation vorliegt.

Quellcode [MainActivity.kt](app/src/main/kotlin/com/gphoto/MainActivity.kt), [LibrarySearch.kt](app/src/main/kotlin/com/gphoto/LibrarySearch.kt), [PhotoViewer.kt](app/src/main/kotlin/com/gphoto/PhotoViewer.kt).

## Punkte zur Kontrolle

- [ ] Die Mediathek beenden, während März sichtbar ist. Nach dem Neustart stehen die neuesten Aufnahmen am unteren Ende.
- [ ] Im Jahresraster von 2026 nach oben scrollen. Ältere Fotos erscheinen automatisch oberhalb des Bildausschnitts. Jahre ohne Aufnahmen fehlen.
- [ ] Ein sichtbares Foto in einem älteren Monat merken. Zwischen **Jahre**, **Monate** und **Alle** wechseln und prüfen, ob der Zeitraum sichtbar bleibt. Dasselbe am neuesten Ende wiederholen.
- [ ] Eine Jahresüberschrift öffnen, zurückgehen und erneut öffnen. Es erscheint keine Zeitraum-Suche. Beobachten, ob bereits angezeigte Kacheln erneut sichtbar laden.
- [ ] Über den Kalender zu einem älteren Monat springen und in beide Richtungen scrollen. Neuere und ältere Fotos erscheinen auf der vorgesehenen Seite.
- [ ] Prüfen, wie sich Start und Scrollen bei kaltem und gefülltem Cache unterscheiden. Das Zeitverhalten der echten iCloud-Mediathek ist noch offen.

## Noch nicht festgelegte Regeln

- Wie Fotos und Videos ohne Aufnahmedatum einsortiert werden sollen.
- Wie Aufnahmen mit exakt derselben Aufnahmezeit untereinander sortiert werden sollen.
- Ob für eine möglichst sofort sichtbare Jahresansicht mehr Miniaturen dauerhaft vorbereitet werden sollen und welcher Speicherplatz dafür vorgesehen ist.

## Änderungen in 0.1.22

- **Jahre**, **Monate** und **Alle** sortieren die geladenen datierten Aufnahmen gemeinsam nach Aufnahmezeit, bevor das Raster Überschriften erzeugt. Ein Monat bleibt dadurch ein zusammenhängender Abschnitt, auch wenn iCloud Aufnahmen aus verschiedenen Monaten gemischt liefert.
- Aufnahmen ohne Datum behalten ihre bisherige Position innerhalb des geladenen Ausschnitts. Bei gleichem Aufnahmedatum bleibt die bisherige relative Reihenfolge erhalten.
- Für kleine Kacheln legt gPhoto zusätzlich passende Vorschauen mit 96 oder 192 Pixeln ab, wenn bisher nur eine allgemeine oder größere Vorschau vorliegt. Die passende Größe wird beim nächsten Laden bevorzugt. Nach dem Download wird der Netzwerkplatz freigegeben, bevor die Bilddaten dekodiert werden.
- Das Raster beginnt ohne zusätzliche Wartezeit mit dem Vorladen und berücksichtigt je nach Spaltenzahl bis zu 36 Fotos in Scrollrichtung. Am unteren Ende bereitet es die älteren Aufnahmen oberhalb vor. Es verarbeitet parallel höchstens zwei dieser Vorschauen und berücksichtigt die verfügbaren Downloadplätze für sichtbare Fotos.
- In **Monate** liegt die Monatsmarke über der entsprechenden Fotoreihe. Beim Monatswechsel bleiben die Rasterplätze durchgehend mit Fotos belegt. Die Monatsansicht verwendet quadratische Kacheln mit adaptiver Spaltenzahl und 30 dp Mindestbreite. Die Option **Original-Seitenverhältnis** gilt auch hier. Die Marken verwenden die gPhoto-Farben.

Quellcode [Gallery.kt](app/src/main/kotlin/com/gphoto/Gallery.kt), [MainActivity.kt](app/src/main/kotlin/com/gphoto/MainActivity.kt), [PreviewCache.kt](app/src/main/kotlin/com/gphoto/PreviewCache.kt).

## Änderungen in 0.1.23

- Beim Wechsel zwischen **Jahre**, **Monate** und **Alle** bleibt das bisherige Raster kurz sichtbar, während gPhoto den neuen Ausschnitt vorbereitet. Bei Zeitüberschreitung wechselt das Raster mit den verfügbaren Vorschauen.
- Bereits sichtbare Miniaturen können beim Größenwechsel direkt wiederverwendet werden. Das Raster tauscht sie ohne erneutes Einblenden gegen die passende Größe aus.
- Ein begrenzter Arbeitsspeicherbereich hält die vorbereiteten Größen der zuletzt sichtbaren Fotos bereit. Die bisherigen Regeln für die Position zum neuesten Rand und für den Fotoanker beim Ansichtswechsel gelten weiter.

## Änderungen in 0.1.24

- Beim Wechsel zwischen **Jahre**, **Monate** und **Alle** verwenden Positionierung und Darstellung dieselbe Liste. Eine geänderte Fotoliste, Sprache oder Zeitzone erfordert eine neue Zuordnung.
- Der lokale Vorlauf richtet sich nach der Größe des Zielrasters und dem verfügbaren Speicher. Am neuesten Rand beginnt er mit den neuesten Fotos, sonst beim Ankerfoto und den benachbarten Reihen.
- In **Alle** bereitet die App bei ruhendem Raster lokale Miniaturen für die dichteren Übersichten vor. Beim Wechsel erhält die lokale Vorbereitung ein Zeitfenster von 64 ms. Auf iCloud wartet dieser Schritt nicht. Fehlende Vorschauen können im sichtbaren Raster nachgeladen werden.
- Kachelgrößen, Datumsmarken, Sortierung und Gesten bleiben unverändert.

## Änderungen in 0.1.25

- Sichtbare Galeriekacheln erhalten bei einem Netzwerkfehler oder einem vorübergehenden HTTP-Serverfehler bis zu drei weitere Ladeversuche nach 0,5, 1 und 2 Sekunden. Beim Verlassen des sichtbaren Bereichs, Öffnen der Detailansicht oder Wechsel in den Hintergrund endet die Wiederholung.
- Bei fehlender Berechtigung, fehlender Datei oder einer Anfragedrosselung durch den Server wird die Anfrage nicht automatisch wiederholt. Das Vorladen startet keine Wiederholungsserie.
- Die App kann eine dekodierte Vorschau anzeigen, während sie diese im Hintergrund komprimiert und speichert. Bei ausgelasteter Warteschlange kann die Aufnahme weiterer Schreibaufträge warten. Beim Löschen oder Abmelden werden ausstehende Aufträge für die betroffenen Fotos abgebrochen.

## Änderungen in 0.1.28

- Die Liste aller geladenen Aufnahmen bleibt über Neustarts erhalten, nicht mehr nur die neuesten 300. Beim Start gleicht gPhoto das neueste Ende ab. Neue Aufnahmen erscheinen am unteren Rand, solange noch nicht gescrollt wurde.
- Gespeicherte ältere Fotos sind sofort sichtbar. Öffnen und Auswählen sind möglich, sobald iCloud den Bereich um die sichtbaren Kacheln bestätigt hat. Dabei werden dort auch gelöschte, geänderte und nachträglich importierte Fotos übernommen. Änderungen in nicht besuchten Zeiträumen werden erst beim Hinscrollen sichtbar.
- Eine iCloud-Seite umfasst 100 statt 30 Fotos. Das Raster lädt bis zu 200 Fotos vor dem Rand nach. In **Jahre** zählt auch das Ausrollen nach dem Loslassen als Scrollbewegung. Ohne gespeicherte Liste lädt die App beim ersten Start die Angaben zu den neuesten 1.000 Aufnahmen.
- Kacheln, die zuletzt sichtbar wurden, laden zuerst. Bis zu acht Downloads laufen gleichzeitig, davon höchstens vier zum Vorladen. Fehlt die passende Größe, erscheint zunächst eine kleinere gespeicherte.
- Der Dateicache fasst bis zu 1 GiB und 40.000 Miniaturen. Die Vorschauen der neuesten 300 Fotos bleiben erhalten.
- Eine abgelaufene Sitzung sperrt die gespeicherten Daten. Sie werden nach einer Anmeldung mit demselben Konto weiterverwendet. Abmelden löscht sie weiterhin.
- Der Kalendersprung nutzt die bekannte Liste, wenn sie den Zeitraum enthält.

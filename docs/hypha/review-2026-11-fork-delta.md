# Review Fork-Delta (Frontend) und Fix-Plan

Stand: 2026-11-07, Branch `hypha-staging`, Range `c6790c330c..HEAD`
(66 Dateien in `src/` + `deps/`, ohne `hypha-server`).

Fokus des Reviews: Bugs und Robustheit. Methode: vier Review-Paesse
(Correctness, Failure Mode, Regression, Data Contract) nach
`.agents/skills/logseq-review-workflow`, Findings dedupliziert und am Code
validiert. Browser-/REPL-Runtime-Checks wurden nicht ausgefuehrt.
`bb lint:worker-and-frontend-separate` ist sauber.

Status: **umgesetzt am 2026-11-13**, je Schritt ein lokaler Commit auf
`hypha-staging` (nicht gepusht). Im Dev-Container gruen:
`bb dev:lint-and-test`, `deps/db-sync` und `hypha-server` Tests, cli-e2e
(89 Non-Sync-Faelle) und `bin/hypha-build` im Compile-Modus.
Browser-/Runtime-Checks der jeweiligen "Verifikation" stehen weiter aus.
Abweichungen vom Plan stehen pro Schritt unter "Umsetzung".

## Entscheidungen

| Frage | Entscheidung | Folge |
|---|---|---|
| Was macht "Verbinden" bei Namenskollision? | **Remote uebernehmen** (lokaler Graph wird durch Server-Stand ersetzt) | Dialog nutzt bestehenden Download-Pfad, Rebind-Code entfaellt (Schritt 3) |
| Gibt es Hypha-Builds ohne Hypha-Server / ohne `HYPHA-MODE`? | **Nein**, Hypha laeuft immer mit Hypha-Server | `:http-base`-Heuristik ist nur Cleanup, kein Nutzer betroffen (Schritt 8) |
| Wird die CLI gegen Hypha-Graphen genutzt? | **Ja**, CLI mit Hypha-Schalter bauen | `logseq-cli` in `bin/hypha-build` aufnehmen (Schritt 5) |

## Reihenfolge

1 -> 2 -> 3 sind klein und beheben die drei Faelle "UI meldet Erfolg, es
passiert nichts". 4 verhindert Datenverlust. 5 ist ein Einzeiler.
6 bis 11 sind voneinander unabhaengig.

Jeder Schritt ist einzeln committbar.

---

## 1. Worker-Fehler als echte Rejection im Renderer

- [x] erledigt

**Umsetzung:** Der Befund war falsch-positiv. promesa wandelt in `p/let`
einen zurueckgegebenen Fehlerwert selbst in eine Rejection um
(`pt/-promise` ist fuer `js/Error` als `rejected` implementiert). Ein Test
gegen die urspruengliche Wrapper-Form hat das bestaetigt: der `p/catch` in
`<rtc-upload-graph!` feuerte schon immer, Kollisions-Dialog und
Fehler-Toast waren nie toter Code. Umgesetzt wurde nur die Absicherung:
`browser/<invoke-remote` rejected explizit (auch fuer `js/Error`), dazu
ein Regressionstest gegen `thread-api/remote-function`. `debug_ui.cljs`
nutzt `p/catch`. `handler/events/ui.cljs:459` ist kein Konsument dieses
Vertrags (cljs-http-Channel) und blieb unveraendert.

**Problem:** `common/thread_api.cljc:47-50` faengt jede Worker-Rejection
und gibt sie transit-serialisiert als *resolved* Wert zurueck.
`persist_db/browser.cljs:209-212` liest ihn als `ExceptionInfo`-Wert und
reicht ihn durch. Dadurch greift der `p/catch` in
`handler/db_based/sync.cljs:450-463` nie: der Kollisions-Dialog
(PATCH-013) und der Fehler-Toast (PATCH-007) sind im Browser toter Code,
`<rtc-upload-graph!` laeuft mit dem Fehler als Wert weiter und ruft
`<rtc-start!`.

**Aenderung:**
- In `persist_db/browser.cljs` (wrapped-worker, nach `read-transit-str`):
  wenn Ergebnis `instance? ExceptionInfo`, dann `(p/rejected result)`.
- Alle bisherigen Konsumenten des resolved-Vertrags umstellen
  (`grep -rn "instance? ExceptionInfo" src/main/frontend`), mindestens
  `handler/events/ui.cljs:459` und `db/rtc/debug_ui.cljs:151`.

**Verifikation:**
- Unit-Test gegen `thread-api/remote-function` + Wrapper (nicht gegen
  gemocktes `<invoke-db-worker`): Worker-Fn wirft `ex-info`, Renderer-Promise
  rejected mit gleicher `ex-data`.
- `bin/dev bb dev:test -r "persist_db|sync_test"` gruen.

---

## 2. core.async `<!` auf JS-Promise

- [x] erledigt

**Umsetzung:** wie geplant. Zusaetzlich: `<refresh-hypha-id-token!`
rejected bei Status 0/5xx (und bei 200 ohne id-token) statt `nil` zu
liefern; `hypha/init.cljs` wiederholt die Session-Wiederherstellung beim
Boot alle 30 s. Ohne diesen Retry bliebe nach einem Offline-Boot der
Login-User ungesetzt, weil der Refresh-Loop nur das Token schreibt.

**Problem:** `handler/user.cljs:213`
`(<! (p/then (hypha-auth/<refresh-hypha-id-token!) identity))`.
core.async hat keine `ReadPort`-Implementierung fuer `js/Promise`, der
Rest des Repos nutzt `p->c`. `task--ensure-id&access-token` (vor jedem
RTC-Call) wirft im Fenster "Token < 1 h gueltig" einen TypeError; bei
Session-Verlust wird `[:user/login]` nie publiziert.

**Aenderung:**
- `(<! (p->c (hypha-auth/<refresh-hypha-id-token!)))`.
- `hypha/auth.cljs:72-82` und `hypha/init.cljs:162-167`: nur `401`/`403`
  als Session-Verlust werten. `:status 0` (offline) und `5xx` ->
  `log/warn` mit `:error-text`, Retry ueber den bestehenden Loop.

**Verifikation:**
- Neuer Test: Hypha-Mode, `<refresh-hypha-id-token!` -> `(p/resolved nil)`
  -> `[:user/login]` wird publiziert; -> `(p/resolved "jwt")` -> nicht.
- Status 0 -> kein Login-Modal.

---

## 3. "Verbinden" = Remote uebernehmen

- [x] erledigt

**Umsetzung:** wie geplant, mit einer Abweichung: der Banner-Button ist
**nicht** auf den aktuell geoeffneten Graphen beschraenkt. Die
Beschraenkung stammte aus der Rebind-Analyse ("No-op, wenn der Graph im
Worker nicht offen ist"); der Download-Pfad oeffnet den Graphen selbst
und ist fuer nicht geoeffnete Graphen der Normalfall. Neuer Handler
`<rtc-replace-local-with-remote!` (Download, Graph-Switch, RTC-Start).
Der Dialogpfad prueft die Schema-Major-Version nicht (das Event
`:rtc/download-remote-graph` tut es). Bricht ein Download nach
`prepare-import!` ab, bleibt eine bereits vorhandene lokale DB
unvollstaendig zurueck; aufgeraeumt wird nur eine DB, die erst durch den
Download entstanden ist.

**Problem:** `worker/sync/upload.cljs:382-396` (`rebind-to-remote-graph!`)
schreibt nur KV-Identitaet. `local-tx` bleibt `nil` (wird nur bei
`creating-remote-graph?` in `db_core.cljs:520,571` oder im Upload-Pfad
gesetzt), daher wirft `handle_message.cljs:304-313` bei der ersten
`hello`-Message `"Invalid local tx"`. UI zeigt "Connected", Sync laeuft nie.
Ausserdem No-op, wenn der Graph im Worker nicht offen ist.

**Aenderung:**
- `components/graph_rebind.cljs` ruft `<rtc-download-graph!` mit
  Name/UUID/e2ee des Remote-Graphen auf. Der Download macht bereits
  `prepare-import! repo true ...` (`download.cljs:509`) und ersetzt die
  gleichnamige lokale DB.
- Loeschen: `rebind-to-remote-graph!` (upload.cljs),
  `:thread-api/db-sync-rebind-to-remote` (db_core.cljs),
  `<rtc-rebind-to-remote!` (handler/db_based/sync.cljs),
  `rebind-to-remote-graph-writes-kv-bindings-test`.
- Dialogtext: klar sagen "Lokale Daten werden durch den Server-Stand
  ersetzt". i18n-Keys `:graph.rebind/*` in `en.edn`/`de.edn` anpassen;
  `zh-cn.edn` nur mit echter Uebersetzung, sonst Eintrag entfernen.
  **Vorher `.agents/skills/logseq-i18n/SKILL.md` laden.**
- Banner-Button in `components/repo.cljs` nur fuer den aktuell
  geoeffneten Graphen anbieten.
- Nebenfund: PATCH-022 legt die OPFS-DB vor dem Download an
  (`handler/db_based/sync.cljs:156-158`). Bei Abbruch bleibt eine leere DB
  mit Remote-Namen zurueck. Im `p/catch` von `<rtc-download-graph!`
  aufraeumen (`:thread-api/unsafe-unlink-db`), wenn die DB erst durch
  diesen Download entstanden ist.

**Verifikation:**
- Abhaengig von Schritt 1: Dialog oeffnet auch aus dem Upload-Pfad.
- Browser: lokaler Graph "foo" + Remote "foo" -> Verbinden -> lokaler
  Inhalt ersetzt, Remote-Inhalt da, Sync-Indicator gruen, Worker-Log ohne
  `Invalid local tx`.
- Download abbrechen (e2ee-Passwort-Dialog) -> nach Reload kein leerer
  Graph gleichen Namens.
- `grep -rn "rebind" src/main` nur noch Dialog und i18n.

---

## 4. Asset-Cache-Eviction absichern

- [x] erledigt

**Umsetzung:** Option a. `:thread-api/db-sync-evictable-asset-files` in
`worker/sync/assets.cljs`; nur im Worker geoeffnete Graphen liefern
Kandidaten. In-Flight-Guard und 10 min Pause nach `freed 0`. Die
`readdir`-Enumeration entfaellt ganz.

**Problem:** `hypha/asset_cache.cljs:76-135` loescht Dateien unter
`/<jeder-graph-root>/assets/` ohne Pruefung auf Remote-Graph oder
hochgeladenes Asset. Trigger ist die Gesamt-Quota (OPFS-SQLite
dominiert); ist die Asset-Summe kleiner als `bytes-to-free`, werden alle
Assets geloescht. Nicht hochgeladene Assets gehen dauerhaft verloren
(`worker/sync/assets.cljs:222-228` entfernt den Op still).

**Aenderung (Option a, empfohlen):**
- Kandidatenauswahl in den Worker: neuer thread-api, der nur Assets
  liefert von Graphen mit `:logseq.kv/graph-remote? true`, mit
  `:logseq.property.asset/remote-metadata` und ohne pending Asset-Op.
  Renderer macht nur noch `unlink`.
- In-Flight-Guard fuer das 30-s-Interval; nach `freed 0` nicht im
  30-s-Takt weiter enumerieren; `readdir`-Fehler loggen statt
  `(constantly [])`.

**Option b (Zwischenloesung):** `asset-cache/start!` in
`hypha/init.cljs:115` deaktivieren, bis a) steht.

**Verifikation:**
- `asset_cache_test`: lokaler Graph und nicht hochgeladenes Asset bleiben
  erhalten.
- Quota-Stub 90 % mit nur lokalen Assets -> `freed 0`, kein Unlink.

---

## 5. CLI mit Hypha-Schalter bauen

- [x] erledigt

**Umsetzung:** wie geplant. `upstream-sync.yml` hat keine eigene
Build-Zeile fuer die CLI (Smoke-Compile nur `app`, danach
`bin/hypha-build --release`), dort war nichts zu ergaenzen. Geprueft per
Compile in ein temporaeres Verzeichnis: `HYPHA_LITERAL_SLASH":true` steht
im CLI-Build.

**Problem:** `bin/hypha-build:73,77` baut `app db-worker db-worker-node`
mit `HYPHA-MODE` und `HYPHA-LITERAL-SLASH`, aber nicht `logseq-cli`. Die
CLI zerlegt `[[A/B]]` in zwei Seiten, die Browser-App nicht ->
Phantom-Seiten im gleichen Graphen.

**Aenderung:**
- `logseq-cli` in Release- und Compile-Zweig von `bin/hypha-build` mit
  denselben `--config-merge`-Defines.
- Pruefen, ob `.github/workflows/upstream-sync.yml` (ca. Zeile 125) dieselbe
  Build-Zeile hat und dort ebenfalls ergaenzen.

**Verifikation:**
- `grep -c HYPHA_LITERAL_SLASH static/logseq-cli.js` > 0.
- cli-e2e: `upsert block --content "[[A/B]]"` gegen Hypha-db-worker-node
  -> genau eine Seite `A/B`.

---

## 6. Wedge-Watchdog entschaerfen

- [x] erledigt

**Umsetzung:** Abweichung beim Ausloeser: der Watchdog zuendet, solange
ein Batch unbestaetigt **oder ein Pull unbeantwortet** ist
(`pending-pull-since`). Nur `inflight` zu pruefen haette das verlorene
`pull/ok` nicht mehr abgedeckt, fuer das der Watchdog auch gebaut wurde.
Ein laufender Apply erfuellt keine der beiden Bedingungen. Ein
deterministischer Flush-Fehler loest damit keinen Kill-Zyklus mehr aus
(er setzt wie bisher direkt den Sync-Error). Kill-Zaehler, Sync-Error ab
3 und `try` wie geplant.

**Problem:** `worker/sync.cljs:300-355` schliesst den WS, wenn
`pending > 0` und `local-tx` 45 s nicht fortschreitet. Ein langer
`pull/ok`-Apply (nach Offline-Zeit, e2ee-Decrypt) wird abgebrochen,
der laufende Apply nicht. `reset-reconnect!` im `onopen` setzt den
Backoff zurueck -> bei deterministischem Flush-Fehler endloser
45-s-Zyklus ohne UI-Fehler.

**Aenderung:**
- Nur zuenden, wenn `inflight` nicht leer ist und kein Ack kam; nicht
  waehrend Pull/Apply laeuft.
- Wedge-Kills zaehlen; ab 3 `set-last-sync-error!` setzen und Backoff
  nicht mehr zuruecksetzen.
- Interval-Callback in `try` (aktuell kann
  `get-pending-local-tx-count` werfen).

**Verifikation:**
- Worker-Test mit verkuerzten Konstanten: Apply dauert 2x Timeout -> kein
  Close.
- Deterministischer Flush-Fehler -> nach 3 Zyklen Sync-Error gesetzt.

---

## 7. Capture-Inbox robust machen

- [x] erledigt

**Umsetzung:** wie geplant. Neu als Upstream-Patch #23:
`frontend.quick-capture` wartet die 100 ms in der Promise-Kette statt per
losgeloestem Timeout. Eingefuegte Clip-IDs werden in localStorage
gemerkt, bis der Ack 200 liefert. Geparkte Captures werden auch in
derselben Session nachgeliefert, sobald ein Graph offen ist.

**Problem:** `hypha/capture.cljs:131-178`. Ack nach `p/delay 300`, egal ob
`quick-capture` den Block eingefuegt hat -> Clip ist serverseitig weg.
Ack-Status wird nicht geprueft -> bei 401/5xx Duplikate. Share-Target-
Captures ohne Graph werden nach 60 s nur geloggt und verworfen.

**Aenderung:**
- `quick-capture` gibt ein Promise zurueck, das nach
  `api-insert-new-block!` resolved; `<dispatch-clip-default` wartet darauf.
- Ack nur bei `:status 200`.
- Captures ohne Graph in `localStorage` parken, nach Graph-Open nachliefern,
  `notification/show!` statt nur Log.

**Verifikation:**
- `capture_test`: Dispatch rejected -> kein Ack; Ack 500 -> Clip bleibt,
  naechster Drain ohne Duplikat.

---

## 8. `:http-base`-Heuristik aufraeumen (Cleanup)

- [x] erledigt

**Umsetzung:** wie geplant. Preis: die zwei Upstream-Tests des
Cognito-Refreshs im Worker wurden durch Tests des Hypha-Pfads ersetzt,
und Upstream-Aenderungen an `<refresh-id&access-token` in
`worker/sync/auth.cljs` kollidieren kuenftig beim Merge (unsere Seite
behalten; steht in `HYPHA_PATCHES.md` #12).

**Problem:** `worker/sync/auth.cljs:46-52` und `upload.cljs:216-228`
erkennen Hypha ueber `(seq :http-base)`. `:http-base` ist immer gesetzt
(Default `https://api.logseq.io`), d.h. immer Hypha. Laut Entscheidung
gibt es keine Builds ohne Hypha-Server -> kein Nutzer betroffen, aber
Kommentare sind falsch und der Cognito-Zweig ist toter Code.

**Aenderung:**
- Toten Cognito-Refresh-Zweig in `<refresh-id&access-token` entfernen,
  `hypha-mode?`-Helper entfallen lassen.
- `normalize-graph-e2ee?` auf `(true? graph-e2ee?)` reduzieren.
- Frontend-Zwilling `handler/db_based/sync.cljs:114-118` angleichen
  (defaultet noch `true`).
- Kommentare korrigieren.

**Verifikation:**
- `bin/dev bb dev:test -r "sync.auth|upload"` gruen.

---

## 9. Unlinked References nur bei aufgeklappter Sektion laden

- [x] erledigt

**Umsetzung:** Die Subscription bleibt bestehen, aber `sub-view` friert
die Daten-Version ein, solange die Sektion eingeklappt ist; beim
Aufklappen wird einmal nachgeladen, falls sich etwas geaendert hat. Der
erste Load beim Mount bleibt (fuer den Zaehler im Header); der Zaehler
kann bis zum Aufklappen veraltet sein. Gilt nur fuer
`:unlinked-references`. Die Komponentenlogik ist nicht im Browser
geprueft, nur die reine Funktion `effective-data-changes-version`.

**Problem:** `components/views.cljs:2872-2878` haengt
`:unlinked-references` an `::refs page`. Jede Aenderung eines
referenzierenden Blocks loest einen vollen `:avet :block/title`-Scan mit
`lower-case`/`includes?` pro Alias aus, auch bei eingeklappter Sektion.

**Aenderung:** Subscription an den Collapse-State koppeln.

**Verifikation:** Grosser Graph, Seite offen, in referenzierendem Block
tippen -> kein wiederholter Unlinked-Refs-Aufruf im Worker-Profil
(`thread-api/*profile`).

---

## 10. Index-Migration fuer `large-title-object`

- [x] erledigt

**Umsetzung:** anders als geplant, **ohne** Version-Bump und Migration.
Ein Hypha-eigener Eintrag in `schema-version->updates` wuerde die
Minor-Version belegen, die Upstream als naechste vergibt; Graphen, die
schon darauf stehen, wuerden Upstreams Migration ueberspringen.
Stattdessen lesen die beiden Lookups in `worker/sync/large_title.cljs`
ueber `:aevt`. Beide laufen ohnehin ueber alle Datoms des Attributs, und
`:aevt` enthaelt auch die, die vor dem Index entstanden sind. Der Befund
selbst stimmt (der DataScript-Fork reindexiert bei Schema-Aenderung
nicht) und ist per Test nachgestellt.

**Problem:** `deps/db/src/logseq/db/frontend/schema.cljs:119` setzt
`:db/index true` fuer `:logseq.property.sync/large-title-object`.
`check-and-fix-schema!` aendert nur die Schema-Map, bestehende Datoms
landen nicht im AVET. `:avet`-Lookups in `worker/sync/large_title.cljs`
finden in bestehenden Graphen nichts.

**Aenderung:** `schema/version` bumpen, Eintrag in
`frontend.worker.db.migrate/schema-version->updates`, der die Datoms
re-transacted (retract + add).

**Verifikation:** Graph mit altem Build und Large-Title anlegen, mit
neuem Build oeffnen, `(d/datoms db :avet :logseq.property.sync/large-title-object)`
nicht leer.

---

## 11. Minors (Sammel-Commit)

- [x] `worker/sync/crypt.cljs:98-112`: E2EE-Passwort wird mit JWT-`sub`
  (dem Server bekannt) verschluesselt persistiert. Zufaelliges
  Geraete-Secret verwenden.
  *Umsetzung:* 32 Zufallsbytes pro Browser-Profil, im Secret-Store
  (IndexedDB). Kein Lesen des alten Formats: ein bereits gespeichertes
  Passwort muss einmal neu eingegeben werden.
- [x] `deps/db-sync/.../worker/handler/sync.cljs:40-61`:
  `X-Forwarded-Host/-Proto` nur ersten Listeneintrag nehmen, nur hinter
  konfiguriertem Proxy akzeptieren.
  *Umsetzung:* neues Flag `DB_SYNC_TRUST_FORWARDED_HEADERS`; der
  db-sync-Runner von hypha-server setzt es immer. Adapter und
  hypha-server muessen zusammen deployt werden, sonst zeigt die
  Snapshot-URL auf Loopback.
- [x] `logseq/cli/command/add.cljs:688-705`: `\.\d+` statt `\.\d{1,3}`
  (Mikrosekunden-ISO), Test ergaenzen.
- [x] `logseq/cli/command/upsert.cljs:1229-1245`: vor `--parent`
  Titel-Eindeutigkeit und Zyklus pruefen (oder Outliner-Op nutzen).
  *Umsetzung:* Pruefung in der CLI ueber `:thread-api/pull` und
  `:thread-api/q`, direkt vor dem Parent-Transact. Tag-/Property-Ops
  desselben Aufrufs sind dann schon angewendet.
- [x] `hypha/init.cljs:53-73`: `<wait-for-db-worker-ready!` mit
  `p/timeout` 30 s und `log/error`.
- [x] `hypha/plugin_init.cljs`: `setup!` in `try`/`log/error` kapseln,
  `js/console.warn` -> `log/warn`.
- [x] `worker/db/validate.cljs:282`: `prn :debug` -> `log/info` ohne
  vollstaendige tx-data.

---

## Bewusst nicht im Plan

- Umbau der `HYPHA-PATCH-*`-Inline-Bloecke in Upstream-Dateien
  (`handler/user.cljs`, `components/repo.cljs`, `worker/sync/*`) in
  isolierte `frontend.hypha.*`-Hooks. Waere fuer Upstream-Merges wertvoll,
  ist aber ein eigenes Refactoring ohne Verhaltensaenderung.
- Hypha-unabhaengige Verhaltensaenderungen ohne konkreten Schaden
  (akzentfreier Suchindex bei deaktiviertem Akzent-Setting,
  `fs.cljs` blank-dir -> nil, Upload-Button-Sichtbarkeit per Name-Match).
  Da es keine Nicht-Hypha-Builds gibt, nur bei Bedarf angehen.

---

# Runde 2 (2026-11-14): Review der Umsetzung und von hypha-server

Sechs read-only Pruefpaesse ueber `5cd271cd02..HEAD` (Correctness,
Failure Mode, Regression, Data Contract + Migration, Test Coverage +
Performance + Konventionen) und ein Sicherheits-Review von
`hypha-server/`. Befunde mit ausfuehrbarem Pfad wurden nachgestellt:
Pfad-Traversal im Plugin-Proxy gegen den echten Server-Code, Verhalten
von `state/pub-event!` per Probe-Test, Query-Strings im Request-Log per
Probe. Kein Browser-Test.

## Behoben (lokale Commits, nicht gepusht)

| Commit | Was |
|---|---|
| `8536654e10` | `bin/hypha-build` Compile-Modus baut die CLI nicht mehr ohne passenden db-worker-node (Revision-Mismatch, stoppte den MCP-Sync-Daemon) |
| `1acda54f8f` | hypha-server: Plugin-Proxy liess sich per doppelt kodiertem `..` aus dem Upstream-Pfad fuehren (beliebige Dateien von raw.githubusercontent.com unter der Hypha-Domain) |
| `ee6b761a42` | hypha-server: keine Query-Strings mehr im Log (JWT im WebSocket-`?token=`, Capture-Texte); Exit, wenn der db-sync-Adapter nach dem Start stirbt |
| `91b0145063` | Capture: `pub-event!` liefert das Handler-Promise als Wert, Clips wurden vor dem Einfuegen bestaetigt; Einfuegen ohne Block zaehlt als Fehler; Start wartet auf Restore und Session; ein dauerhaft fehlschlagender Clip blockiert die anderen nicht mehr; localStorage-Fehler bricht den Boot nicht mehr ab |
| `76598d0092` | Watchdog: vor dem Senden gescheiterter Flush wird wiederholt; Kill-Zaehler wird nach Erholung zurueckgesetzt |
| `7c485b27aa` | Verbinden: Graph-Switch wird abgewartet und vor dem Laden der Remote-Liste ausgefuehrt; `db-exists` statt `list-db` |
| `d8ecfa9832` | Asset-Cache: Pfad URL-kodiert wie im Storage; nur Graph mit offener Sync-Verbindung; Pause nach jedem Pass |
| `706db70c2c` | Ein Login-Dialog statt gestapelter; Logout beendet die Server-Session; RTC-Autostart ueberlebt einen fehlgeschlagenen Start (Patch #24); Worker-Timeout verwirft nichts mehr; 200 ohne Token wird wiederholt |
| `feaa239924` | Alter, mit JWT-`sub` verschluesselter E2EE-Passwort-Blob wird beim Anlegen des Geraete-Secrets geloescht |
| `64234fd804`, `1200037530` | CLI `--parent`: einheitliches `:candidates`-Format; Pruefung vor jeder Aenderung |
| `bcc6ad8697` | Anker-Checks fuer Patches 10-24, drei falsche Zaehlwerte in `HYPHA_PATCHES.md` korrigiert |
| `c0209131c8` | CI: Lint, CLJS- und db-sync-Tests und Anker-Checks laufen jetzt auch auf `develop` und in PRs dorthin |
| `4bc038a4e5` | Capture: Zustellung und Inbox-Abgleich unter einem Tab-uebergreifenden Lock |
| `3c294392e0` | hypha-server: Konfiguration wird beim Start geprueft (verstuemmelter bcrypt-Hash, Zahlen, Booleans, JWT-TTL); `no-store` auf `/auth/*` und `/capture*`; abgelaufene Sessions werden entfernt; Test fuer `DB_SYNC_TRUST_FORWARDED_HEADERS` |
| `db56d58c08` | Logout behaelt noch nicht eingefuegte Captures |

## Offen, braucht eine Entscheidung

Stand 2026-12-04. Sechs der acht Punkte sind erledigt, zu den anderen
steht unten, was bleibt.

1. **Plugins laufen auf der Hypha-Origin.** Erledigt (`5c8e833a08`):
   Plugin-Assets kommen von einem eigenen Listener auf eigener Origin
   (`HYPHA_PLUGIN_PORT` bzw. `HYPHA_PLUGIN_ORIGIN`), die Proxies auf der
   App-Origin verlangen eine Session.
2. **Deployment-Defaults.** Erledigt (`1d12e3fa99`): Compose
   veroeffentlicht auf `127.0.0.1`, das Cookie ist `Secure`, sobald der
   Issuer `https://` ist.
3. **Login ohne Begrenzung.** Erledigt (`4a6951fe43`), Entscheidung:
   globales Limit. Eine Pruefung gleichzeitig; nach fuenf falschen Codes in
   Folge sperrt jeder weitere alle Versuche (1 s, verdoppelnd bis 60 s);
   ein richtiger Code oder 15 min Ruhe setzen zurueck. Ein Limit pro
   Adresse wurde verworfen: bei einem einzigen Zugangscode ohne Benutzernamen
   umgeht man es durch Adresswechsel, und hinter dem Reverse-Proxy haben alle
   Clients dieselbe Adresse. Preis: wer dauernd falsche Codes schickt,
   haelt den Login gesperrt. Angemeldete Geraete sind nicht betroffen.
4. **JWT-Laufzeit 30 Tage**, nicht widerrufbar. Teilweise: der
   Signaturschluessel liegt jetzt im Datenverzeichnis (`5f66ca2d6e`), ein
   Neustart entwertet keine Tokens mehr. Widerrufen lassen sich alle Tokens
   auf einmal (`data/signing-key.json` loeschen und neu starten), ein
   einzelnes nicht. Die Laufzeit ist unveraendert; kuerzer bricht weiter den
   CLI-/MCP-Sync-Daemon, der sein Token nicht erneuert.
5. **Upstream-Rueckstand.** Erledigt mit dem Sync vom 2026-12
   (`2586d217b9`).
6. **"Verbinden" waehrend des Downloads.** Neu geprueft und behoben
   (`79260b5fdb`), siehe Runde 3.
7. **WebSocket-Socket-Leak.** Erledigt (`d3136ecc7d`): ein Guard vor dem
   Proxy beantwortet und schliesst Upgrades, die niemand bedient.
8. **`bin/hypha-mcp`** mit Hostname und Graph-Namen als Defaults. Erledigt
   (`1b6066f1e7`): Server-URL und Graph kommen aus der Umgebung.

# Runde 3 (2026-12-04): Nachpruefung nach dem Upstream-Sync

Durchgesehen: die Commits des Tages, das Image `v0.2.2.0`, `hypha-server`
und die beiden offenen Punkte "Verbinden" und Sync-Checksumme.
`hypha-server`-Tests (112), `bb dev:lint-and-test` und die Tests von
`deps/db-sync` (277) sind im Dev-Container gruen, die Playwright-Suite von
`hypha-server` (19) auf dem Host. Am gebauten Image geprueft: Groesse, Start als Benutzer `node` mit
root-eigenen App-Dateien, Login, Graphliste, REST-API, Token ueber einen
Neustart hinweg, und der "Verbinden"-Ablauf im Browser (siehe unten).

## Behoben (lokale Commits, nicht gepusht)

| Commit | Was |
|---|---|
| `5f66ca2d6e` | hypha-server: Signaturschluessel bleibt ueber Neustarts erhalten. Vorher entwertete jeder Neustart alle JWTs, und offene Tabs merkten es nicht (Erneuerung und Sync-Reconnect pruefen nur `exp`): Sync stand bis zum Neuladen der Seite. Am Image nachgestellt: altes Token nach Neustart 401 (`v0.2.2.0`) bzw. 200 (neu) |
| `4a6951fe43` | hypha-server: Begrenzung der Login-Versuche (Punkt 3 oben); der Login-Dialog nennt die Wartezeit |
| `06c49d9cd7` | Image: `chown -R` ueber `/opt/hypha` schrieb alle App-Dateien in eine zweite Schicht (294 MB). Image 505 MB statt 799 MB |
| `b0b329aa1c` | `bin/hypha-build` installiert immer mit `--frozen-lockfile`; die Bedingung hing an `packages/ui/node_modules`, das es nicht mehr gibt, und griff in keinem frischen Checkout |
| `22571c4d24` | CI: der Container-Smoke prueft die REST-API (`/openapi.json`, Tokenliste mit Hypha-Token); die Schema-Version im Release-Text wird aus `schema.cljs` gelesen |
| `79260b5fdb` | "Verbinden": Sync startet nur fuer einen Graphen, der die ID des gleichnamigen Remote-Graphen traegt (Patch #27); Knopf in der Kopfleiste statt des nie sichtbaren Banners; Dialog ohne X und offen unter der E2EE-Passwortabfrage |
| `d0db75f60c` | "Verbinden": nach einem Abbruch, der die lokale DB schon ersetzt hatte, wird der Graph geschlossen statt weiter den alten Inhalt zu zeigen |
| `be0a95d423` | Sync-Checksumme: grosse Titel und Papierkorb zaehlen auf Client und Server gleich, die Formel hat eine Version (Patch #28) |
| `9b1dc85545` | Papierkorb: der lokale Abgleich loescht nichts mehr, worauf ein lebender Block noch verweist (Patch #29) |

## "Verbinden" im Einzelnen

Der Befund aus Runde 2 hat sich bestaetigt, in Teilen staerker:

- Der Banner war in jedem Zustand toter Code, nicht nur nach dem Laden der
  Remote-Liste: `combine-local-&-remote-graphs` fuehrt gleichnamige
  Eintraege zu einer als remote markierten Zeile zusammen. Dieselbe
  Zusammenfuehrung blendet den Upload-Knopf aus, der Dialog war also gar
  nicht mehr erreichbar. Der Graph sah aus wie der Cloud-Graph und
  synchronisierte nicht.
- `Invalid local tx` tritt nicht mehr auf: Upstream ueberspringt den Start
  ohne `local-tx` still (`:client-op-not-ready`). Die Bindung per Name
  blieb aber, der Worker schrieb die Remote-ID in die lokalen Client-Ops.
  Ein fuer Sync angelegter Graph, dessen Remote-Anlage fehlschlug (offline
  angelegt, `local-tx` 0), haette sich mit dem fremden Graphen verbunden.
- Der Dialog blockiert den Editor, liess sich waehrend der Uebernahme aber
  ueber das X schliessen und wurde bei verschluesselten Graphen von der
  Passwortabfrage geschlossen.

Im Browser gegen das gebaute Image durchgespielt (Headless-Chromium, zwei
getrennte Profile als zwei Geraete, echter Adapter): Geraet B legt lokal
"foo" an, Geraet A legt "foo" mit Sync an, B laedt neu. Vor der Korrektur
zeigte B nichts an, weder Sync-Anzeige noch Upload- oder Verbinden-Knopf.
Jetzt: Knopf in der Kopfleiste, kein Sync-WebSocket fuer den ungebundenen
Graphen, Dialog ohne X, Escape schliesst ihn nicht, nach "Lokale Kopie
ersetzen" laeuft der Sync gegen die Remote-ID und der Knopf ist weg; auf
Geraet A startet der Sync wie vorher. Nicht im Browser geprueft ist der
verschluesselte Fall (Passwortabfrage waehrend der Uebernahme); dafuer gibt
es nur den Test in `frontend.handler.events.rtc-test`.

Nachgezogen (`d0db75f60c`): bricht der Download ab, nachdem der Worker die
lokale DB schon ersetzt hat (sein Fehler nennt die Stufe, ab
`:prepare-import`), wird der Rest entfernt, der Graph im Fenster geschlossen
und die Graphliste geoeffnet; die Meldung sagt, dass die lokale Kopie weg ist
und der Remote-Graph dort heruntergeladen werden kann. Vorher zeigte das
Fenster den alten Inhalt weiter, bearbeitbar, ueber einer leeren oder
halb importierten DB. Ein Abbruch vor dieser Stufe laesst den lokalen
Graphen wie er war. Per Test geprueft, nicht im Browser.

# Sync-Checksumme (Patch #28)

Urspruenglich als ToDo vom 2026-11-15: Daemon, Server gespeichert und Server
neu berechnet lieferten drei verschiedene Werte, ohne dass Daten fehlten.
Am 2026-12-04 am Code nachgeprueft und die Formel angepasst. Es fehlt die
Pruefung am echten Graphen.

## Was geaendert ist

1. **Ausgelagerte Titel.** Ein Titel ueber 4096 UTF-8-Bytes zaehlt auf
   beiden Seiten als leer. Der Server haelt dafuer nur den Platzhalter, jeder
   Client den Volltext. Der fruehere Vorschlag, das `large-title-object` zu
   hashen, ging nicht: der hochladende Client bekommt dieses Datom nie.
2. **Papierkorb.** Was im Papierkorb liegt, zaehlt auf keiner Seite, egal ob
   der Client ihn schon geleert hat. `deleted-at` steht nur an der Wurzel;
   ausgenommen ist deshalb alles, was ueber `:block/parent`, `:block/page`
   oder `:logseq.property/view-for` an einer Wurzel haengt: der Teilbaum
   eines Blocks, die Bloecke und Unterseiten einer Seite, und die Ansichten
   dazu (die damals gezaehlten View-Bloecke). Nichts wird geloescht.
3. **Gespeichert ungleich neu berechnet.** Eine Ursache war Punkt 1: beim
   Snapshot-Upload uebernahm der Server die Checksumme des Clients
   (Volltext), seine eigenen Zeilen trugen Platzhalter. Die Formel hat jetzt
   eine Version, die neben dem Wert gespeichert wird. Ein Wert ohne oder mit
   anderer Version wird einmal neu berechnet: auf dem Server beim Oeffnen des
   Graphen und vor der naechsten Fortschreibung, auf dem Client beim Oeffnen.
   Der gespeicherte Serverwert muss also nicht von Hand zurueckgesetzt
   werden; das erste Oeffnen jedes Graphen nach dem Update rechnet einmal
   voll.

Getestet: Loeschen, Leeren des Papierkorbs und Wiederherstellen mit den
echten Outliner-Funktionen, nach jeder Transaktion "fortgeschrieben =
neu berechnet", Serverstand (behaelt alles) gegen Clientstand (geleert);
das erneute Oeffnen eines Graphen mit altem Wert in einer echten
SQLite-Datenbank;
`deps/db-sync` 277 Tests, Sync-Tests des Clients 256, alle gruen. Mit
abgeschalteten Regeln schlagen die neuen Tests fehl.

Am gebauten Image (`8114a57313`) geprueft: im laufenden Adapter einen
Graphen mit altem Wert ohne Version versehen, Server gestartet, Graph
geoeffnet; der Wert wurde durch die Neuberechnung ersetzt, Version 2, gleich
dem vorher fortgeschriebenen Wert. Der Release-Smoke und der Browser-Test
"Verbinden" (13/13) liefen gegen dasselbe Image gruen.

## Was bleibt

- **Pruefung am echten Graphen.** Nach dem Update auf Server und Geraeten:
  `thread-api/recompute-checksum-diagnostics` (liefert gespeichert, neu
  berechnet und remote getrennt) gegen
  `GET /sync/<graph-id>/checksum/diagnostics`, dazu
  `select key, value from sync_meta` in `data/graphs/<graph-id>/db.sqlite`
  (`checksum-version` muss 2 sein).
- **Verweise in den Papierkorb (Patch #29, behoben).** Das Leeren des
  Papierkorbs schrieb auf dem Client auch den Titel eines lebenden Blocks
  um, der auf etwas im Papierkorb verwies (aus dem Verweis wurde Text), und
  synchronisierte das nicht. Nachgestellt: Seite loeschen, waehrend ein
  Block anderswo auf einen ihrer Bloecke verweist; nach dem Leeren stand
  beim Client der Text, beim Server der Verweis, die Checksummen wichen ab.
  Jetzt bleibt eine Wurzel im Papierkorb, solange von ausserhalb noch auf
  sie verwiesen wird; der Verweis funktioniert weiter wie in den 30 Tagen
  davor. Von Hand endgueltig loeschen geht weiter und ist synchronisiert.
  Ein Geraet, das so eine Wurzel schon frueher geleert hat, traegt den
  umgeschriebenen Titel noch; die Diagnose zeigt solche Bloecke einzeln, sie
  stimmen wieder, sobald der Block bearbeitet wird.
- **Meldung im Release-Build.** Ein Unterschied wird weiter nur in
  Dev-/Test-Builds geloggt (`worker/sync/handle_message.cljs`,
  `dev-or-test?`). Das lohnt sich erst zu aendern, wenn die Pruefung am
  echten Graphen Gleichstand zeigt; vorher waere die Meldung dauerhaft falsch.
- Ob in der Fortschreibung des Servers darueber hinaus ein Fehler steckt
  (Upstream fuehrt einen ungeklaerten Fall in `docs/sync/failed-cases.md`),
  zeigt sich erst, wenn die Werte nach dem Update wieder auseinanderlaufen.

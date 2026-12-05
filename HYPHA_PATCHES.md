# HYPHA_PATCHES.md

Inventory of every line where Hypha modifies upstream Logseq code.

Order: chronological (oldest patch first).
Threshold: > 20 entries ⇒ architecture smell, refactor Hypha's interception
strategy. See `docs/hypha/phase-1-plan.md` section 8.4 for the full divergence
metrics that govern this file.

Each entry uses the same template (mandatory fields). When a patch breaks
during weekly upstream-sync, the detection grep is the first thing run; the
"Bei Bruch" instructions guide repair.

---

## Patch #1 — Login-Routing for Hypha mode

- **ID**: HYPHA-PATCH-001
- **Introduced**: Milestone M1 (Login-Spike), 2026-05-27
- **File**: `src/main/frontend/handler/events/ui.cljs`
- **Patch form**:
  ```clojure
  ;; ORIGINAL (~line 349)
  (defevent! :user/login [[_]]
    (if (mobile-util/native-platform?)
      (route-handler/redirect! {:to :user-login})
      (login/open-login-modal!)))

  ;; HYPHA
  (defevent! :user/login [[_]]
    (cond
      hypha-config/hypha-mode?
      (hypha-login/open-login-modal!)

      (mobile-util/native-platform?)
      (route-handler/redirect! {:to :user-login})

      :else
      (login/open-login-modal!)))
  ```
  plus two `:require` entries in the file header:
  `[frontend.hypha.config :as hypha-config]`,
  `[frontend.hypha.login :as hypha-login]`.
- **Line count**: +4 (one cond clause + if→cond restructuring) +2 requires
- **Upstream sync 2026-11**: upstream replaced the `events/handle`
  multimethod with `defevent!` registrations; the patch moved along unchanged.
- **Rationale**: In Hypha mode the access-code login modal must replace
  Cognito's Amplify-driven modal. All call sites that publish `:user/login`
  (`components/settings.cljs`, `components/header.cljs`, etc.) stay
  unmodified — the single dispatcher decides.
- **Additive alternatives considered**:
  - Multimethod override from a Hypha namespace: rejected (load-order
    fragility on hot-reload — first namespace loaded wins).
  - Patching every caller: rejected (4+ patches instead of 1).
  - Wrapping `:user/login` via an event hijack: rejected (more invasive,
    higher surface for upstream divergence).
- **Break signal — structural**:
  - `defevent! :user/login` is renamed, deleted, or moved
    to another file or split across files.
- **Break signal — semantic**:
  - Cond ordering changes; a new clause lands before `hypha-mode?` and
    overshadows it.
  - `:user/login` event is replaced by a new event schema upstream.
- **Detection**:
  - Structural, automatic:
    `rg -c 'defevent! :user/login' src/main/frontend/handler/events/ui.cljs`
    ⇒ `1`
  - Semantic, manual at triage: the first cond clause must read
    `hypha-config/hypha-mode?`.
- **On break**:
  - Structural → find the new dispatcher location, re-anchor the patch,
    update this file.
  - Semantic → fix cond ordering, or rebuild the modal opener atop the
    new event schema in `hypha-login`.

---

## Patch #2 — Hypha-init at app boot

- **ID**: HYPHA-PATCH-002
- **Introduced**: Milestone M1 (Login-Spike), 2026-05-27
- **File**: `src/main/frontend/handler.cljs`
- **Patch form**:
  ```clojure
  ;; ORIGINAL (~line 160, inside the app-init sequence)
  (user-handler/restore-tokens-from-localstorage)

  ;; HYPHA
  (user-handler/restore-tokens-from-localstorage)
  (when hypha-config/hypha-mode?
    (hypha-init/start!))
  ```
  plus two `:require` entries:
  `[frontend.hypha.config :as hypha-config]`,
  `[frontend.hypha.init :as hypha-init]`.
- **Line count**: +2 +2 requires
- **Rationale**: `hypha-init/start!` must run after `frontend.state` is
  initialised (which `restore-tokens-from-localstorage` does indirectly via
  `set-tokens!` even in the no-cached-tokens case) and before the first
  event publication. `start!` calls `GET /auth/session` and seeds the JWT
  into state, plus points the db-sync client at the Hypha origin via
  `localStorage.sync-server-url`.
- **Additive alternative considered**: `<script>` injection in `index.html`
  (0-patch variant) — rejected because it would have HTML and CLJS racing
  to manipulate the same state, with no clear ordering guarantee.
- **Break signal — structural**:
  - `restore-tokens-from-localstorage` is extracted out of `handler.cljs`
    or renamed.
- **Break signal — semantic**:
  - The init sequence is reordered upstream so that our
    `(when hypha-mode? (hypha-init/start!))` lands after the first event
    publication or before state initialisation.
- **Detection**:
  - Structural, automatic:
    `rg -c 'user-handler/restore-tokens-from-localstorage' src/main/frontend/handler.cljs`
    ⇒ `1`
  - Semantic, manual at triage: the Hypha block must sit directly after
    the `restore-tokens-from-localstorage` call.
- **On break**:
  - Structural → find the new init anchor, re-place the patch.
  - Semantic → fix position, or move the patch to a more stable init
    hook.

---

---

## Patch #3 — `logged-in?` Hypha-aware

- **ID**: HYPHA-PATCH-003
- **Introduced**: Milestone M9 (Phase 1.6 cross-device), 2026-05-27
- **File**: `src/main/frontend/handler/user.cljs`
- **Patch form**:
  ```clojure
  ;; ORIGINAL (~line 90)
  (defn logged-in? []
    (let [token (state/get-auth-refresh-token)]
      (when (string? token)
        (not (string/blank? token)))))

  ;; HYPHA
  (defn logged-in? []
    (if hypha-config/hypha-mode?
      (when-let [token (state/get-auth-id-token)]
        (and (string? token)
             (not (-> token parse-jwt-safe expired?))))
      (let [token (state/get-auth-refresh-token)]
        (when (string? token)
          (not (string/blank? token))))))
  ```
  plus one `:require`: `[frontend.hypha.config :as hypha-config]`.
- **Line count**: +6 (3-line if-branch + 1 require)
- **Rationale**: Hypha's auth model has no refresh-token. The HttpOnly
  session cookie is the long-lived material; the JWT lives in memory only
  and is re-minted on every boot via `GET /auth/session`. The original
  `logged-in?` returns `false` in every Hypha session and hides every
  upload-to-cloud UI entry point (toolbar cloud icon at
  `components/header.cljs:33`, All-graphs "Use sync (beta)" menu item at
  `components/repo.cljs:224-233`). In Hypha mode an unexpired `:auth/id-token`
  is the only proof of authentication that exists; use it.
- **Additive alternatives considered**:
  - Sentinel value: Hypha sets `:auth/refresh-token` to the literal string
    `"hypha-session"` to satisfy the existing predicate. Rejected — hacky,
    confuses any future reader who searches for refresh-token semantics.
  - Per-call-site Hypha-aware wrappers (replace every `logged-in?` use):
    rejected — 6+ call sites instead of 1, much higher upstream
    divergence.
  - Loosen `logged-in?` upstream-wide to accept either id-token or
    refresh-token: rejected — changes Cognito behavior, risks subtle
    regressions in the stock build.
- **Break signal — structural**:
  - `logged-in?` is renamed, deleted, or split out of `frontend.handler.user`.
- **Break signal — semantic**:
  - Hypha's id-token model changes (refresh-tokens get added later); the
    if-branch becomes misleading.
  - `parse-jwt-safe` or `expired?` get renamed.
- **Detection**:
  - Structural, automatic:
    `rg -c 'defn logged-in\?' src/main/frontend/handler/user.cljs`
    ⇒ `1`
  - Semantic, manual at triage: the function body's first form must be
    `(if hypha-config/hypha-mode? ...)`.
- **On break**:
  - Structural → find the new location of `logged-in?`, re-anchor.
  - Semantic → if a refresh-token model gets introduced to Hypha, drop
    the patch (the original predicate now works); else fix the
    branch.

---

## Patch #4 — Hypha defaults in `new-db-graph-inner`

- **ID**: HYPHA-PATCH-004
- **Introduced**: Milestone M9 (Phase 1.6 cross-device), 2026-05-27
- **File**: `src/main/frontend/components/repo.cljs`
- **Patch form**:
  ```clojure
  ;; ORIGINAL (~line 608)
  [creating-db? set-creating-db?] (hooks/use-state false)
  [cloud? set-cloud?] (hooks/use-state false)
  [graph-e2ee? set-graph-e2ee?] (hooks/use-state true)

  ;; HYPHA
  [creating-db? set-creating-db?] (hooks/use-state false)
  [cloud? set-cloud?] (hooks/use-state (boolean hypha-config/hypha-mode?))
  [graph-e2ee? set-graph-e2ee?] (hooks/use-state (not hypha-config/hypha-mode?))
  ```
  plus one `:require`: `[frontend.hypha.config :as hypha-config]`.
- **Line count**: +2 modified hook lines + 1 require
- **Rationale**: Stock Logseq's defaults (`cloud=off`, `e2ee=on`) reflect
  Logseq.com's public-service threat model. Hypha is a self-hosted
  personal-cloud appliance — the operator IS the user IS the trusted
  party. Flipping both defaults:
  - `cloud=on`: a new graph defaults to syncing to the user's own server.
    Without this, Phase 1.6's cross-device round-trip silently breaks for
    anyone who doesn't think to tick the box.
  - `e2ee=off`: `encrypted_private_key` is password-encrypted (PBKDF2+AES,
    `common/crypt.cljs:87-148`). The user would need to type the same
    password on every device for cross-device decryption to work — an
    extra UX layer that defeats "Personal Cloud, just works". Default-off
    sidesteps that completely; users who explicitly want E2EE retain the
    capability via the manually-tickable checkbox.
  Both checkboxes remain user-toggleable; this changes only the initial
  value.
- **Additive alternatives considered**:
  - Auto-migration of all local graphs on first login: rejected — collides
    with multi-user-design (U23 in Phase 2 plan).
  - Hide the e2ee checkbox in Hypha: rejected — loses opt-in path.
  - Hypha-side override via a `use-effect!`-set-cloud?-true: rejected —
    would render the checkbox briefly in the wrong state, plus
    introduces a render-time race.
- **Break signal — structural**:
  - `new-db-graph-inner` is renamed, deleted, or extracted from
    `frontend.components.repo`.
  - The `cloud?` / `graph-e2ee?` hook names change.
- **Break signal — semantic**:
  - Stock Logseq flips its own defaults (e.g., upstream goes to
    `cloud=true` default); the patch becomes redundant but harmless.
  - A third encryption-mode hook gets introduced; we should evaluate.
- **Detection**:
  - Structural, automatic:
    `rg -c '(rum|hsx)/defc new-db-graph-inner' src/main/frontend/components/repo.cljs`
    ⇒ `1` (upstream migrated the component from `rum/defc` to `hsx/defc`;
    the anchor tolerates either framework form).
  - Semantic, manual at triage: the `cloud?` and `graph-e2ee?` initial
    values must read `hypha-config/hypha-mode?`.
- **On break**:
  - Structural → re-anchor the patch in the new component location.
  - Semantic → reconcile defaults with whatever upstream landed; if
    upstream now defaults `cloud=on`, drop the cloud branch and only
    keep `graph-e2ee?` override.

---

---

## Patch #5 — db-sync snapshot-stream-url respects X-Forwarded-Host

- **ID**: HYPHA-PATCH-005
- **Introduced**: Milestone M9.5 (Phase 1.6 V10 reverse-proxy-origin-leak fix), 2026-05-28
- **File**: `deps/db-sync/src/logseq/db_sync/worker/handler/sync.cljs`
- **Patch form**:
  ```clojure
  ;; ORIGINAL
  (defn- snapshot-stream-url [request graph-id]
    (let [url (js/URL. (.-url request))]
      (str (.-origin url) "/sync/" graph-id "/snapshot/stream")))

  ;; HYPHA
  (defn- snapshot-stream-url
    "... reverse-proxy-aware ..."
    [^js self request graph-id]
    (let [url (js/URL. (.-url request))
          headers (when (trust-forwarded-headers? self)
                    (.-headers request))
          forwarded-host (first-forwarded-value headers "x-forwarded-host")
          forwarded-proto (first-forwarded-value headers "x-forwarded-proto")
          origin (if forwarded-host
                   (str (or forwarded-proto "http") "://" forwarded-host)
                   (.-origin url))]
      (str origin "/sync/" graph-id "/snapshot/stream")))
  ```
  plus the helpers `trust-forwarded-headers?` (env flag
  `DB_SYNC_TRUST_FORWARDED_HEADERS`) and `first-forwarded-value` (first
  entry of a comma-separated header), and a 3-line pass-through of the
  flag in `deps/db-sync/src/logseq/db_sync/node/graph.cljs`
  (`env-object`).
- **Hardened**: 2026-11 — the headers used to be honoured from any
  request and taken whole. Now they count only when the deployment sets
  `DB_SYNC_TRUST_FORWARDED_HEADERS` (hypha-server's db-sync runner
  always does; a bare node adapter or Cloudflare Worker does not), and
  with a proxy chain (`host-a, host-b`) only the first, client-facing
  entry is used.
- **Line count**: ~+35 (helpers, docstrings, flag pass-through)
- **Upstream sync 2026-12**: upstream fixed the same failure on the
  client. `snapshot-stream-request-url` in
  `src/main/frontend/worker/sync/download.cljs` now requests the stream
  from the base the client already reached whenever the returned URL has
  the stream path, and the node platform reads `X-Forwarded-Proto`.
  Clients built from this sync on no longer depend on this patch. It
  stays for now so a tab that still runs an older bundle after a server
  upgrade keeps downloading. Drop candidate at the next sync.
- **Rationale**: When db-sync runs behind hypha-server's reverse proxy,
  the request URL the adapter sees has the internal loopback host
  (`http://127.0.0.1:8787`). Using `request.url.origin` for embedded URLs
  in JSON responses (here: the `url` field of GET /sync/<id>/snapshot/download
  pointing at the follow-up /snapshot/stream fetch) makes the browser
  attempt to reach the loopback host, which fails with `TypeError: Failed
  to fetch`. This is a standard reverse-proxy pattern — the proxy sets
  `X-Forwarded-Host` + `X-Forwarded-Proto`, the downstream service uses
  them to reconstruct the public-facing URL.
- **Companion change (NOT a patch)**:
  `hypha-server/src/proxy.ts` injects these headers on every proxied path
  (rewriteRequestHeaders hook), and `hypha-server/src/db-sync-runner.ts`
  spawns the adapter with `DB_SYNC_TRUST_FORWARDED_HEADERS=true`. Counts
  as Hypha-server-own code, not an upstream patch.
- **Additive alternatives considered**:
  - Modify the response body in `hypha-server` proxy with a JSON-rewrite
    hook: rejected — fragile (depends on exact response shape) and
    invasive (would need to parse + rewrite + re-serialize every response
    body that might contain URLs).
  - Make all proxied URLs relative on the db-sync side: rejected — many
    other downstream consumers (Cloudflare Worker deployments, electron
    apps) rely on absolute URLs.
  - Submit this as an upstream Logseq PR and remove the patch: ideal
    long-term, queued as a future contribution.
- **Break signal — structural**:
  - `snapshot-stream-url` is renamed, moved out of
    `logseq.db-sync.worker.handler.sync`, or has its signature changed.
- **Break signal — semantic**:
  - Logseq adds other places that build embedded URLs from
    `request.url.origin`. Those will silently break self-hosted setups
    too (and we'll need to extend the same forwarded-host pattern).
- **Detection**:
  - Structural, automatic:
    `rg -c 'defn- snapshot-stream-url' deps/db-sync/src/logseq/db_sync/worker/handler/sync.cljs`
    ⇒ `1`
  - Semantic, manual at triage: the function body must read
    `x-forwarded-host` from `.headers`, gated by
    `trust-forwarded-headers?`.
  - Regression guard:
    `snapshot-download-url-uses-forwarded-headers-only-when-trusted-test`
    in `deps/db-sync/test/logseq/db_sync/worker_handler_sync_test.cljs`.
- **On break**:
  - Structural → find the new URL-building location, re-anchor.
  - Semantic → re-apply the X-Forwarded-Host respect logic.

---

---

## Patch #6 — Schema completeness for `:logseq.property.sync/large-title-object`

- **ID**: HYPHA-PATCH-006
- **Introduced**: Milestone M11 (Phase 1.6 cross-device snapshot-import schema fix), 2026-05-28
- **Files**:
  - `deps/db/src/logseq/db/frontend/schema.cljs`
  - `deps/db/src/logseq/db/frontend/malli_schema.cljs`
  - `src/main/frontend/worker/sync/large_title.cljs` (since 2026-11, see
    "Extended" below)
- **Extended**: 2026-11 — marking the attribute `:db/index true` does not
  reindex. A graph that already held large-title-object datoms keeps them
  out of `:avet`, so `find-large-title-object-eid` and
  `rehydrate-large-titles-from-db!` found nothing there. Both walk every
  datom of the attribute anyway, so they now read `:aevt` through
  `large-title-object-datoms`:
  ```clojure
  ;; ORIGINAL (two call sites)
  (d/datoms db :avet large-title-object-attr)
  ;; HYPHA
  (d/datoms db :aevt large-title-object-attr)
  ```
  This was chosen over a versioned migration that re-transacts the
  datoms: a Hypha-only entry in
  `frontend.worker.db.migrate/schema-version->updates` would take the
  minor version upstream uses next, and graphs already on it would skip
  upstream's migration. Regression guard:
  `large-title-lookups-find-datoms-that-predate-the-index-test` in
  `frontend.worker.sync.large-title-test`. The schema entry stays, so an
  upstream `:avet` read of the attribute cannot throw.
- **Patch form** (two-piece, semantically one patch — both files must move
  in lockstep to keep the db-sync adapter's symmetry check happy):

  In `schema.cljs`, add to the `(def schema ...)` map:
  ```clojure
  :logseq.property.sync/large-title-object {:db/index true}
  ```

  In `malli_schema.cljs`, extend `page-or-block-attrs`:
  ```clojure
  [:logseq.property.sync/large-title-object {:optional true} :map]
  ```
- **Line count**: ~10 (including the explanatory comments — both files
  reference the cross-device-V10 diagnosis in phase-1.6-cross-device.md
  for context).
- **Rationale**: `worker/sync/large_title.cljs` lines 51 + 259 call
  `(d/datoms db :avet :logseq.property.sync/large-title-object)`, which
  Datascript only allows when the attribute is marked `:db/index true`.
  The static Datascript schema didn't declare it. Without this patch,
  the snapshot-import path in `worker/sync/download.cljs/complete-datoms-import!`
  → `rehydrate-large-titles-from-db!` throws ("should be marked as
  :db/index true"), which the parent catches and logs as
  `:rehydrate-large-title-failed`, but downstream the UI is left in the
  "Wird heruntergeladen..." (downloading...) state. The Malli companion
  declaration is needed because the db-sync node-adapter performs a
  startup symmetry check between the Datascript schema and the Malli
  entity schemas; declaring `large-title-object` in Datascript without
  declaring it in Malli would make the adapter refuse to start.
- **Additive alternatives considered**:
  - Patch only the frontend caller (use `:eavt` + filter): rejected —
    O(N) iteration over the whole DB on every snapshot import is a
    real performance regression, and the same workaround would be
    needed if upstream Logseq ever invents another `:avet` consumer for
    this attribute.
  - Skip the call entirely with a `(try ... (catch))`: rejected —
    silently swallows future schema problems and leaves large-title
    object reconstruction half-broken.
  - Submit this to upstream Logseq as a bugfix PR and drop the patch:
    ideal long-term — when Logseq accepts it, this entry can be removed.
- **Break signal — structural**:
  - The `schema` def in `deps/db/.../schema.cljs` is renamed, moved,
    or restructured.
  - The `page-or-block-attrs` def in `malli_schema.cljs` is renamed or
    restructured.
- **Break signal — semantic**:
  - Logseq accepts the upstream fix → both lines become duplicate
    declarations.
  - The attribute is renamed or removed from upstream's built-in
    properties.
- **Detection**:
  - Structural, automatic:
    `rg -c ':logseq.property.sync/large-title-object' deps/db/src/logseq/db/frontend/schema.cljs`
    ⇒ `1`
    `rg -c ':logseq.property.sync/large-title-object' deps/db/src/logseq/db/frontend/malli_schema.cljs`
    ⇒ `1`
  - Semantic, manual at triage: both occurrences must be in the
    expected `def` (schema vs. page-or-block-attrs).
- **On break**:
  - Structural → re-anchor in whatever the new schema-map location is.
  - Semantic upstream-merged → remove both lines, leave a TODO breadcrumb
    referencing this entry's history.

---

## Patch #7 — Surface cloud-upload failures as a user notification

- **ID**: HYPHA-PATCH-007
- **Introduced**: Phase 1.6.2 (post-V10 user-visibility fix), 2026-05-28
- **File**: `src/main/frontend/handler/db_based/sync.cljs`
- **Patch form**:
  ```clojure
  ;; ORIGINAL (~line 407)
  (defn <rtc-upload-graph!
    [repo _graph-e2ee?]
    (if-let [operation (active-graph-operation)]
      (reject-graph-operation-in-progress :upload operation)
      (do
        (state/set-state! :rtc/uploading? true)
        (-> (p/let [_ (state/<invoke-db-worker :thread-api/db-sync-upload-graph repo)
                    _ (<get-remote-graphs)
                    _ (state/set-state! :rtc/uploading? false)
                    _ (<rtc-start! repo)]
              true)
            (p/finally
              (fn []
                (state/set-state! :rtc/uploading? false)))))))

  ;; HYPHA — adds a p/catch between the p/let and p/finally that logs
  ;; the failure under :db-sync/upload-graph-failed and surfaces it
  ;; as a notification using (t :graph/upload-failed <ex-message>).
  ```
- **Line count**: +10 (the p/catch block plus a 7-line explanatory comment
  block above it).
- **Rationale**: Stock Logseq's chain pairs p/let with p/finally only,
  no p/catch. Every rejection (worker → `:db-sync/missing-datascript-conn`,
  server → 4xx, e2ee preflight, network down, …) propagates as
  "Uncaught (in promise)" — visible only when DevTools is open. The
  spinner clears via p/finally, so the UI looks identical to success.
  Phase 1.6 V10 surfaced this as the cause of "Cloud icon clicked,
  spinner blinked, nothing synced" reports: server-side flow worked,
  but the per-user diagnosis path was silent.

  This patch adds the missing p/catch step: logs the failure under a
  structured glogi keyword and shows a single-line notification using
  the new `:graph/upload-failed` translation key. Re-rejects so any
  upstream caller still sees the rejection.

- **Companion change (NOT a patch)**:
  `src/resources/dicts/en.edn` + `src/resources/dicts/zh-cn.edn` gain
  `:graph/upload-failed "Cloud upload failed: {1}"` (i18n source plus
  zh-CN translation per `.agents/skills/logseq-i18n` mandatory locale
  policy). The key is reused only by this notification; lives between
  `:graph/updated-switching` and `:graph/upload-local-confirm-desc`.

- **Additive alternatives considered**:
  - Hypha-side wrapper that intercepts `<rtc-upload-graph!`: rejected
    — clean intercept point would still need to call the upstream
    function, which produces the same uncaught-rejection problem.
  - Worker-side notification: rejected — workers cannot dispatch UI
    notifications without round-tripping through the main thread, and
    the chain crosses both worker and frontend rejects (worker error,
    network error, e2ee setup error). The frontend catch covers them
    all uniformly.
  - Submit this to upstream Logseq as a UX bug: ideal long-term — when
    accepted upstream, this entry can be removed and the i18n key
    refactored to upstream's preferred location.

- **Break signal — structural**:
  - `<rtc-upload-graph!` is renamed, deleted, or its body is rewritten
    such that the p/let → p/finally pair no longer surrounds the worker
    invocation.
  - `notification/show!` API changes signature, or `frontend.context.i18n/t`
    moves.

- **Break signal — semantic**:
  - Upstream adds its own p/catch with a different notification — both
    would fire on the same error.
  - `:graph/upload-failed` is reused for a different message elsewhere
    (track via `bb lang:validate-translations` unused-key check).

- **Detection**:
  - Structural, automatic:
    `rg -c ':db-sync/upload-graph-failed' src/main/frontend/handler/db_based/sync.cljs`
    ⇒ `1`
  - Semantic, manual at triage: the p/catch must call both
    `log/error` and `notification/show!`, and must re-reject so
    downstream `p/finally` still runs.

- **On break**:
  - Structural → re-anchor on the new shape of `<rtc-upload-graph!`.
  - Semantic upstream-merged → remove the patch and the dict entries.

---

## Patch #8 — Hypha-aware default for unset `graph-e2ee?` in the worker

- **ID**: HYPHA-PATCH-008
- **Introduced**: Phase 1.6.2 (companion to V10 import-then-upload diagnosis), 2026-05-28
- **Relocated**: 2026-05-29 — moved from `crypt.cljs/graph-e2ee?` into
  `upload.cljs/normalize-graph-e2ee?` so the patch sits at the actual
  `nil → true` coercion site and `graph-e2ee?` stays a pure kv passthrough.
  This keeps upstream's `graph-e2ee-preserves-nil-kv-value-test` and
  `graph-e2ee-preserves-false-kv-value-test` (added by upstream commit
  `36ae802983`) green; the earlier form changed `graph-e2ee?`'s return
  value and broke both.
- **File**: `src/main/frontend/worker/sync/upload.cljs`
- **Patch form**:
  ```clojure
  ;; ORIGINAL (~line 216)
  (defn- normalize-graph-e2ee?
    [graph-e2ee?]
    (if (nil? graph-e2ee?)
      true
      (true? graph-e2ee?)))

  ;; HYPHA
  (defn- normalize-graph-e2ee?
    [graph-e2ee?]
    (true? graph-e2ee?))
  ```
  The frontend twin `normalize-graph-e2ee?` in
  `src/main/frontend/handler/db_based/sync.cljs` has the same form.
- **Simplified**: 2026-11 — until then the nil default read
  `(not (seq (:http-base @worker-state/*db-sync-config)))`, meant as
  "self-hosted ⇒ false, Logseq.com ⇒ true". `:http-base` is always set
  (it defaults to the Logseq.com API base), so that was always `false`.
  Hypha never runs without a hypha-server, so the patch now says so
  directly. The frontend twin still defaulted nil to `true` and was
  aligned.
- **Line count**: -3 logic lines plus a 6-line explanatory comment, in
  both files. `crypt.cljs/graph-e2ee?` is left untouched at its upstream
  definition.
- **Rationale**: Stock Logseq's `graph-e2ee?` returns `nil` for graphs
  with no explicit `:logseq.kv/graph-rtc-e2ee?` setting. Every consumer
  in `worker/sync/{upload,assets,apply_txs,handle_message}.cljs` treats
  `nil` as truthy via `normalize-graph-e2ee?` or boolean coercion, so
  the effective default is **e2ee=true**.

  Phase 1.6 M9.3 (Patch #4) reversed the default for **new graph
  creation** UI (`new-db-graph-inner`), but did NOT propagate the same
  reversal to:

  - **Imported file-graphs**: `frontend.components.imports/import-file-graph`
    creates a DB entity without setting `:logseq.kv/graph-rtc-e2ee?`,
    so the field stays nil, and `graph-e2ee?` returns nil → caller
    interprets as true → upload-path triggers `<preflight-upload-e2ee!`
    → which calls `<load-user-rsa-key-material` → which calls
    `<decrypt-private-key` → which calls `ldb/read-transit-str` on the
    raw key blob → fails with "JSON.parse: unexpected character at line 1
    column 1" when the server's stored key isn't transit-encoded.

  - **Older graphs created before M9.3**: same nil default, same failure.

  This patch makes the upload path's `normalize-graph-e2ee?` default
  unset state to **false** (no e2ee). This is identical in shape to
  M9.3's UI default reversal, just propagated through the upload-path
  fallback. `graph-e2ee?` itself remains the upstream pure
  passthrough; the truthiness consumers (`<ensure-graph-aes-key`,
  `<grant-graph-access!`, assets, apply-txs, handle-message) already treat
  its `nil` as falsy (skip e2ee), so only the upload preflight needed the
  hypha default.

  Net effect on Hypha:
  - Newly-created via UI: M9.3 sets explicit value → unchanged.
  - Imported via folder: nil → false → upload skips e2ee entirely →
    fixes Phase 1.6 V10 user story.
  - Older graphs: nil → false → upload skips e2ee → user can opt back
    in via Settings if desired.

  Net effect on Logseq.com: a Hypha build pointed at Logseq.com would
  upload unset graphs without e2ee. Not a supported setup.

- **Companion change (NOT a patch)**: none. This is a single-file
  worker-internal change.

- **Additive alternatives considered**:
  - Patch `<rtc-upload-graph!` to pass the user-confirmed `graph-e2ee?`
    through to the worker via `:thread-api/db-sync-upload-graph`:
    rejected — the parameter is currently `_graph-e2ee?` (underscored,
    unused) in upstream, suggesting Logseq intended to do this but
    didn't. Plumbing through the parameter would change the thread-api
    signature and ripple to every caller; one-line worker default is
    cleaner.
  - Patch `frontend.components.repo/graph-e2ee-enabled?` to default
    false in Hypha mode: rejected — that function's result is
    consumed by `upload-local-graph-with-confirm!` but then thrown away
    by `<rtc-upload-graph!`'s unused `_graph-e2ee?` parameter, so
    patching it has no runtime effect.
  - Set the DB KV `:logseq.kv/graph-rtc-e2ee?` explicitly to false
    during import: rejected — would require a separate migration for
    pre-existing graphs and would silently change semantics; better to
    keep the database honest and patch the consumer.
  - Submit this as an upstream Logseq fix: ideal long-term — when
    Logseq accepts a config-driven e2ee default, this entry can be
    removed.

- **Break signal — structural**:
  - `normalize-graph-e2ee?` is renamed, moved out of
    `worker/sync/upload.cljs`, or stops gating the `<preflight-upload-e2ee!`
    call.

- **Break signal — semantic**:
  - Upstream Logseq changes `normalize-graph-e2ee?` so nil no longer maps
    to true on its own. Then this patch becomes redundant — verify the
    upload preflight still skips e2ee for imported graphs in Hypha mode.
  - Logseq introduces a new e2ee-default semantic where unset means
    "ask the user" (UI prompt). Then the upload fallback should defer
    to that UI flow rather than silently defaulting.

- **Detection**:
  - Structural, automatic:
    `rg -c 'HYPHA-PATCH-008' src/main/frontend/worker/sync/upload.cljs`
    ⇒ `1`
  - Semantic, manual at triage: `normalize-graph-e2ee?` must map nil to
    false, in the worker and in the frontend handler.
  - Regression guard: upstream's `graph-e2ee-preserves-nil-kv-value-test`
    and `graph-e2ee-preserves-false-kv-value-test` in
    `crypt_test.cljs` must stay green (they assert `graph-e2ee?` purity).

- **On break**:
  - Structural rename → re-anchor on the new definition site.
  - Semantic upstream-merged → remove this patch and re-verify the
    import-then-upload V10 user story still works.

---

## Patch #9 — `local-uploadable-graph?` defends against stale repos-state

- **ID**: HYPHA-PATCH-009
- **Introduced**: Phase 1.6.2 follow-up (toolbar dual-cloud-icon fix), 2026-05-28
- **File**: `src/main/frontend/components/repo.cljs`
- **Patch form**:
  ```clojure
  ;; ORIGINAL (~line 34)
  (defn local-uploadable-graph?
    [{:keys [root remote?]}]
    (and (or root
             (mobile-util/native-platform?))
         (not remote?)
         (user-handler/logged-in?)
         (user-handler/rtc-group?)))

  ;; HYPHA — adds a `url` destructure and a defensive guard:
  ;; `(not (some #(= url (:url %)) (state/get-rtc-graphs)))`.
  ```
- **Line count**: +10 (1 line of guard logic + 1 destructure update + 8
  lines of explanatory comment).
- **Rationale**: Stock Logseq gates the toolbar's "manual cloud upload"
  icon (`components/header.cljs:469`) on
  `(repo/local-uploadable-graph? graph)`. That fn only looks at the
  `:remote?` flag in the repos-state. After a successful upload, the
  state propagation chain is:

  ```
  <rtc-upload-graph! → <get-remote-graphs → set-state! :rtc/graphs
                                         → repo-handler/refresh-repos!
                                         → state/set-repos! (with :remote? merged in)
  ```

  Empirically, the `:remote?` flag does NOT always end up true in the
  resulting repos-state. The diagnosis trail points at
  `combine-local-&-remote-graphs:107-134` where the merge depends on
  group-by `:url` matching across local-vs-remote and a
  `:GraphSchemaVersion` filter that can drop the remote entry. The
  symptom is two cloud icons rendered side-by-side: one with the
  green status dot from `rtc-indicator/indicator` (gated on
  `:rtc/graphs` membership + DB `:graph/rtc-uuid`, both of which ARE
  correct), and one plain cloud from `local-graph-sync-button` (gated
  on the stale `:remote? false`).

  Rather than chase the merge logic, this patch treats `:rtc/graphs`
  as the authoritative answer to "is this graph on the server?". If
  the server lists the graph by URL, hide the upload trigger. The
  worst case (false positive: stale rtc-graphs containing a server
  graph the user already deleted) still produces correct behavior:
  the upload button stays hidden, and the user has to use the
  Settings → Graphs flow to re-upload, which is the expected pattern.

- **Additive alternatives considered**:
  - Fix the merge in `combine-local-&-remote-graphs`: rejected for
    now — that fn is hot-path on every graph-list refresh and
    changes to the version-matched-merge logic risk other UX
    regressions. The defensive `local-uploadable-graph?` guard
    addresses the user-visible symptom in one place with no other
    rendering side effects.
  - Run `refresh-repos!` again after `<rtc-upload-graph!` resolves:
    rejected — that's exactly what `<get-remote-graphs` already
    does in the chain. The bug isn't a missing call; it's the
    merge result not propagating.
  - Submit as upstream Logseq bugfix PR: ideal long-term — the
    bug is universal (not Hypha-specific), so when accepted
    upstream this patch can be removed.

- **Break signal — structural**:
  - `local-uploadable-graph?` is renamed, deleted, or its destructure
    pattern changes such that the `:url` key is no longer accessible.
  - `state/get-rtc-graphs` is renamed or moves.

- **Break signal — semantic**:
  - Upstream tightens the `refresh-repos!` merge logic and the
    `:remote?` flag becomes reliable. This patch becomes redundant
    (no harm — the extra check just makes both gates evaluate the
    same answer).

- **Detection**:
  - Structural, automatic:
    `rg -c 'HYPHA-PATCH-009' src/main/frontend/components/repo.cljs`
    ⇒ `1`
  - Semantic, manual at triage: the guard must reference
    `state/get-rtc-graphs` and be inside the `(and …)` of
    `local-uploadable-graph?`.

- **On break**:
  - Structural → re-anchor on the new shape of `local-uploadable-graph?`.
  - Semantic upstream-merged → remove the patch and re-verify the
    "two cloud icons" symptom is gone.

---

## Patch #10 — e2ee-password persistence works without a refresh-token

- **ID**: HYPHA-PATCH-010
- **Introduced**: Phase 1.6.2 follow-up (cross-device upload on a fresh
  origin behind a reverse proxy), 2026-05-29
- **File**: `src/main/frontend/worker/sync/crypt.cljs`
- **Patch form**:
  ```clojure
  ;; ADDED — secret material for the locally-persisted e2ee password.
  (defn- <password-persistence-secret
    [refresh-token]
    (let [platform' (platform/current)]
      (cond
        (seq refresh-token) (p/resolved refresh-token)
        (browser-runtime? platform') (<device-secret platform')
        :else (p/resolved nil))))

  ;; <device-secret: 32 random bytes (hex), created on first use and kept
  ;; in the platform secret store under "hypha-e2ee-device-secret".

  (defn- ensure-password-persistence-secret!
    [secret]
    (when-not (seq secret)
      (fail-missing-e2ee-password! {:reason :missing-refresh-token
                                    :hint "Run logseq login first."})))

  ;; <save-e2ee-password / <read-e2ee-password-text /
  ;; <decrypt-e2ee-password-text / <read-e2ee-password / <decrypt-in-headless
  ;; now resolve the refresh-token to `secret` via <password-persistence-secret
  ;; and use it for encrypt/decrypt instead of the raw refresh-token.
  ```
- **Line count**: +~35 (helpers + comment; call sites swap
  `refresh-token` → `secret`). `ensure-refresh-token!` is kept for the
  node auth-file path only.
- **Reworked**: 2026-11 — the browser fallback used to be the JWT `sub`
  (user-id). That is not a secret: it is in every token and known to the
  server, so the stored password was only obfuscated. The fallback is
  now a random secret generated once per browser profile. A password
  persisted under the old user-id key no longer decrypts; the headless
  attempt fails and the interactive path asks for the e2ee password once
  and saves it under the device secret. No compatibility read of the old
  format.
- **Upstream sync 2026-12**: upstream turned `e2ee-password-secret-key`
  from a constant into a function of the platform (Electron stores under
  its own key). `<device-secret` deletes the pre-device-secret password
  under `(e2ee-password-secret-key platform')`. The merge was clean and
  left the old value form in place, which deleted nothing; only
  `read-e2ee-password-drops-a-password-stored-before-the-device-secret-test`
  caught it.
- **Rationale**: Stock Logseq persists the e2ee password encrypted with
  the OAuth **refresh-token** as the symmetric key (so the password
  survives reboots without re-entry). Hypha's auth model has **no
  refresh-token** (Patch #3) — auth is an HttpOnly cookie session whose
  JWT is re-minted on every boot. Every e2ee-password save/read path
  therefore hit `ensure-refresh-token!` and failed with
  `:reason :missing-refresh-token`, surfacing to the user as
  `Cloud upload failed: missing-e2ee-password`. The failure fired
  **before** the entered password could take effect, so even typing a
  password could not unblock sync. The bug only manifests on a fresh
  origin (e.g. first login through a reverse proxy) where no user
  RSA-keypair exists in that origin's IndexedDB yet, forcing the
  generate path that needs to persist a password.

  This patch resolves the persistence secret through
  `<password-persistence-secret`: the refresh-token when present (stock
  Logseq, CLI), else — **only in browser runtime** — a random secret
  stored in this browser profile. It survives reboots, so the saved
  password re-decrypts correctly. The user still chooses and enters the
  password; only the symmetric key wrapping the *stored* password
  changes from refresh-token to device secret.

  Net effect:
  - Hypha browser: password save/read works; entered once per device,
    survives reboots.
  - Stock Logseq / CLI: `(seq refresh-token)` is true → unchanged.
  - Node/CLI without refresh-token: `browser-runtime?` is false → no
    fallback → still fails as before (auth-file is the source of truth).

- **Security note**: The device secret sits in the same origin storage
  (IndexedDB) as the encrypted password. It keeps the stored password
  from being decrypted with public information (the user-id), but not
  from code or a person with access to this browser profile's storage.
  The password itself remains the secret protecting the RSA private key.

- **Companion change (NOT a patch)**: none. Single-file worker-internal
  change. The paired UI copy clarification
  (`:encryption/set-password-desc` in `components/e2ee.cljs` + dicts) is
  an additive i18n string, not an upstream-logic patch.

- **Additive alternatives considered**:
  - Synthesize a sentinel refresh-token (`"hypha-session"`) so the
    existing predicate passes: rejected — same hacky sentinel rejected
    in Patch #3; leaks Hypha-knowledge into shared crypto and would
    change the wrapping key if the sentinel ever changed.
  - Skip persisting the password entirely in Hypha (encrypt the RSA key
    with the entered password but never store it): rejected — the user
    would re-enter the password on every reboot, not just once per
    device.
  - Derive a fully passwordless key from the user-id (no prompt at all):
    rejected for now — weakens the RSA-key protection more than the user
    asked for; the user explicitly accepted entering one password.
  - Submit as upstream Logseq fix (config-driven, refresh-token-optional
    persistence): ideal long-term — when accepted upstream this entry
    can be removed.

- **Break signal — structural**:
  - `<password-persistence-secret` or `ensure-password-persistence-secret!`
    is renamed/removed, or a save/read path reverts to using the raw
    `refresh-token` for encrypt/decrypt.
  - `browser-runtime?`, `platform/read-secret-text` or
    `platform/save-secret-text!` is renamed/moved.

- **Break signal — semantic**:
  - Upstream makes refresh-token optional for password persistence (e.g.
    keys the stored password off the user-id or a device key). Then this
    patch becomes redundant — verify the Hypha upload still works on a
    fresh origin.
  - Hypha gains a real refresh-token model. Then the fallback is dead
    code and can be dropped.

- **Detection**:
  - Structural, automatic:
    `rg -c 'HYPHA-PATCH-010' src/main/frontend/worker/sync/crypt.cljs`
    ⇒ `1`
  - Semantic, manual at triage: `<password-persistence-secret` must gate
    the device-secret fallback on `browser-runtime?`, and the save/read paths
    must encrypt/decrypt with the resolved `secret`, not the raw
    refresh-token.
  - Regression guard: `save-e2ee-password-missing-refresh-token-in-auth-file-test`
    and `decrypt-private-key-headless-ignores-config-e2ee-password-test`
    (node-path, must still fail) plus
    `save-e2ee-password-uses-new-device-secret-in-browser-without-refresh-token-test`
    and `read-e2ee-password-uses-device-secret-in-browser-without-refresh-token-test`
    (browser-path, must succeed) in `crypt_test.cljs`.

- **On break**:
  - Structural → re-anchor on the new save/read secret-resolution shape.
  - Semantic upstream-merged → remove the patch and re-verify the
    fresh-origin upload user story still works.

---

## Patch #11 — Show back/forward buttons in installed-PWA windows

- **ID**: HYPHA-PATCH-011
- **Introduced**: Phase 1.6.2 follow-up (Chrome-App / installed-PWA UX),
  2026-05-29
- **File**: `src/main/frontend/components/header.cljs`
  (plus an additive helper in `src/main/frontend/util.cljc`)
- **Patch form**:
  ```clojure
  ;; ORIGINAL (header.cljs ~line 484)
  (when (util/electron?)
    (back-and-forward))

  ;; HYPHA
  (when (or (util/electron?) (util/standalone-display-mode?))
    (back-and-forward))

  ;; ADDED (util.cljc) — additive helper, no upstream behavior change:
  (defn standalone-display-mode?
    "True when the page runs in an installed PWA / Chrome-App-style window
    (no browser chrome). Detected via `display-mode: standalone`."
    []
    (boolean
     (when (and js/window (exists? js/window.matchMedia))
       (.-matches (js/window.matchMedia "(display-mode: standalone)")))))
  ```
- **Line count**: +1 in header.cljs (plus a 4-line guidance comment),
  +9 in util.cljc (additive helper + docstring).
- **Rationale**: Stock Logseq gates the `back-and-forward` toolbar
  component on `(util/electron?)` alone (header.cljs:484). The hidden
  assumption is "a normal browser tab already has back/forward buttons
  in the browser toolbar, so showing in-app duplicates is noise". That
  assumption breaks for installed PWAs / Chrome-Apps, which run in a
  standalone window **without** browser chrome — the user then has no
  way to navigate Logseq's own URL history.

  Self-hosting Hypha users commonly open the web app this way (Chrome →
  "Install app"), so the missing buttons are a recurring UX paper-cut.
  This patch widens the gate to also include
  `(util/standalone-display-mode?)`, which uses the standard
  `display-mode: standalone` media query — the same signal browsers use
  to identify installed PWAs.

  The component itself (`back-and-forward`) calls plain
  `js/window.history.back/forward`, so no Electron-specific API is
  involved; the original code already worked in any browser, the gate
  was the only barrier.

- **Net effect**:
  - Normal browser tab → buttons hidden (unchanged; browser toolbar
    suffices).
  - Electron app → buttons shown (unchanged).
  - Installed PWA / Chrome-App standalone window → buttons **now
    shown**, restoring parity with the Electron app.

- **Companion change (NOT a patch)**: none — the `util/standalone-display-mode?`
  helper is purely additive and could be upstreamed without behavior
  change.

- **Additive alternatives considered**:
  - Always show the buttons in the web: rejected — duplicates the
    browser toolbar buttons in the common case of a regular tab.
  - Gate on `hypha-mode?`: rejected — the missing buttons are a generic
    PWA UX issue, not Hypha-specific. Gating on Hypha would leave stock
    Logseq PWA users with the same paper-cut.
  - Detect via `window.navigator.standalone` (Safari-only legacy
    property): rejected — does not fire in Chromium-based PWAs, which is
    Hypha's primary target.
  - Submit as upstream Logseq fix: ideal long-term — the bug is
    universal. When accepted upstream, this entry can be removed and
    `standalone-display-mode?` becomes a regular helper.

- **Break signal — structural**:
  - `back-and-forward` is renamed/moved out of `header.cljs`, or its
    callsite gate is rewritten.
  - `util/electron?` or `util/standalone-display-mode?` is
    renamed/removed.

- **Break signal — semantic**:
  - Upstream introduces a runtime predicate that already covers
    "browser chrome absent" (e.g. `util/standalone?`). Then the patch
    becomes redundant — switch the gate to that predicate.

- **Detection**:
  - Structural, automatic:
    `rg -c 'HYPHA-PATCH-011' src/main/frontend/components/header.cljs`
    ⇒ `1`
  - Semantic, manual at triage: the `back-and-forward` callsite gate
    must include `(util/standalone-display-mode?)` as an `or` branch
    alongside `(util/electron?)`.

- **On break**:
  - Structural rename → re-anchor the gate on the new callsite or
    predicate.
  - Semantic upstream-merged → remove the patch and re-verify the
    Chrome-App user story.

---

## Patch #12 — JWT lifecycle without an OAuth refresh-token

- **ID**: HYPHA-PATCH-012
- **Introduced**: Phase 1.6.2 hardening (silent-sync-loss after token
  expiry), 2026-05-30
- **Files**:
  - `src/main/frontend/hypha/auth.cljs` (new namespace, ~115 lines)
  - `src/main/frontend/hypha/init.cljs` (added `start-refresh-loop!`
    call in `start!`)
  - `src/main/frontend/handler/user.cljs` (added `<refresh-id-token-hypha`
    branch in `<refresh-id-token&access-token`)
  - `src/main/frontend/worker/sync/auth.cljs` (`<refresh-id&access-token`
    refreshes via ui-request; the OAuth body is removed, see below)
  - `src/main/frontend/handler/worker.cljs` (added `:hypha-refresh-id-token`
    ui-action)
- **Patch form**:
  ```clojure
  ;; NEW namespace frontend.hypha.auth:
  (defn <refresh-hypha-id-token!
    "Re-mint id-token via /auth/session."
    ([] (<refresh-hypha-id-token! <fetch-session-default))
    ([fetch-fn] ...))    ;; resolves to fresh JWT, nil on session loss
                         ;; (401/403), rejects on anything else

  (defn start-refresh-loop! [])  ;; 5-min tick, refresh when TTL < 15min

  ;; frontend.handler.user/<refresh-id-token&access-token now branches:
  (if hypha-config/hypha-mode?
    (<refresh-id-token-hypha)
    <existing-OAuth-path>)

  ;; frontend.worker.sync.auth/<refresh-id&access-token is the Hypha
  ;; path only (ui-request → main thread); upstream's OAuth body and
  ;; `oauth-token-url` are deleted:
  (defn <refresh-id&access-token []
    (p/let [resp (ui-request/<request :hypha-refresh-id-token nil ...)
            id-token (:id-token resp)]
      (when-not (seq id-token) (throw ...))
      {:id-token id-token :access-token nil}))

  ;; frontend.handler.worker case-clause:
  :hypha-refresh-id-token
  (p/let [id-token (hypha-auth/<refresh-hypha-id-token!)]
    {:id-token id-token})
  ```
- **Line count**: +~155 net code lines (helper ns, three branch points,
  plus a 5-line config comment), -~40 upstream lines in
  `worker/sync/auth.cljs` (OAuth refresh body, `oauth-token-url`) and
  the two upstream tests that covered them
  (`resolve-ws-token-refreshes-when-token-expired-test`,
  `resolve-ws-token-does-not-fallback-to-main-thread-when-feature-flag-disabled-test`),
  replaced by `resolve-ws-token-refreshes-through-main-thread-when-token-expired-test`
  and `resolve-ws-token-rejects-when-main-thread-has-no-session-test`.
- **Reworked**: 2026-11 —
  - The worker used to pick the Hypha path with a `hypha-mode?` helper
    that tested `(seq (:http-base @*db-sync-config))`. `:http-base` is
    always set (it defaults to the Logseq.com API base), so the helper
    was always true and upstream's OAuth body was unreachable. Hypha
    never runs without a hypha-server, so the helper and the OAuth body
    were removed instead of fixing the signal. **Upstream changes to
    `<refresh-id&access-token` in `worker/sync/auth.cljs` now conflict;
    resolve by keeping ours.**
  - `<refresh-id-token-hypha` took from a promise in a `go` block
    (`(<! (p/then …))`), which throws: core.async has no `ReadPort` for
    `js/Promise`. It goes through `p->c` now.
  - Only 401/403 from `/auth/session` count as a lost session. Offline
    (`:status 0`) and 5xx reject in `<refresh-hypha-id-token!`, and
    `frontend.hypha.init` retries the boot-time session restore instead
    of prompting for the access code.
- **Upstream sync 2026-11**: `state/set-auth-id-token` now keys a graph
  session by user id; called with the token alone, every re-mint looked like
  a user switch and emptied the remote graph list. Both Hypha call sites pass
  the JWT `sub` (guard: `refresh-hypha-id-token-keeps-the-session-of-the-same-user`).
  Upstream's `<ensure-id&access-token!` awaited the core.async refresh with
  `p/let`, which does not wait for a channel; it now bridges it into a
  promise (guard: `ensure-token-waits-for-the-refresh-test`).
- **Rationale**: Stock Logseq uses Cognito OAuth: a refresh-token plus
  /oauth2/token mints a fresh id-token whenever the current one nears
  expiry. Hypha has no refresh-token (Patch #3); the only persistent
  auth material is the HttpOnly session cookie.

  Before this patch, every JWT-expiry path failed silently:
  - `frontend.handler.user/<refresh-id-token&access-token` returned without
    doing anything (its `when-let [refresh-token ...]` was always false).
  - `frontend.handler.user/task--ensure-id&access-token` threw
    `:expired-token`.
  - `frontend.worker.sync.auth/<refresh-id&access-token` threw
    `:missing-refresh-token`.

  Symptom for the user: long-open tab → token expires →
  `frontend.handler.db-based.rtc-background-tasks/auto-start-rtc-if-possible`
  bails → RTC stops → green cloud indicator vanishes → next sync attempt
  hits 401 on `/graphs` → repos-state's `:rtc/graphs` empties →
  `should-start-rtc?` returns false → `<rtc-stop!` runs → all without
  surfacing a login prompt. The Phase-1.6.2 user-story trace is in
  HYPHA.md (operational debrief).

  This patch routes every Hypha-mode refresh through `/auth/session`,
  which validates the cookie server-side and returns a fresh JWT. The
  main thread can do this directly; the worker delegates back to the
  main thread via a `:hypha-refresh-id-token` ui-request because Web
  Workers cannot access document cookies.

  Plus a proactive refresh loop: a 5-minute tick checks the in-state
  JWT's `exp` claim and refreshes whenever TTL drops below 15 minutes.
  Without this, a long-idle tab could wake up to find both the in-state
  JWT and the server-side session both expired simultaneously. The loop
  refreshes while the cookie is still valid, keeping both sides aligned.

  Session loss (e.g. cookie expired, manual logout server-side: 401/403)
  returns nil from `<refresh-hypha-id-token!`; the main-thread frontend
  then surfaces `[:user/login]` to show the access-code modal.

- **Companion change (NOT a patch)**: none. `/auth/session` is already
  Hypha-server's standard auth endpoint.

- **Additive alternatives considered**:
  - Use `:thread-api/ensure-id&access-token` (main→worker direction):
    rejected — that's the reverse of what we need. The worker initiates
    the refresh; only the main thread can read cookies. ui-request is
    the correct direction.
  - Make Hypha set `:auth/refresh-token` to a sentinel string (e.g.
    `"hypha-session"`) to satisfy the existing predicates: rejected for
    the same reason as Patch #3 — hacky, leaks Hypha-knowledge into
    shared code, and the OAuth pipeline would still fail at the next
    step (no `oauth-token-url`).
  - Bypass the refresh-token check entirely in Hypha mode: rejected —
    too coarse. Different call sites have different fallback semantics
    (e.g. `task--ensure-id&access-token` throws to a background-task
    handler vs `<refresh-id-token&access-token` runs cosmetically); a
    blanket bypass would silently change all of them.
  - Submit as upstream Logseq fix (a config-driven, cookie-session
    refresh path): ideal long-term. When upstream accepts it, this entry
    can be removed.

- **Break signal — structural**:
  - `frontend.handler.user/<refresh-id-token&access-token` is renamed,
    deleted, or its OAuth body is restructured such that the Hypha
    branch no longer sits at the top.
  - `frontend.worker.sync.auth/<refresh-id&access-token` is renamed or
    `<resolve-ws-token` stops calling it.
  - The `:hypha-refresh-id-token` ui-action key is renamed.

- **Break signal — semantic**:
  - Upstream introduces its own cookie-session refresh path. Then both
    Hypha branches can fold into the upstream code and this patch
    becomes redundant — remove and re-verify the long-tab user story.

- **Detection**:
  - Structural, automatic:
    `rg -c 'HYPHA-PATCH-012' src/main/frontend/handler/user.cljs` ⇒ `2`
    (refresh branch and, since 2026-11, the server-side logout in `logout`)
    (plus matches in `hypha/auth.cljs`, `worker/sync/auth.cljs`,
    `handler/worker.cljs`).
  - Semantic, manual at triage: `<refresh-id-token&access-token` must
    branch on `hypha-config/hypha-mode?` to a Hypha-only function;
    `<refresh-id&access-token` in the worker must go through the
    `:hypha-refresh-id-token` ui-request and never call `js/fetch`.
  - Regression guard: tests `refresh-hypha-id-token-*` in
    `frontend.hypha.auth-test` (200+id-token, 401/403, and
    offline/5xx/200-without-id-token),
    `hypha-refresh-surfaces-login-only-on-session-loss-test` in
    `frontend.handler.user-test`, and the two `resolve-ws-token-*` tests
    named above in `frontend.worker.db-sync-test`.

- **On break**:
  - Structural rename → re-anchor the branch on the new entry-point name.
  - Semantic upstream-merged → remove the patch and re-verify long-tab
    behavior (open Hypha for >30 minutes idle, observe that sync stays
    alive and cloud indicator stays green).

---

## Patch #13 — Name-collision resolve dialog (take over existing remote graph)

- **ID**: HYPHA-PATCH-013
- **Introduced**: Phase 1.6.2 hardening (graph-already-exists dead-end
  recovery), 2026-05-30. Reworked 2026-11 from "rebind" to "take over
  remote" (see Rationale).
- **Files**:
  - `src/main/frontend/worker/sync/upload.cljs` (enriched
    fail-upload-graph-already-exists!)
  - `src/main/frontend/handler/db_based/sync.cljs` (differentiate
    `<rtc-upload-graph!` catch + add `<rtc-replace-local-with-remote!`)
  - `src/main/frontend/handler/events/rtc.cljs` (new
    `:rtc/graph-already-exists-resolve` event handler;
    `close-e2ee-blocking-ui!` leaves the resolve dialog open)
  - `src/main/frontend/components/graph_rebind.cljs` (new namespace,
    dialog component)
  - `src/resources/dicts/{en,de,zh-cn}.edn` (`:graph.rebind/*` keys)
- **Patch form**:
  ```clojure
  ;; worker/sync/upload.cljs: enrich the error with the remote graph's
  ;; identity so the frontend can download it without a second round-trip.
  (fail-upload-graph-already-exists!
   repo {:graph-name target-graph-name
         :remote-graph-id (:graph-id match)
         :remote-graph-e2ee? (:graph-e2ee? match)
         :remote-updated-at (:updated-at match)})

  ;; handler/db_based/sync.cljs: catch differentiation
  (if (= :db-sync/graph-already-exists (:code data))
    (state/pub-event! [:rtc/graph-already-exists-resolve
                       (assoc data :repo repo)])
    ;; … existing toast path …)

  ;; handler/db_based/sync.cljs: the dialog's action
  (defn <rtc-replace-local-with-remote!
    [repo graph-name remote-graph-id remote-graph-e2ee?]
    (p/do!
     (<rtc-download-graph! graph-name remote-graph-id (boolean remote-graph-e2ee?))
     (<get-remote-graphs)
     (state/pub-event! [:graph/switch repo {:rtc-download? true}])
     (<rtc-start! repo)))

  ;; handler/events/rtc.cljs: event opens the resolve dialog. Only its own
  ;; buttons close it: no X, no escape, no click outside.
  (defevent! :rtc/graph-already-exists-resolve [[_ payload]]
    (shui/dialog-open! #(graph-rebind/graph-already-exists-dialog payload)
                       {:close-btn? false …}))

  ;; handler/events/rtc.cljs: the e2ee password prompt closes every dialog
  ;; first, except this one
  (when-not (or (rtc-collaborators-dialog?)
                (graph-rebind-dialog-open?))
    (shui/dialog-close-all!))
  ```
- **Rationale**: Before this patch, uploading a local-only graph whose
  name was already taken on the server was a hard dead end. The
  upload-pipeline threw `:db-sync/graph-already-exists`, the frontend
  rendered a toast (`graph/upload-failed`), and the user had no
  affordance other than deleting the remote graph or deleting the
  local graph by hand.

  This patch routes the name-collision error to a one-action resolve
  dialog. "Connect" downloads the remote graph through the regular
  download path, which replaces the same-named local db
  (`prepare-import!` with `reset? = true`), then switches to the graph
  and starts RTC. Local data that was never synced is lost; the dialog
  says so. The dialog shows the remote graph's short ID, last
  server-update timestamp, and e2ee flag so the user can confirm they
  picked the right one.

  The first version of this patch wrote only the KV identity bindings
  ("rebind") and relied on RTC to merge. That never synced: `local-tx`
  stayed `nil` for a graph that was never uploaded, so the first
  `hello` message threw `Invalid local tx` while the UI showed
  "Connected". The rebind worker fn and its
  `:thread-api/db-sync-rebind-to-remote` endpoint were removed.

  The dialog is what keeps the editor blocked while the local db is
  replaced: an edit made meanwhile lands in the new db and is queued for
  the remote graph. It therefore has no way out but its own buttons, which
  are disabled during the take-over. Two holes were closed in 2026-12: the
  X in the corner stayed clickable, and for an encrypted graph the password
  prompt (`close-e2ee-blocking-ui!`) closed the dialog right before the
  download replaced the db.

  When the download fails after the worker has replaced the local db
  (its error names the stage: `:prepare-import` or `:finalize-import`),
  `<rtc-replace-local-with-remote!` removes the empty or partial rest,
  closes the graph in the window and rejects with
  `:local-graph-removed? true`. The dialog then says that the local copy
  is gone and opens the graph list, where the remote graph can be
  downloaded. Before that the window kept showing the old content over a
  db that no longer held it. A failure before that stage leaves the local
  graph as it was.

  Rename-and-upload (third option floated in the design) is
  intentionally out of scope: it touches graph-identity rename code
  paths that are not Hypha-specific and would risk regressions. It
  can land as a separate patch later if demand surfaces.

- **Companion change (NOT a patch)**: none.

- **Additive alternatives considered**:
  - Block the upload UI entirely when the server already has a graph
    with the same name (preemptive guard in `local-uploadable-graph?`):
    rejected — Patch #9 already does cosmetic gating but cannot
    distinguish "the user wants to keep their local-only changes" from
    "the user accidentally created a duplicate". The resolve dialog is
    the conscious user choice.
  - Replace the local graph silently on name match: rejected —
    destructive action; the user must consent.
  - Throw a richer code (`:db-sync/name-collision-rebindable`) instead
    of enriching the existing one: rejected — keeps the API surface
    smaller and downstream code that pattern-matches on the existing
    code stays working.
  - Submit as upstream Logseq fix: ideal long-term — the dead end is
    not Hypha-specific. When upstream accepts it the patch can be
    removed.

- **Break signal — structural**:
  - `fail-upload-graph-already-exists!` is renamed or its signature
    changes such that the enriched fields don't reach the frontend.
  - `:rtc/graph-already-exists-resolve` event key is renamed or its
    payload shape changes.
  - `<rtc-download-graph!` changes its signature.
  - The worker's download error no longer carries `:stage`, or the
    stage names change (`download-graph-by-id!`): the half-replaced
    graph is then no longer recognised.

- **Break signal — semantic**:
  - Upstream adds its own name-collision resolution flow. Then the
    Hypha catch-differentiation can fold into upstream's path and this
    patch's frontend half becomes redundant.
  - The download path stops replacing an existing same-named local db
    (`prepare-import!` no longer called with `reset? = true`).

- **Detection**:
  - Structural, automatic:
    `rg -c 'HYPHA-PATCH-013' src/main/frontend/worker/sync/upload.cljs` ⇒ `1`
    (plus `handler/db_based/sync.cljs` ⇒ `2`,
    `handler/events/rtc.cljs` ⇒ `2`, `components/graph_rebind.cljs`, and
    the three dict files via `:graph.rebind/*`).
  - Semantic, manual at triage: the catch in `<rtc-upload-graph!` must
    branch on `:db-sync/graph-already-exists`; the dialog's action must
    call `<rtc-replace-local-with-remote!`.
  - Regression guard: `create-remote-graph-rejects-matching-remote-graph-test`
    (enriched-error assertions) in `frontend.worker.sync.upload-test`
    and `rtc-replace-local-with-remote-downloads-then-starts-sync-test`
    and `rtc-replace-local-with-remote-removes-a-half-replaced-graph-test`
    / `...-keeps-the-local-graph-when-the-download-fails-early-test`
    in `frontend.handler.db-based.sync-test`; the three tests in
    `frontend.handler.events.rtc-test` (no X, escape and outside click
    ignored, dialog survives the e2ee password prompt).

- **On break**:
  - Structural rename → re-anchor the patch on the renamed entry point.
  - Semantic upstream-merged → remove this patch and re-verify the
    name-collision user story (local graph with duplicate name → click
    upload → see resolve dialog → click connect → cloud icon turns
    green, local changes show up on the other device).

---

## Patch #14 — Skip demo-graph + connect button for a same-named remote graph

- **ID**: HYPHA-PATCH-014
- **Introduced**: Phase 1.6.2 hardening (fresh-browser-session UX),
  2026-05-30
- **Files**:
  - `src/main/frontend/handler.cljs` (skip demo-graph auto-create in
    Hypha mode when no local repos exist yet)
  - `src/main/frontend/components/header.cljs` (renders
    `graph-rebind/connect-remote-graph-button` for the open graph)
  - `src/main/frontend/components/graph_rebind.cljs`
    (`connect-remote-graph-button`, `use-unbound-remote-graph`)
  - `src/resources/dicts/{en,de,zh-cn}.edn`
    (`:graph.rebind/not-connected`)
- **Patch form**:
  ```clojure
  ;; handler.cljs: <restore-or-demo! and <open-startup-repo!
  ;; ORIGINAL (three call sites)
  (repo-handler/new-db! config/demo-repo)

  ;; HYPHA (the three call sites call the helper)
  (defn- <new-demo-repo!
    []
    (if hypha-config/hypha-mode?
      (p/resolved nil)
      (repo-handler/new-db! config/demo-repo)))

  ;; components/header.cljs: next to the upload button
  (graph-rebind/connect-remote-graph-button current-repo)

  ;; components/graph_rebind.cljs: shown while the open graph shares its
  ;; name with a remote graph without being that graph (Patch #27 decides).
  ;; The click pubs [:rtc/graph-already-exists-resolve ...] — Patch #13's
  ;; event.
  (when-let [remote (use-unbound-remote-graph repo)]
    (shui/button-ghost-icon :cloud-off {...}))
  ```
- **Line count**: +~55 net code lines (helper + three call sites in
  handler, hook + button in graph_rebind, one call in header) plus 3
  i18n strings (1 key × 3 locales).
- **2026-12, banner replaced by the header button**: the first version
  listed colliding local graphs in a banner on the graphs page. The banner
  never rendered: `combine-local-&-remote-graphs` merges a local and a
  remote graph of the same name into one row marked `:remote?`, so no
  local graph was left to match (the semantic break signal below, which
  had been true all along). The same merge hides the upload button, so
  the Patch #13 dialog was unreachable once the remote list had loaded:
  the graph looked like the cloud graph and silently did not sync. The
  list cannot tell the two graphs apart, only the graph id in the open db
  can, hence a button for the open graph.
- **Upstream sync 2026-12**: upstream replaced the `(empty? repos)`
  branch in `start!` with `<open-startup-repo!`, which falls back from a
  missing startup graph to the next registered graph and then to the
  demo graph (`<restore-or-demo!`). Every one of those fallbacks would
  create the demo graph, so the gate moved into one helper they all
  call. In Hypha mode a missing startup graph with no other graph now
  ends at the empty graph picker, same as a fresh session.
- **Rationale**: Two related onboarding issues that bit the
  Phase-1.6.2 user-story trace:

  1. **Demo-graph auto-create on fresh Hypha login.** Stock Logseq
     calls `(repo-handler/new-db! config/demo-repo)` whenever
     `(empty? repos)` is true at boot. For stock Logseq this is "first
     run, give the user a tutorial". For Hypha that assumption is
     wrong: a fresh browser session typically already has remote
     graphs on the user's own server, but the local-repos list is
     empty at boot. Auto-creating a demo-graph sticks the user into
     tutorial content that they may mistake for theirs, then any
     upload attempt hits the Patch #13 name-collision dialog (or, in
     the worst case from 2026-05-30, hit the dead-end toast that
     Patch #13 now resolves).

  2. **No visual hint when a local graph collides with a remote
     one.** Even after Patch #13, the resolve dialog only appears
     when the user clicks "Upload" on a local-only graph whose name
     happens to match a remote. If the user never clicks upload, the
     collision stays invisible and a confusingly-similar local copy
     can drift. The header button makes this explicit for the open
     graph and offers the same resolve.

  Combined effect: a fresh browser login goes straight to an empty
  graph picker (which `frontend.hypha.init/<fetch-remote-graphs-after-login!`
  populates within seconds), instead of a demo-graph with foreign
  contents. An open local copy that shares its name with a cloud graph
  shows a "not connected" button in the header that opens the resolve
  dialog.

- **Companion change (NOT a patch)**: none.

- **Additive alternatives considered**:
  - Block the demo-graph behind a stronger gate (e.g. await Hypha's
    `<fetch-remote-graphs-after-login!` completion before deciding):
    rejected — adds boot-time await on a network call. Letting the
    graph picker briefly render empty is better UX than blocking
    boot.
  - Make the demo-graph repo Hypha-specific (e.g. a "Welcome to
    Hypha" graph): rejected for now — out of scope for a bugfix
    patch; can land separately as a real onboarding feature.
  - Run the resolve flow automatically when a name collision is
    detected at boot: rejected — strong data-mutating action; the
    user must consent. The banner explicitly offers, the user
    explicitly clicks.
  - Combine the banner into the existing "Local graphs" header:
    rejected — the collision is a Hypha-specific concept; mixing it
    into the shared header dilutes the section semantics.

- **Break signal — structural**:
  - `handler.cljs` gains another `(repo-handler/new-db! config/demo-repo)`
    call outside `<new-demo-repo!`, or `<open-startup-repo!` /
    `<restore-or-demo!` are restructured.
  - The header no longer renders next to `local-graph-sync-button`, or
    `header-aux` loses `current-repo`.
  - `:GraphUUID`, `:graph-e2ee?` or `:updated-at` on `:rtc/graphs`
    records is renamed.

- **Break signal — semantic**:
  - Upstream changes the empty-repos default to something other than
    demo-graph (e.g. an onboarding wizard). Then the demo-skip
    branch should defer to whatever upstream does in Hypha mode too.
  - Upstream tells a local graph from a same-named remote graph
    itself (graph list or header). Then the button is redundant.

- **Detection**:
  - Structural, automatic:
    `rg -c 'HYPHA-PATCH-014' src/main/frontend/handler.cljs` ⇒ `1`
    `rg -c 'HYPHA-PATCH-014' src/main/frontend/components/header.cljs` ⇒ `1`
    (plus `components/graph_rebind.cljs` and the three dict files).
  - Semantic, manual at triage:
    `rg -c 'new-db! config/demo-repo' src/main/frontend/handler.cljs`
    must stay `1` (the helper itself).
  - Regression guard: `unbound-remote-graph-test` in
    `frontend.handler.db-based.sync-test` covers the decision. The button
    itself has no test.

- **On break**:
  - Structural rename → re-anchor on the new branch shape.
  - Semantic upstream-merged → remove the button; the demo-skip
    might still be useful but check whether upstream's replacement
    handles the Hypha case.

---

## Patch #15 — Literal "/" in page titles (DB-native namespaces via parent only)

- **ID**: HYPHA-PATCH-015
- **Introduced**: Phase 1.7 (literal-slash titles), 2026-06-04
- **Files**:
  - `deps/common/src/logseq/common/util/namespace.cljs`
  - `deps/outliner/src/logseq/outliner/validate.cljs`
  - `bin/hypha-build` (companion: sets the build define; not upstream logic)
- **Patch form**:
  ```clojure
  ;; namespace.cljs — new build define + gate the central predicate.
  (goog-define HYPHA-LITERAL-SLASH false)
  (defonce literal-slash? HYPHA-LITERAL-SLASH)

  (defn namespace-page? [page-name]
    (and (not literal-slash?)        ; <- HYPHA gate
         (string? page-name)
         (string/includes? page-name namespace-char)
         ...))

  ;; validate.cljs — skip the "/" rejection in literal-slash builds.
  (when (and (not ns-util/literal-slash?)
             (string/includes? page-title ns-util/parent-char)
             (not (common-date/normalize-date page-title nil)))
    (throw ...))
  ```
  Build (`bin/hypha-build`) adds to the existing `--config-merge`:
  `logseq.common.util.namespace/HYPHA-LITERAL-SLASH true`.
  Since 2026-12 the db-sync node adapter is built with the define too. It
  runs the same outliner code when a REST API client writes to a graph
  (`/api/v1/graphs/<id>/pages`); without the define it answered a page
  title like `Projekt/Alpha` with a 500 ("Page name can't include "/"")
  that the app itself accepts.
- **Line count**: +~10 in namespace.cljs (define + defonce + 1 gate clause +
  comment), +~4 in validate.cljs (gate clause + comment), +1 token per build line.
- **Rationale**: In the DB version a page `A/B` is stored as two entities (child
  leaf title + `:block/parent` → parent); the slash path is only a derived
  display string (`get-title-with-parents`) and a parse convention at
  ingest/creation. Titles like `2024/Q3`, `TCP/IP`, `N/A`
  are not hierarchies but cannot be expressed because (a) `create` splits on
  `namespace-page?` and (b) `validate-page-title-characters` rejects "/".
  Hypha makes "/" literal: hierarchy is created ONLY via the explicit
  `:block/parent` relation (the DB-native model the user chose), never by
  splitting the title. `namespace-page?` is the single predicate that both the
  create-split (`outliner/page.cljs:379-384`) and the `[[ref]]` prefix-expansion
  (`graph-parser/block.cljs:430-453`, `ref->map`) consult, so gating it false
  neutralizes both at once. Existing namespaced graphs are unaffected: their
  titles are already leaf strings + parent relations, so they keep rendering via
  the parent chain; only NEW title-splitting is disabled.
- **Companion change (NOT a patch)**: `bin/hypha-build` define wiring; and the
  MCP/CLI rebuild passes the same define. No i18n change — the
  `:page.validation/name-no-slash` message is only suppressed at runtime in
  Hypha builds, its text is unchanged for stock builds.
- **Additive alternatives considered**:
  - `//` as the namespace separator (original request): rejected — would touch
    ~8 hot sites across 4 core deps (separator const, split helper, page split,
    validation, render `get-title-with-parents`, ref extraction, export,
    migration), exploding the patch inventory in the most upstream-developed
    paths, plus `//` collides with URLs and breaks Markdown interop with stock
    Logseq (where `/` = namespace).
  - Runtime atom set from `frontend.hypha.init`: rejected — split/validation run
    in the worker (db-worker / db-worker-node), and a build define is
    deterministic with zero runtime state, mirroring `HYPHA-MODE`.
  - Reuse `frontend.hypha.config/HYPHA-MODE`: impossible — `deps/*` must not
    require `frontend.*`; hence a deps-local define.
- **Break signal — structural**:
  - `namespace-page?` is renamed/moved out of `logseq.common.util.namespace`,
    or `validate-page-title-characters` is renamed/moved out of
    `logseq.outliner.validate`.
  - `bin/hypha-build`'s `--config-merge` line is restructured so the define is
    dropped.
- **Break signal — semantic**:
  - Upstream changes namespacing to not route through `namespace-page?` (e.g.
    splits on a regex inline), so the gate no longer covers all split sites.
  - Upstream makes "/" literal itself (then the patch is redundant — drop it).
- **Detection**:
  - Structural, automatic:
    `rg -c 'HYPHA-LITERAL-SLASH' deps/common/src/logseq/common/util/namespace.cljs` ⇒ `3`
    `rg -cF 'literal-slash?' deps/outliner/src/logseq/outliner/validate.cljs` ⇒ `2`
    `rg -c 'HYPHA-LITERAL-SLASH' bin/hypha-build` ⇒ `4` (release, compile,
    node adapter, header comment)
  - Semantic, manual at triage: `namespace-page?`'s body must start with
    `(not literal-slash?)`, and the validate slash-check must be gated by
    `(not ns-util/literal-slash?)`.
- **On break**:
  - Structural → re-anchor the gate on the new predicate/validation location.
  - Semantic upstream-merged → remove the define + gates.

---

## Patch #16 — CLI `upsert page --parent/--remove-parent` (explicit namespace)

- **ID**: HYPHA-PATCH-016
- **Introduced**: Phase 1.7 (companion to Patch #15), 2026-06-04. Ported to
  the OCaml CLI (`cli/`) in the upstream sync of 2026-11, after upstream
  deleted the ClojureScript CLI.
- **Files**:
  - `cli/spec/commands/upsert.mli` (`page_opts` and `Upsert_page` gain
    `parent` and `remove_parent`; spec change approved by the user)
  - `cli/lib/upsert.ml` (validation, build, `page_parent_ops`)
  - `cli/lib/cli_parse.ml`, `cli/lib/command_registry.ml` (options)
- **Patch form**:
  ```ocaml
  (* upsert.ml *)
  type page_parent_change = Set_parent of string | Remove_parent

  (* --parent: [:move-blocks [[page-uuid] parent-uuid {:sibling? false}]];
     the worker assigns :block/order. The parent is found or created. *)
  (* --remove-parent: [:transact [[[:db/retract id :block/parent]
                                   [:db/retract id :block/order]] {}]] *)

  let page_result_with_resolved_plan ?restore ?rename ?parent_change ... =
    bind (page_parent_ops ...) @@ function
    | Error err -> ...   (* nothing written *)
    | Ok parent_ops -> ... (* plan ops, then parent_ops *)
  ```
- **Line count**: about +190 in `upsert.ml`, +4 each in spec, parser and
  registry.
- **Rationale**: With Patch #15 "/" is literal, so a DB-native hierarchy needs
  an explicit `:block/parent`. The MCP bridge (`bin/hypha-mcp`) reaches the
  graph only through CLI subcommands. `ensure_valid_page_parent` refuses the
  page itself, a parent below the page (a `:block/parent` cycle;
  `:move-blocks` would silently do nothing) and a parent that already holds a
  page with the same title. It runs before tags and properties are written.
- **Companion change (NOT a patch)**: `bin/hypha-mcp/hypha-mcp-server.mjs`
  `upsert_page` (`parent`/`removeParent`) and `set_page_parent`.
- **Additive alternatives considered**:
  - Raw `:thread-api/transact` with `:block/order` (the old CLJS form):
    rejected, the OCaml CLI cannot generate fractional order keys;
    `:move-blocks` lets the worker do it.
  - A separate `set-parent` command: needs a new `Command_id` (a larger spec
    change) for no gain over two options on `upsert page`.
- **Break signal — structural**: `page_result_with_resolved_plan` or the
  `Upsert_page` record changes shape; the `:move-blocks` op changes its args.
- **Break signal — semantic**: upstream adds its own page-parent option, or
  `:move-blocks` stops accepting a page under a page.
- **Detection**:
  - Structural, automatic:
    `rg -c 'HYPHA-PATCH-016' cli/lib/upsert.ml` ⇒ `3`
    `rg -c 'remove_parent' cli/spec/commands/upsert.mli` ⇒ `2`
  - Regression guard: the `Hypha upsert page --parent …` tests in
    `cli/test/cli_parity_test_cases.ml`.
- **On break**: re-anchor on the new page execution path; drop if upstream
  provides an equivalent.

---

## Patch #18 — Resolve :date property values by journal-day

- **ID**: HYPHA-PATCH-018
- **Introduced**: Phase 1.7 follow-up (date-property reliability), 2026-06-04.
  Ported to the OCaml CLI in the upstream sync of 2026-11.
- **File**: `cli/lib/upsert.ml` (`resolve_property_assignments`)
- **Patch form**:
  ```ocaml
  (* An ISO date string for a :date property becomes the db/id of that day's
     journal page: [:find [?e ...] :in $ ?day :where [?e :block/journal-day ?day]].
     A missing day is created with create-page "YYYY-MM-DD", which the
     outliner turns into the journal page of that day. *)
  bind (resolve_date_property_value invoke_config repo ident assignment.value)
    (fun value -> ... resolve_property_value_refs ... value)
  ```
- **Line count**: about +80.
- **Rationale**: `upsert page|block --update-properties '{:prop "2026-02-12"}'`
  sent the raw string, and the worker rejected it ("should be a journal
  date"). A journal page's identity is `:block/journal-day`; resolving by day
  is independent of the graph's journal title format and idempotent. This
  also runs under `--dry-run` of a block create; an empty journal page is
  harmless.
- **Additive alternatives considered**: a `[:block/name …]` lookup: the update
  path has no `materialize_name_lookups`, and `:block/name` is not unique, so
  the worker cannot resolve it.
- **Break signal — structural**: `resolve_property_assignments` is renamed or
  property values stop flowing through it.
- **Break signal — semantic**: upstream coerces date values itself → drop.
- **Detection**:
  - Structural, automatic:
    `rg -c 'HYPHA-PATCH-018' cli/lib/upsert.ml` ⇒ `1`
  - Regression guards: `Hypha :date property value …` in
    `cli/test/cli_parity_test_cases.ml`;
    `create-iso-date-title-reuses-journal-of-a-custom-title-format` in
    `logseq.outliner.page-test`.
- **On break**: re-anchor on the new property-value resolution.

---

## Patch #20 — "Enable property history" toggle in the property config menu

- **ID**: HYPHA-PATCH-020
- **Introduced**: Phase 1.8 (property-history UI gap), 2026-06-04
- **File**: `src/main/frontend/components/property/config.cljs`
- **Patch form**:
  ```clojure
  ;; Added inside group' (next to the hide-by-default toggle, same guard):
  (when (not (contains? #{:logseq.property.class/extends :logseq.property.class/properties} (:db/ident property)))
    (dropdown-editor-menuitem {:icon :history :title (t :property.built-in/enable-history)
                               :toggle-checked? (boolean (:logseq.property/enable-history? property))
                               :disabled? config/publishing?
                               :on-toggle-checked-change #(db-property-handler/set-block-property! (:db/id property)
                                                                                                   :logseq.property/enable-history?
                                                                                                   %)}))
  ```
- **Line count**: +9 (one menu item + a 2-line comment).
- **Rationale**: The property-history mechanic exists end-to-end
  (`:logseq.property/enable-history?` built-in property in
  `deps/db/.../property.cljs:635`, worker `handle-command` recording, history
  blocks) and the i18n key `:property.built-in/enable-history` is defined in
  `en.edn`/`de.edn` — but **no UI ever rendered a toggle for it**, so users
  could not enable per-property history without a manual transact. This adds the
  missing toggle to the property config dropdown, mirroring the adjacent
  `hide-by-default` toggle exactly (same `dropdown-editor-menuitem` +
  `db-property-handler/set-block-property!` shape and the same
  extends/properties guard). No new i18n key (reuses the existing one by exact
  semantic owner + role), no migration, no new require.
- **Companion change (NOT a patch)**: none. The i18n key already existed and was
  merely unused; it is now referenced.
- **Additive alternatives considered**:
  - Set `:logseq.property/enable-history?` per property via REPL/transact only:
    rejected — not discoverable for end users; the mechanic deserves UI parity
    with the other per-property toggles.
  - MCP/CLI toggle: rejected as the primary fix — the value lives on a property
    *node* and is keyed by the built-in ident (not a user-named property), which
    the name-keyword-based MCP `set_block_properties` can't address; the UI is
    the natural surface (CLI could be added later).
- **Break signal — structural**:
  - The `group'` toggle list (hide-by-default / hide-empty-value) in
    `config.cljs` is renamed/restructured, or `dropdown-editor-menuitem` /
    `db-property-handler/set-block-property!` change signature.
  - `:logseq.property/enable-history?` is renamed/removed, or the `:history`
    tabler glyph leaves the bundled icon CSS.
- **Break signal — semantic**:
  - Upstream adds its own enable-history toggle → duplicate menu item; drop ours.
  - The history mechanic changes its property ident or gating.
- **Detection**:
  - Structural, automatic:
    `rg -c ':property.built-in/enable-history' src/main/frontend/components/property/config.cljs` ⇒ `1`
  - Semantic, manual at triage: the toggle's `:on-toggle-checked-change` must
    `set-block-property!` `:logseq.property/enable-history?`.
- **On break**:
  - Structural → re-anchor next to the surviving per-property toggles.
  - Semantic upstream-merged → remove ours if upstream ships the toggle.

---

## Patch #21 — General property-history viewer (block context menu)

- **ID**: HYPHA-PATCH-021
- **Introduced**: Phase 1.8 (property-history read UI), 2026-06-04
- **Files**:
  - `src/main/frontend/components/content.cljs` (component + context-menu item + `frontend.date` require)
  - `src/resources/dicts/en.edn`, `src/resources/dicts/zh-cn.edn` (`:block/property-history`)
- **Patch form**:
  ```clojure
  ;; content.cljs — new component, renders the value-change timeline
  (rum/defc property-history-cp [history]
    [:div … (for [item (sort-by :block/created-at > history)]
              … (:block/title (:logseq.property.history/property item))
              … (or (:block/title (:logseq.property.history/ref-value item))
                    (:logseq.property.history/scalar-value item))
              … (date/int->local-time-2 (:block/created-at item)))])

  ;; block-context-menu-content — history is queried from the worker
  ;; (<get-property-history repo (:db/id block)) next to the block fetch;
  ;; the menu item is gated on it
  (when-let [history (seq property-history)]
    (shui/dropdown-menu-item
     {:key "Property history"
      :on-click (fn [_e] (shui/dialog-open! (fn [] (property-history-cp history))
                                            {:title (t :block/property-history)}))}
     (t :block/property-history)))
  ```
- **Line count**: +~40 (query, component, menu item, require), +1 per dict.
- **Upstream sync 2026-11**: upstream's context menu now gets the block as a
  plain map from the worker (`db-async/<get-block`), which has no reverse
  refs. The history is queried from the worker with a nested pull instead of
  read from `:logseq.property.history/_block`.
- **Rationale**: The property-history mechanic (Patch #20 toggle +
  `:logseq.property.history/*` records) had no general read UI — only a
  status-specific `status-history-cp`. This adds a general viewer: a
  "Property history" entry in the block/page right-click menu (shown only when
  the node actually has history, via the `:logseq.property.history/_block`
  reverse ref — synchronous, no async fetch) that opens a dialog listing each
  recorded change as *property : value · timestamp*, newest first. Reuses the
  existing `:entity`-typed history refs and `icon-component/get-node-icon-cp`
  for ref values.
- **Companion change (NOT a patch)**: the MCP `get_property_history` tool in
  `bin/hypha-mcp` (Hypha-own tooling) provides the same data for agents.
- **Additive alternatives considered**:
  - Per-property-value hover affordance: rejected for now — invasive (touches
    every property-value render site), more patch surface.
  - Generalize `status-history-cp` in place: rejected — it is task/status
    specific (icons + spent-time math); a separate general component is cleaner.
  - Fetch via `db-async/<get-block-properties-history`: unnecessary — the
    reverse ref gives the data synchronously and also gates the menu item.
- **Break signal — structural**:
  - `block-context-menu-content` is renamed/moved, `shui/dialog-open!` changes
    signature, or `:logseq.property.history/block` stops being an `:entity`
    (ref) so the `_block` reverse ref breaks.
- **Break signal — semantic**:
  - Upstream ships its own property-history UI → drop ours.
  - The history ident set changes.
- **Detection**:
  - Structural, automatic:
    `rg -c 'property-history-cp' src/main/frontend/components/content.cljs` ⇒ `2`
    `rg -c ':block/property-history' src/resources/dicts/en.edn` ⇒ `1`
  - Semantic, manual at triage: the context-menu item must be gated on
    `(seq (:logseq.property.history/_block block))` and open
    `property-history-cp`.
- **On break**:
  - Structural → re-anchor the menu item / reverse-ref read.
  - Semantic upstream-merged → remove ours.

---

## Patch #22 — Web download binds the worker runtime to the target graph

- **ID**: HYPHA-PATCH-022
- **Introduced**: Phase 1.8 follow-up (fresh-session download regression),
  2026-07-02
- **File**: `src/main/frontend/handler/db_based/sync.cljs`
  (`<ensure-download-runtime-bound!`)
- **Patch form**:
  ```clojure
  ;; ORIGINAL
  (defn- <ensure-download-runtime-bound!
    [repo]
    (if (util/electron?)
      (p/let [_ (persist-db/<fetch-init-data repo {:sync-download-graph? true})
              _ (<sync-auth-state-to-db-worker!)]
        nil)
      (p/resolved nil)))

  ;; HYPHA — web branch binds too, instead of no-op, and reports a db it
  ;; created through upstream's ownership callback:
  (p/let [existed? (state/<invoke-db-worker :thread-api/db-exists repo)
          _ (state/<invoke-db-worker :thread-api/create-or-open-db
                                     repo {:sync-download-graph? true})]
    (when-not existed?
      (on-created {:web-download-bind? true}))
    nil)
  ```
  `<rtc-download-graph!` unlinks the db again
  (`:thread-api/unsafe-unlink-db`) when the bind created it and the
  download then fails or is cancelled. Otherwise an empty graph with the
  remote's name stays behind (added 2026-11).
- **Upstream sync 2026-12**: upstream added its own cleanup for a failed
  desktop download. `<ensure-download-runtime-bound!` takes an
  `on-created` callback, the caller keeps the reported ownership in a
  volatile and deletes the graph in its `p/catch`
  (`db-persist/delete-graph!`, then `[:graph/switch current]`). The web
  bind reports `{:web-download-bind? true}` through the same callback.
  The cleanup branches on that key and only unlinks: the desktop delete
  path needs a generation or a graph uuid, and there is no graph to
  switch back to because the web runtime never left the current one.
- **Line count**: +5 logic lines (replacing `(p/resolved nil)`) plus a
  13-line explanatory comment, and +9 lines for the cleanup in
  `<rtc-download-graph!`.
- **Rationale**: The browser db-worker's shared-service (tab master
  election via Web Locks, `worker/shared_service.cljs`) is created ONLY
  when `:thread-api/create-or-open-db` goes through the worker proxy
  (`db_core.cljs/build-proxy-object` → `<init-service!`). Stock Logseq
  guarantees this happens at boot: with zero local repos it auto-creates
  the demo graph, otherwise `restore-and-setup!` opens the startup repo.
  Patch #14 deliberately skips the demo graph in Hypha mode, so a fresh
  browser session (or one whose OPFS was evicted — the
  `:opfs-storage-may-be-cleared` case) boots with NO service and
  `shared-service/*master-client?` stuck at its `defonce` default
  `false`. The first remote-graph download then executes locally in that
  never-elected worker; `prepare-import!` calls the raw
  `create-or-open-db` thread-api fn whose `start-db!` silently no-ops
  behind `(when @shared-service/*master-client? ...)`, and the download
  dies at `:stage :prepare-import` with
  `:db-sync/missing-field {:field :datascript-conn}` — Hypha's primary
  onboarding path (fresh device → download own graph) was broken.

  The fix restores the upstream invariant "a service exists before any
  download": route one `create-or-open-db` through the proxy for the
  download target, which creates the service and runs master election.
  `:sync-download-graph? true` skips initial-data seeding and migration;
  `prepare-import!` (reset? = true) unlinks and recreates the db anyway.
  If another tab already owns the target graph, this tab becomes slave
  and the download invoke is forwarded to the master — better than the
  old behavior, where two service-less tabs would both run downloads
  against the same OPFS pool. Electron branch unchanged.

- **Companion change (NOT a patch)**: none. Uses
  `state/<invoke-db-worker` directly instead of `persist-db/<new` to
  avoid `<new`'s trailing `<export-db` side effect.

- **Additive alternatives considered**:
  - Worker-side fallback ("no service ⇒ act as master" in `start-db!`):
    rejected — without an election nothing guarantees exclusivity; a
    second tab could already own the graph's OPFS pool.
  - Gate the bind on "no graph open yet" (`(nil? (state/get-current-repo))`):
    rejected — a stale localStorage `:git/current-repo` survives an OPFS
    wipe, so the signal is unreliable in exactly the failing scenario;
    the unconditional bind is idempotent for the same graph and matches
    the Electron branch semantics.
  - Revert Patch #14's demo-graph skip: rejected — reintroduces the
    tutorial-content onboarding problem Patch #14 exists to fix.
  - Submit upstream: plausible — the same hole exists upstream for any
    flow that downloads before ever opening a graph; upstream just never
    reaches it because of the demo-graph fallback.

- **Break signal — structural**:
  - `<ensure-download-runtime-bound!` is renamed/removed, or
    `<rtc-download-graph!` stops calling it before
    `:thread-api/db-sync-download-graph-by-id`.
  - `:thread-api/create-or-open-db` stops being the proxy's
    service-(re)init trigger in `db_core.cljs/build-proxy-object`.
- **Break signal — semantic**:
  - Upstream moves master election out of the create-or-open-db proxy
    path (e.g. elects at worker boot). Then the bind becomes redundant —
    verify the fresh-session download story, then drop the patch.
  - `start-db!` stops gating db creation on
    `shared-service/*master-client?`.
- **Detection**:
  - Structural, automatic:
    `rg -c 'HYPHA-PATCH-022' src/main/frontend/handler/db_based/sync.cljs`
    ⇒ `2` (the bind and the cleanup branch)
  - Semantic, manual at triage: the non-electron branch of
    `<ensure-download-runtime-bound!` must invoke
    `:thread-api/create-or-open-db` with `{:sync-download-graph? true}`.
  - Regression guard: tests
    `rtc-download-graph-binds-web-runtime-before-download-test`,
    `rtc-download-graph-delegates-to-worker-download-api-test` and
    `rtc-download-graph-unlinks-db-it-created-when-download-fails-test`
    in `frontend.handler.db-based.sync-test`.
- **On break**:
  - Structural → re-anchor the bind at whatever precedes the download
    invoke.
  - Semantic upstream-merged → remove the web branch and re-verify:
    fresh browser profile → login → download remote graph must succeed.

---

## Patch #25 — Resent txs are acknowledged, not applied twice

- **ID**: HYPHA-PATCH-025
- **Introduced**: Sync-loop investigation after the upstream sync, 2026-11
- **Files**:
  - `deps/db-sync/src/logseq/db_sync/storage.cljs` (`tx-id-journaled?`,
    index on `tx_log.tx_id`)
  - `deps/db-sync/src/logseq/db_sync/worker/handler/sync.cljs` (`apply-tx!`)
  - `src/main/frontend/worker/sync/handle_message.cljs` (`handle-pull-ok!`
    keeps `:tx-id`)
  - `src/main/frontend/worker/sync/apply_txs.cljs`
    (`ack-pending-txs-in-remote-txs!`)
- **Patch form**:
  ```clojure
  ;; server: apply-tx!
  applied-entry? (if (and tx-id (storage/tx-id-journaled? sql tx-id))
                   false
                   (try (boolean (apply-entry tx-entry)) …))
  ;; apply-entry is upstream's wrapper around apply-tx-entry! (2026-12:
  ;; it also collects discussion push events).

  ;; client: apply-remote-txs!, before local txs are reverted and rebased
  (let [_ (ack-pending-txs-in-remote-txs! repo remote-txs)
        local-txs (pending-txs repo)] …)
  ```
- **Line count**: about +10 server, +20 client.
- **Rationale**: On 2026-11-13 the CLI daemon lost a `tx/batch/ok`. The
  watchdog reconnected, the pull returned the client's own txs, and the client
  rebased its pending copies on top. They stayed pending as `:rebase` txs that
  only rewrote `:block/updated-at` and were resent after every reconnect. The
  server applied each resend again (it checked `t-before`, never the tx-id):
  449 rounds, about 18,500 journal entries, which other clients (the iPad)
  received as thousands of remote changes. Each fix ends that loop on its own:
  the server confirms a journaled tx-id without applying it, and the client
  treats its own tx-id in a pull as the acknowledgement.
- **Additive alternatives considered**: stop resending after the watchdog's
  kill limit: hides the stall and leaves the duplicates of the first rounds.
- **Break signal — structural**: `apply-tx!` or `apply-remote-txs!` is
  restructured; `pull/ok` stops carrying `:tx-id`.
- **Break signal — semantic**: upstream adds its own tx-id idempotency → drop.
- **Detection**:
  - Structural, automatic:
    `rg -c 'HYPHA-PATCH-025' deps/db-sync/src/logseq/db_sync/worker/handler/sync.cljs` ⇒ `1`
    `rg -c 'HYPHA-PATCH-025' src/main/frontend/worker/sync/apply_txs.cljs` ⇒ `1`
  - Regression guards: `resent-tx-id-is-confirmed-not-reapplied-test`
    (`logseq.db-sync.worker-handler-sync-test`),
    `pull-ok-own-tx-id-acknowledges-pending-tx-test`
    (`frontend.worker.db-sync-test`).
- **On break**: re-anchor; drop when upstream deduplicates by tx-id.

---

## Patch #26 — Paged pull

- **ID**: HYPHA-PATCH-026
- **Introduced**: Deploy of v0.2.0.0, 2026-11-15
- **Files**:
  - `deps/db-sync/src/logseq/db_sync/storage.cljs` (`fetch-tx-page`)
  - `deps/db-sync/src/logseq/db_sync/worker/handler/sync.cljs`
    (`pull-response`, `pull-page-max-txs`, `pull-page-max-bytes`)
  - `src/main/frontend/worker/sync/handle_message.cljs` (`handle-pull-ok!`)
- **Patch form**:
  ```clojure
  ;; server: at most 2000 txs / 8 MiB per pull/ok; :t is the page end and
  ;; :checksum is sent only with the last page
  ;; client: after applying a page
  (when (and (number? head-tx) (< remote-tx head-tx))
    (request-pull! client remote-tx))
  ```
- **Rationale**: A pull/ok is one WebSocket message and the ws library caps a
  message at 100 MiB. After the 2026-11-13 loop (#25) a browser 18,982 txs
  behind got a 101.5 MB pull/ok, the proxy closed the socket, and the client
  reconnected and pulled again about once a second without catching up.
- **Additive alternatives considered**: raise `maxPayload`: moves the limit,
  keeps 100 MB messages in browser and iPad memory.
- **Break signal — structural**: `pull-response` or `handle-pull-ok!` is
  restructured.
- **Break signal — semantic**: upstream pages the pull itself → drop.
- **Detection**:
  - Structural, automatic:
    `rg -c 'HYPHA-PATCH-026' deps/db-sync/src/logseq/db_sync/worker/handler/sync.cljs` ⇒ `1`
    `rg -c 'HYPHA-PATCH-026' src/main/frontend/worker/sync/handle_message.cljs` ⇒ `1`
  - Regression guards: `pull-response-is-paged-test`,
    `pull-ok-page-behind-the-head-pulls-the-next-page-test`.
- **On break**: re-anchor; drop when upstream pages the pull.

---

## Patch #27 — Sync starts only for a graph bound to the remote of its name

- **ID**: HYPHA-PATCH-027
- **Introduced**: Review of the "Verbinden" flow, 2026-12
- **Files**:
  - `src/main/frontend/handler/db_based/sync.cljs` (`<unbound-remote-graph`,
    `<rtc-start!`)
- **Patch form**:
  ```clojure
  ;; the remote graph that carries repo's name while the local db is not
  ;; bound to it (:logseq.kv/graph-uuid missing or another graph's)
  (defn <unbound-remote-graph [repo] …)

  ;; <rtc-start!
  (cond
    (not start?)   …skip, as upstream…
    unbound-remote (do (log/info :db-sync/skip-start
                                 {:reason :local-graph-not-bound-to-remote …})
                       (<rtc-stop!))
    :else          …start, as upstream…)
  ```
- **Line count**: about +25.
- **Rationale**: The renderer starts sync for every graph whose url is in
  the remote list, and the worker resolves a graph without an id by name
  (`<resolve-start-graph-id`, upstream, there for the CLI). A local graph
  that was never uploaded and only shares its name with a remote one was
  therefore bound to it: the worker wrote the remote id into the local
  client-ops store. Without a `local-tx` the start then stopped silently
  (`:client-op-not-ready`). A graph created for sync whose remote creation
  had failed (created offline; `local-tx` 0) would have connected, pulled
  from tx 0 and pushed its own txs into the foreign graph.

  The local db carries the remote graph's id from the moment it is
  created, uploaded or downloaded (`set-graph-sync-metadata!`,
  `persist-downloaded-graph-metadata!`, both before `<rtc-start!` is
  called), so the check holds for every graph that syncs. The worker's
  lookup by name is left alone; the CLI depends on it.
- **Additive alternatives considered**: remove the lookup by name in the
  worker: changes the CLI's `sync start`.
- **Break signal — structural**: `<rtc-start!` is restructured;
  `:thread-api/get-rtc-graph-uuid` stops returning `:logseq.kv/graph-uuid`.
- **Break signal — semantic**: a flow starts sync before the graph id is in
  the local db (the start is then skipped until the next trigger); upstream
  checks the binding itself → drop.
- **Detection**:
  - Structural, automatic:
    `rg -c 'HYPHA-PATCH-027' src/main/frontend/handler/db_based/sync.cljs` ⇒ `2`
  - Regression guards:
    `rtc-start-skips-a-local-graph-that-only-shares-the-remote-name-test`,
    `rtc-start-starts-a-graph-bound-to-the-remote-of-its-name-test`,
    `unbound-remote-graph-test` (`frontend.handler.db-based.sync-test`).
- **On break**: re-anchor; drop when upstream checks the binding.

---

## Patch #28 — Checksum ignores what client and server hold differently

- **ID**: HYPHA-PATCH-028
- **Introduced**: Review follow-up, 2026-12
- **Files**:
  - `deps/db-sync/src/logseq/db_sync/checksum.cljs` (`checksum-version`,
    `large-title?`, `recycled-eid?`, `recycle-changed-dependent-eids`)
  - `deps/db-sync/src/logseq/db_sync/storage.cljs` (formula version next to
    the checksum, `ensure-current-formula-checksum!` in `open-conn`)
  - `deps/db-sync/src/logseq/db_sync/worker/handler/sync.cljs`
    (`checksum-version` parameter of the snapshot upload; large tx path)
  - `src/main/frontend/worker/sync.cljs` (`reconcile-local-checksum!`)
  - `src/main/frontend/worker/sync/client_op.cljs` (version next to the
    stored checksum)
  - `src/main/frontend/worker/sync/upload.cljs` (`snapshot-upload-url`)
- **Patch form**:
  ```clojure
  ;; checksum.cljs: a title above the offload limit counts as empty
  :block/title (checksum-title value)

  ;; checksum.cljs: what is in the recycle bin does not count. Only the
  ;; root carries :logseq.property/deleted-at; the check follows
  ;; :block/parent, :block/page and :logseq.property/view-for upwards.
  (and …eligible as upstream… (not (recycled-eid? db eid)))

  ;; checksum.cljs, incremental update: a recycled or restored page takes
  ;; its blocks along without the transaction touching them
  base-eids (set/union (touched-base-eids …)
                       (recycle-changed-dependent-eids db-before db-after tx-data))

  ;; storage.cljs / client_op.cljs: the stored checksum names its formula;
  ;; another version is recomputed once when the graph opens
  ```
- **Line count**: about +150 in `checksum.cljs`, +45 elsewhere.
- **Rationale**: Client, stored server value and recomputed server value
  disagreed on the live graph without any data missing, so the checksum
  could not serve as a warning. Upstream only logs a mismatch in dev builds.
  Two causes are in the formula:

  1. **Offloaded titles.** The upload replaces a title above 4096 UTF-8
     bytes with an empty one and stores the text as an asset. The server
     hashed the empty title, every client the full text. On a snapshot
     upload the server also took over the client's checksum, so its stored
     value disagreed with its own data from the start.
  2. **Recycle bin.** A client empties its recycle bin after 30 days with a
     transaction that is not synced (`:persist-op? false`), the server keeps
     everything. `deleted-at` sits only on the recycled root; the emptying
     also removes the subtree or page tree and the views that point at it.

  Both now count the same on both sides: the large title as empty, the
  recycle bin not at all, whether it was emptied or not.

  Because the formula changed, a stored checksum names its version
  (`checksum-version`, 2). A value of another version, or without one, is
  recomputed once: on the server when the graph's conn opens and before an
  incremental update, on the client at graph open. The first open of each
  graph after the update therefore runs one full recompute.
- **Companion**: Patch #29. Emptying the recycle bin used to rewrite, on
  that client only, the title of a live block that referred to something
  in the bin. That was a difference in live content, not in the formula.
- **Additive alternatives considered**:
  - Hash the `large-title-object` instead of the title: the uploading
    client never gets that datom.
  - Sync the emptying of the recycle bin: deletes for all devices, cannot
    be undone, and several clients would compete.
  - Exclude only entities with `deleted-at`: misses the subtree, the page's
    blocks and the views.
- **Break signal — structural**: `checksum-eligible-entity?`,
  `net-tuple-delta`, `append-tx-for-tx-report`, `reconcile-local-checksum!`
  or `snapshot-upload-url` is restructured.
- **Break signal — semantic**: the offload limit changes
  (`frontend.worker.sync.large-title/large-title-byte-limit`; a test
  compares the two); recycling stops marking the root with
  `:logseq.property/deleted-at` or stops linking through `:block/parent` /
  `:block/page`; upstream syncs the emptying of the recycle bin or changes
  the formula itself → drop or bump `checksum-version`.
- **Detection**:
  - Structural, automatic: `rg -c 'HYPHA-PATCH-028'` ⇒ `checksum.cljs` 1,
    `storage.cljs` 2, `worker/handler/sync.cljs` 1, `worker/sync.cljs` 1,
    `client_op.cljs` 2, `upload.cljs` 1; `rg -c 'recycled-eid\?'
    deps/db-sync/src/logseq/db_sync/checksum.cljs` ⇒ `10`.
  - Regression guards: `logseq.db-sync.checksum-hypha-test` (17 tests:
    recycle, empty the bin and restore through the real outliner functions
    with incremental = recompute after every transaction; large titles;
    formula version on the server),
    `local-checksum-of-another-formula-is-recomputed-on-reopen-test`
    (`frontend.worker.db-sync-test`),
    `checksum-and-offload-agree-on-what-a-large-title-is-test`,
    `snapshot-upload-names-the-checksum-formula-test`,
    `checksum-version-roundtrip-test`.
  - Manual, on the live graph: `thread-api/recompute-checksum-diagnostics`
    on a client against `GET /sync/<graph-id>/checksum/diagnostics`, and
    `select key, value from sync_meta` in `data/graphs/<graph-id>/db.sqlite`.
- **On break**: re-anchor. Any change to what is hashed needs a new
  `checksum-version`.

---

## Patch #29 — The recycle gc keeps what live blocks still refer to

- **ID**: HYPHA-PATCH-029
- **Introduced**: Review follow-up, 2026-12
- **Files**:
  - `deps/outliner/src/logseq/outliner/recycle.cljs` (`gc-tx-data`,
    `referenced-from-outside-the-bin?`)
- **Patch form**:
  ```clojure
  ;; gc-tx-data: an expired root is removed only when nothing outside the
  ;; recycle bin refers into its tree
  (keep (fn [entity]
          (let [ids …the root's page tree or block subtree…]
            (when-not (referenced-from-outside-the-bin? db ids)
              ids))))
  ```
- **Line count**: about +20.
- **Rationale**: The gc runs on each client on its own after 30 days and
  is not synced (`:persist-op? false`). Its cleanup turns a reference to a
  removed block into the block's text, in the title of the referring
  block. For a live block that is a change of live content on this client
  only: the server, and every client that has not run its own gc yet, keep
  the reference. Reproduced: delete a page while a block elsewhere refers
  to one of its blocks (deleting a page rewrites links to the page itself
  at once, synced, but not references to its blocks); after the gc the
  client read "see quoted text here", the server "see [[uuid]] here", and
  the checksums differed (Patch #28).

  A root that is still referred to from outside the bin now stays in the
  bin, whole, until the reference is gone. The reference keeps working, as
  it did during the 30 days. Deleting the root permanently by hand is a
  synced operation and unchanged. A reference from inside the bin keeps
  nothing.

  A client that emptied such a root before this patch already holds the
  rewritten title; it agrees with the server again once that block is
  edited (or the graph is downloaded anew).
- **Additive alternatives considered**:
  - Sync the title rewrites of the gc: the gc also runs at graph open,
    before the sync listener is attached, and a client with a wrong clock
    would rewrite for everyone.
  - Rewrite references to a page's blocks when the page is deleted, as
    upstream does for links to the page: loses them on restore, and does
    not cover cut selections with assets, which are recycled so that
    references survive.
  - Hash titles as the gc would rewrite them: hides a real difference and
    depends on the gc's replacement order.
- **Break signal — structural**: `gc-tx-data` is restructured.
- **Break signal — semantic**: upstream syncs the gc, or stops rewriting
  titles in its cleanup → drop.
- **Detection**:
  - Structural, automatic: `rg -c 'referenced-from-outside-the-bin\?'
    deps/outliner/src/logseq/outliner/recycle.cljs` ⇒ `2`.
  - Regression guards: `logseq.outliner.recycle-hypha-test` (3 tests),
    `live-reference-into-the-bin-reads-the-same-on-client-and-server-test`
    (`logseq.db-sync.checksum-hypha-test`).
- **On break**: re-anchor.

---

## Fixes in upstream files without a patch number

Small fixes that live in upstream functions and have no entry above. They
are listed here because they conflicted in the upstream sync of 2026-12.

- **Real upload progress**,
  `src/main/frontend/worker/sync/assets.cljs` (`<put-asset!`,
  `upload-remote-asset!`). `fetch` reports no upload progress, so the
  browser worker PUTs through XMLHttpRequest and broadcasts once per
  whole percent. Upstream now negotiates the upload first
  (`<upload-asset-payload!`: `prepare`, then `proxy`, `present` or
  `direct`). Only its inner `put!` calls `<put-asset!`; the plan requests
  stay on `fetch`. `<put-asset!` resolves to an object with `ok` and
  `status` so upstream's `checked-upload!` works on both. The node
  adapter has no R2 bucket and always answers `proxy`.
  On conflict: keep upstream's negotiation, route `put!` through
  `<put-asset!`, pass `on-progress` down. Guards:
  `upload-remote-asset-reports-xhr-progress-test` and its two siblings in
  `frontend.worker.sync.assets-test`.
- **No nil values in pipeline extra tx data**,
  `src/main/frontend/worker/pipeline.cljs` (`transact-pipeline`).
  `common-util/fast-remove-nils` wraps everything that goes into
  `d/with`, including upstream's journal title format tx data
  (2026-12). On conflict: keep the wrapper around the whole `concat`.
  Guard: `frontend.worker.pipeline-test`.

---

## Retired patches

- **#17 ISO-8601 parsing for datetime properties** and **#19 `rename page`**
  were dropped in the upstream sync of 2026-11, when upstream replaced the
  ClojureScript CLI with the OCaml CLI in `cli/`. Its `Time.parse_time`
  accepts only RFC 3339 with seconds (fractions of any length), `YYYY-MM-DD`
  and epoch ms, and rejects `12.02.2026`. `upsert page --rename` covers the
  rename; the MCP `rename_page` tool now calls it.
- **#23 Quick capture returns the insert promise** and **#24 RTC auto-start
  survives a failed start** were dropped in the upstream sync of 2026-11.
  Upstream's `quick-capture` no longer inserts from a detached timeout, and
  upstream rewrote the RTC auto-start task as a per-event `p/do!` that a
  failed start cannot end. The numbers are not reused.

---

(For new patches: same shape. Mandatory fields: ID, file, patch form, line
count, rationale, additive alternatives considered, break signal structural +
semantic, detection, on break.)

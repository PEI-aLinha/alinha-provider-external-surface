# External Surface

**provider** plugin of [aLinha](https://github.com/PEI-aLinha/alinha). It lives in the main repo as a
submodule at `plugins/provider/external-surface` and is built together with the core into a single deployable.

```
backend/    Kotlin — Spring Modulith module pt.alinha.externalsurface
  api/        «api» contract (the only synchronous access for other plugins)
  events/     published events
  internal/   everything else — private
  resources/db/migration/externalsurface/   Flyway migrations (schema externalsurface)
frontend/   React — @alinha/plugin-external-surface (routes + menu, read by the shell)
worker/     Python — collector (providers only)
plugin.yaml manifest
```

## Development

This repo **does not build on its own**. Work inside a checkout of the main repo:

```bash
git clone --recurse-submodules git@github.com:PEI-aLinha/alinha.git
cd alinha/plugins/provider/external-surface
git switch -c feat/<topic>
# ... code ...
git push -u origin feat/<topic>      # PR in this repo
```

Run the tests (from the main repo root):

```bash
./gradlew :external-surface:test :app:test              # plugin tests + module verification
pnpm --filter @alinha/plugin-external-surface typecheck
```

Events: a control is announced as satisfied (`EvidenceCollected`) only when every check that feeds it could run on every
host: with an `UNKNOWN` (or a truncated result), only failures are announced for it. The exception is an `UNKNOWN` the
worker marks `details.byDesign`: no DKIM key under any common selector (all of them answered), a domain that is not its
own DNS zone, MTA-STS on a domain without mail. These still hold the control back, because their cause cannot be told
apart or may pass: `timeout`, `check_error`, `dns_unavailable`, `unreachable`, `tls_invalid`, `no_address` (also a host
that does not exist), `not_public`, `no_modern_tls`, `no_expiry`, `probe_unavailable`. Deactivating, or authorizing a new
domain, publishes `EvidenceWithdrawn`.

Controls: `ControlMapping` reads which controls a check is evidence for from the evidence maps of every offered framework
(`frameworks/<framework>/evidence-vN.yaml`: NIS2/QNRCS and essential practices), and stores the sum of their
`mappingVersion` with each row. The informational checks `caa` and `dnssec` are mapped to `PR.SP-1-B`, but they are
recommendations: only a pass is announced as `SATISFIED`. A failed one is stored and shown as advice, never published
(so it cannot become a gap for an SME), and an unchecked one does not hold the control back for the other checks.

## Rules

- Code, comments and commits in English; user-visible UI text in Portuguese.
- Backend: only use `pt.alinha.pluginapi`, the core's named interfaces (`core.tenant`, `core.access`,
  `core.audit`, `core.jobs`, `core.compliance`, `core.aigateway`) and other plugins' `api`/`events`.
- Frontend: only import `@alinha/plugin-sdk`, `@alinha/ui`, `@alinha/api-client`.
- Migrations: `V<yyyyMMddHHmmss>__<description>.sql` (the timestamp avoids collisions between plugins).
- Keep `plugin.yaml` and `*Plugin.kt` in sync (published/consumed events, permissions).

## Definition of Done

- [ ] Endpoints have `@RequiresPermission`
- [ ] Writes go to the Audit Trail in the same transaction
- [ ] Queries are filtered by `TenantContext`
- [ ] Tests pass and CI is green (including the main repo's `ModularityTest`)

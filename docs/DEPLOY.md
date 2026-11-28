# Deploying CrateSync

CrateSync runs at https://music.beric.ca. The server is `cratesync.service` on macmini-2018, listening on `127.0.0.1:4420`. The `beric-mini` Cloudflare tunnel carries the hostname to that port, and the beric.ca edge gate asks for a sign-in before any request reaches it.

The library stays in each browser (persisted in IndexedDB). The Ktor JVM server (`:server`) holds no user data: it serves the versioned Kotlin/Wasm client at `/` (redirecting legacy `/studio/` URLs to `/`) and exposes `/api/health` plus the two authenticated Gemini AI endpoints.

## Deploy a new version

```bash
deploy/deploy-mini.sh
```

Use `deploy/deploy-mini.sh --built` to publish already built `:server:shadowJar` and `:composeApp:wasmJsBrowserDistribution` artifacts. Set `MINI_HOST` (e.g. `MINI_HOST=macmini-ts`) to pin the SSH alias.

`deploy/deploy-mini.sh` refuses a dirty tree, so what runs is always a commit. It builds the Ktor shadow JAR (`:server:shadowJar`) and Kotlin/Wasm production bundle (`:composeApp:wasmJsBrowserDistribution`), uploads both with SHA-256 verification to `/opt/stacks/cratesync/`, switches the `web/current` and `server/current.jar` symlinks, installs `deploy/cratesync.service`, restarts it, and verifies:

- `GET http://127.0.0.1:4420/api/health` answers `200 OK`
- `GET http://127.0.0.1:4420/` returns the entry page pinned to `<base href="/releases/<sha256>/">`
- `index.html`, `cratesyncWeb.js`, `firebase-applet-config.json`, and every `*.wasm` match byte-for-byte
- `GET http://127.0.0.1:4420/studio/` permanently redirects to `/`

If any check fails, the script restores the previous symlinks and systemd unit automatically. The deployed commit is written to `/opt/stacks/cratesync/DEPLOYED`.

Earlier release directories under `/opt/stacks/cratesync/web/releases/` remain immutable so tabs opened before a deploy continue fetching their exact pinned assets.

## What lives on the mini

| Path | What it is |
| --- | --- |
| `/opt/stacks/cratesync/server/current.jar` | Symlink to the active Ktor fat JAR under `server/releases/`. |
| `/opt/stacks/cratesync/web/current` | Symlink to the active Kotlin/Wasm release under `web/releases/<sha256>/`. |
| `/opt/stacks/cratesync/env` | `GEMINI_API_KEY` and `GEMINI_ALLOWED_EMAILS`, mode 600. Never copied from this repo and never overwritten by a deploy. Without it the AI endpoints answer 503 and the rest works. |
| `/etc/systemd/system/cratesync.service` | The unit, installed from `deploy/cratesync.service`. |

```bash
ssh macmini-ts 'systemctl status cratesync --no-pager | head -5; cat /opt/stacks/cratesync/DEPLOYED'
ssh macmini-ts 'journalctl -u cratesync -n 50 --no-pager'
```

## What makes the hostname work

These were set once, on 2026-11-26. A new hostname needs all of them again.

1. **Tunnel rule.** `music.beric.ca` to `http://localhost:4420` in `services/tunnels/mini/config.yml` in the homelab repo, copied to `/opt/stacks/tunnel/config.yml` on the mini, then a restart of `beric-mini-tunnel`.
2. **DNS.** `bun run tunnel route beric-mini music.beric.ca` in `services/tunnels` of the homelab repo.
3. **Edge gate.** Every `*.beric.ca` host is behind the gate without any setup. The entry in `services/beric-gate/edge/hosts.ts` only names the box on the gate's offline page.
4. **Google sign-in.** The Firebase project `gen-lang-client-0484635733` has to know the origin in three places, or the Drive sign-in fails:
   - Authentication, Settings, Authorized domains: `music.beric.ca`
   - the browser API key's HTTP referrers: `https://music.beric.ca/*`
   - the reCAPTCHA Enterprise key that App Check uses: `music.beric.ca`
5. **YouTube.** Push to YouTube needs the YouTube Data API v3 switched on for the same project: `gcloud services enable youtube.googleapis.com --project gen-lang-client-0484635733`. This is per project, not per hostname.

## Roll back

Check out the commit to return to and run `deploy/deploy-mini.sh`. To take the site down, `sudo systemctl disable --now cratesync` on the mini, and `bun run tunnel unroute music.beric.ca` in the homelab repo to drop the DNS record.

# KNU HTTPS gateway

Caddy ships **inside the Server Manager application bundle**, together with its Apache-2.0 license. End users do not install Caddy, run a preparation command, or download a helper executable on first launch. The DMG remains the distribution format.

## Install and connect

1. Install Server Manager from the DMG and launch it. The manager finds its bundled Caddy and creates `config/gateway.json` in its persistent data directory.
2. Start the KNU server. The manager launches local HTTP API, HTTPS Caddy and worker. Network settings show the resulting HTTPS app/MCP addresses.
3. For private/VPN testing, connect the computer and phone using the external VPN application. Automatically generated gateway hosts follow detected IPv4 routes on server start, including VPN routes when present. Restart/start the server if interfaces change. VPN setup is not a manager feature.
4. With the default local CA, install and trust **only the displayed `root.crt`** on the connecting device. Never transfer `root.key` or disable certificate/hostname validation. The current Android test APK accepts user-installed CAs; a public-service app should use publicly trusted certificates.

Certificates and keys live under the data directory's `caddy/`, not the app bundle. They survive app updates/moves. Existing operator host, issuer and HTTPS-port choices survive updates; the executable path is repaired to the current bundle. If no usable network route exists at first launch, the manager still creates a loopback HTTPS endpoint without needing Internet access. Initial settings use port 8443 and a local CA. The actual domain/DNS/public reachability must be configured separately when deploying publicly.

## Build and bundle

`npm run bundle` stages Caddy as part of the normal runtime, then builds the application/DMG. `npm run setup:dev` also prepares the same Caddy runtime for repository execution. Caddy 2.11.9 downloads occur **at build/setup time only** from official GitHub releases, verified against pinned SHA-256 digests. A verified build cache supports offline rebuilds. Packaging retains `runtime/caddy/{caddy,LICENSE,release.json}` (Windows uses `caddy.exe`). Release compilation rejects a missing binary or license.

## Production domain configuration

After preparing an externally reachable server and domain DNS, an operator can update the existing auto-generated gateway configuration:

```bash
python3 server/deploy/configure_gateway.py --data-root '/absolute/manager-data-directory' --hosts knu.example.com --https-port 443
```

This optional operator command changes hosts/port/certificate issuer; it does not install software or download anything. Restart KNU from the manager afterwards. Public certificate automation requires the corresponding DNS and network validation to work. Port 443 may require deployment-specific OS service privileges; do not run the whole AI stack as root to solve that. Caddy's automatic HTTP redirect is disabled; clients use HTTPS. The domain is not registered/provisioned by the manager.

`config/network.json` contains the internal API port only. `config/gateway.json` stores the certificate hosts, HTTPS port, certificate mode and bundled executable path. `autoHosts: true` is used only for automatically generated settings. Explicit operator configuration sets it false so detected network routes cannot overwrite a production domain. The generated `config/Caddyfile` follows the current API port and should not be edited directly.

## Verification

Fresh data-directory startup initializes bundled Caddy without a download/preparation step. Tests cover app relocation, preserving operator domains, changing default network addresses, offline initialization, verified packaging and license retention, local HTTPS with certificate validation, original image links/bytes, SSE flushing, management access restrictions, port changes and failure rollback. Device CA installation and actual phone connectivity are separate device-side steps.

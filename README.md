# SPy-check

An Android app that looks for spy apps and shows who your apps talk to.

**Get the app:** open [Releases](https://github.com/Jerop0/SPy-check/releases), download `SpyCheck.apk` on your phone and open it. It needs Android 8 or newer and no root.

## What it does

| | |
|---|---|
| **Check** | Compares every installed app with a public list of known spy apps. Points out hidden apps, apps from outside a store, and apps that can read your screen, messages or notifications. Checks the phone for root, added certificates, USB debugging, a missing screen lock and old updates. |
| **Network** | Shows which app connects to which server, when, and how much it sends. Can block an app's internet. |
| **Records** | Logs camera and microphone use while the monitor is on. Shows each app's data use in the last 7 days. |
| **Account** (optional) | End-to-end encrypted backup, sync between phones, family view, claims and subscriptions. |

## What it cannot do

- Prove that a phone is clean. Rare, very advanced spyware hides from every app.
- Read encrypted traffic. It shows where data goes, not what is in it.
- Show connections from before the monitor was turned on.
- Run next to another VPN. Android allows one at a time.

## Privacy

The checks run on the phone and need no account. The monitor is a VPN that ends inside the phone; traffic goes straight to its destination and never to our server. Cloud data is encrypted with a recovery code that the server never receives. A family sees only whether a phone passed its check, and only if that person switches it on.

## Code

| Folder | Contents |
|---|---|
| `core/` | Detection rules, the TCP/UDP relay behind the monitor, encryption and sync. Plain Kotlin, tested without a phone. |
| `app/` | The Android app. |
| `server/` | The API: Node 24, TypeScript, PostgreSQL. |
| `deploy/` | Isolated Docker setup for a shared server. |
| `tools/` | Test harness, spy-app list converter, CI helpers. |

Every push to `main` is built and tested by GitHub Actions, then released and deployed. Nothing is compiled or tested on the server. See [docs/SETUP.md](docs/SETUP.md) for the settings and [docs/PLAY_STORE.md](docs/PLAY_STORE.md) for Google Play.

## Credits

Spy app indicators: [stalkerware-indicators](https://github.com/AssoEchap/stalkerware-indicators) by Echap, [CC BY 4.0](https://creativecommons.org/licenses/by/4.0/), converted with `tools/build_ioc.py`.

If you think someone is spying on you, removing their app can alert them. Help is listed at [stopstalkerware.org](https://stopstalkerware.org/resources/).

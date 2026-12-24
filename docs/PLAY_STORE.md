# Google Play declarations

Google reviews these by hand. The answers below describe what the app really does.

| Question | Answer |
|---|---|
| Privacy policy | `https://YOUR-SERVER/privacy` |
| Account deletion page | `https://YOUR-SERVER/delete-account` |
| `QUERY_ALL_PACKAGES` | Core purpose is device security: the app must see every installed app to find spy apps. The list never leaves the phone, except inside backups that are encrypted on the phone. |
| `VpnService` | Core feature is device security. The VPN ends on the phone, shows the user which apps connect where, and can block apps the user picks. No traffic is redirected, changed, collected or used for ads. The Network page explains this before the permission question. |
| Foreground service, special use | Keeps the on-device VPN running that lists network connections. Started and stopped by the user. |
| `PACKAGE_USAGE_STATS` | Optional, switched on by the user. Shows data use per app and names the app on the screen in the camera and microphone log. |

## Data safety form

| Data | Collected | Purpose | Notes |
|---|---|---|---|
| Email, name | Only with an account | Account | Deletable |
| Purchase history | Only with a subscription | Account | Status and end date |
| Installed apps, app activity | Only in backups | App function | End-to-end encrypted, not readable by the developer |
| Device or other IDs | Only when signed in with push messages | App function | Firebase messaging token |
| Government ID, photos | Collected by Didit during a claim | Fraud prevention | The developer receives only the result |

Data is encrypted in transit. Nothing is shared for advertising.

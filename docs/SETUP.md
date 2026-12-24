# Setup

The app works without any of this. Each part below switches on when its settings exist. Until then it is off, and the app or the workflow says so.

Add **secrets** and **variables** in GitHub under *Settings → Secrets and variables → Actions*. Never commit real values: this repository is public.

## 1. Signing key (do this first)

Without it, each build is signed with a different throwaway key, and people must uninstall the app before every update. Make the key once, on your own computer:

```bash
keytool -genkeypair -keystore release.jks -alias spycheck -keyalg RSA -keysize 4096 -validity 10000
```

Keep `release.jks` and its password safe. If you lose them, you cannot update the app any more.

| Secret | Value |
|---|---|
| `ANDROID_KEYSTORE_BASE64` | Output of `base64 -w0 release.jks` |
| `ANDROID_KEYSTORE_PASSWORD` | The keystore password |
| `ANDROID_KEY_ALIAS` | `spycheck` |
| `ANDROID_KEY_PASSWORD` | The key password (usually the same) |

## 2. Server

You need Docker with the compose plugin on the server, and a domain name that points to it.

Everything lives in `~/spycheck` as its own Docker project named `spycheck`: its own PostgreSQL container, network and volumes, with memory limits. The database has no open port. The API listens on `127.0.0.1:8787` only, so your other projects are not touched.

| Secret | Value |
|---|---|
| `VPS_HOST` | Address of the server |
| `VPS_USER` | A user that may run `docker`, ideally one made for this project |
| `VPS_SSH_KEY` | Private SSH key of that user, made for this purpose |
| `VPS_KNOWN_HOSTS` | Output of `ssh-keyscan your-server`; compare the fingerprint with the one the server shows |
| `SERVER_ENV` | The filled-in contents of [`deploy/env.example`](../deploy/env.example) |

| Variable | Value |
|---|---|
| `SPYCHECK_API_URL` | The public address, for example `https://spycheck.example.com`. The app needs it at build time. |
| `VPS_PORT` | Only if SSH does not use port 22 |

Add one site to the web server you already run. For Caddy:

```
spycheck.example.com {
    reverse_proxy 127.0.0.1:8787
}
```

For nginx, inside a `server` block with your certificate:

```
location / {
    proxy_pass http://127.0.0.1:8787;
    proxy_set_header X-Forwarded-For $remote_addr;
    client_max_body_size 12m;
}
```

If the new version does not become healthy, the deployment goes back to the previous one. The database is dumped once a day to the `spycheck_backups` volume, and seven days are kept.

### Server settings

| Name | Needed for | Notes |
|---|---|---|
| `POSTGRES_PASSWORD` | always | Letters and digits only. Changing it later does not change the existing database's password. |
| `APP_SECRET` | always | At least 32 characters |
| `PUBLIC_URL` | always | |
| `SMTP_URL`, `MAIL_FROM` | sign-up, password reset, web deletion | Without it nobody can create an account |
| `REQUIRE_SUBSCRIPTION` | | `false` gives everyone all features |
| `CLAIM_WAIT_DAYS` | | Days an owner has to object, 7 by default |
| `GOOGLE_SERVICE_ACCOUNT` | subscriptions, push messages, Play Integrity | |
| `PLAY_RTDN_AUDIENCE`, `PLAY_RTDN_SERVICE_ACCOUNT` | instant subscription changes | Set both or neither |
| `REQUIRE_PLAY_INTEGRITY` | | `true` allows claims only from the original app |
| `DIDIT_API_KEY`, `DIDIT_WORKFLOW_ID`, `DIDIT_WEBHOOK_SECRET` | claims | Set all or none |

## 3. Google Play

1. In [Google Cloud](https://console.cloud.google.com), create a project and enable the *Google Play Android Developer API*, *Play Integrity API* and *Firebase Cloud Messaging API*.
2. Create a service account and a JSON key. Put the base64 form into `GOOGLE_SERVICE_ACCOUNT` (inside `SERVER_ENV`).
3. In the Play Console, invite the service account under *Users and permissions* and allow it to view financial data and manage orders and subscriptions, and to release to testing tracks.
4. Create two subscriptions, each with a monthly and a yearly base plan: `spycheck_premium` and `spycheck_family`.
5. For instant updates, create a Pub/Sub topic, let `google-play-developer-notifications@system.gserviceaccount.com` publish to it, and name it under *Monetization setup*. Add a push subscription to `https://YOUR-SERVER/webhooks/google-play` with authentication switched on. Put its audience and service account email into `PLAY_RTDN_AUDIENCE` and `PLAY_RTDN_SERVICE_ACCOUNT`.

| GitHub setting | Kind | Value |
|---|---|---|
| `PLAY_SERVICE_ACCOUNT` | secret | The same key, to upload releases |
| `PLAY_TRACK` | variable | `internal` by default |
| `PLAY_RELEASE_STATUS` | variable | `draft` by default; `completed` once the app is published |
| `PLAY_CLOUD_PROJECT` | variable | The Cloud project number, for Play Integrity |

The first bundle of a new app must be uploaded by hand in the Play Console.

## 4. Push messages

Add an Android app with the package name `app.spycheck` to a [Firebase](https://console.firebase.google.com) project, best the same Google Cloud project. Copy these values from its `google-services.json` into GitHub **variables**. They are not secret. Without them the app looks for messages every few hours.

| Variable | In `google-services.json` |
|---|---|
| `FIREBASE_APP_ID` | `mobilesdk_app_id` |
| `FIREBASE_API_KEY` | `current_key` |
| `FIREBASE_PROJECT_ID` | `project_id` |
| `FIREBASE_SENDER_ID` | `project_number` |

The service account must belong to this Firebase project.

## 5. Didit

1. In the [Didit console](https://business.didit.me), create a workflow with an ID check, liveness and face match. Its id is `DIDIT_WORKFLOW_ID`.
2. Create an API key under *Developers → API keys*: `DIDIT_API_KEY`.
3. Add a webhook destination `https://YOUR-SERVER/webhooks/didit`, version v3, for the event `status.updated`. Its secret is `DIDIT_WEBHOOK_SECRET`.

Only the result of a check is stored. When a claim is decided, or an account is deleted, the server asks Didit to erase the documents.

## How claims work

A family has an owner, helpers and members. If the owner is gone, a helper can claim the family:

1. The helper proves their identity with Didit. The owner is told by push and email.
2. The owner has 7 days to object in the app. One tap ends the claim.
3. Without an objection the helper becomes the owner, and the old owner stays as a member.

## Updating the spy app list

```bash
python3 tools/build_ioc.py ioc.yaml watchware.yaml app/src/main/assets/ioc.tsv
```

# 9Drive Mobile App + Auto Backup

Android app (Capacitor 7, appId `com.kasim.ninedrive`) for Kasim's self-hosted 9Drive.
Server: https://whacky-dwindle-overfull.ngrok-free.dev (UserLAnd Ubuntu on the same phone).

## What it does
- **Independent app, bundled UI** — the APK contains its own dark-premium screens
  (Sign in, Files + folders + search, Upload, Storage/quota per account, Auto backup).
  It never opens the website; the ngrok URL is only the background API endpoint
  (`/api/auth/login`, `/api/files`, `/api/storage/summary`, `/api/uploads`,
  `/api/api-keys`), called with JWT bearer auth + `ngrok-skip-browser-warning` header.
- **Auto backup** (native Kotlin + WorkManager): every ~6 hours scans Camera
  (`DCIM/Camera`), Screenshots, and optionally Downloads via MediaStore, and uploads
  new files to `POST /api/v1/uploads`. 9Drive divides them across the 10 connected
  Google accounts automatically. Already-uploaded files are remembered on-device
  (MediaStore ID + size + modified date) and never re-uploaded.
- Toggles: folder selection, Wi-Fi only (default ON), charging only (default OFF).
  "Back up now" ignores the Wi-Fi/charging toggles. Max 100 files per run; the rest
  continue next run. A notification shows progress while uploading.
- The API key is stored in EncryptedSharedPreferences on the phone only. It is never
  in this code. Nothing is ever deleted from the phone.

## Build the APK (pick one)
### Option A — GitHub Actions (no laptop load)
Repo: **kpm1598/9drive-mobile** (private; Kasim approved this new repo 2026-12-10).
Every push to `main` builds automatically.
1. GitHub → kpm1598/9drive-mobile → Actions → "Build 9Drive APK" (latest run).
2. Download the `9drive-debug-apk` artifact, unzip, install `app-debug.apk` on the phone.

Note: launcher/splash PNGs and `gradle-wrapper.jar` are **not stored in the repo**
(the push route is UTF-8 text only). CI regenerates the icons with
`scripts/generate-icons.py` (Pillow) and installs Gradle 8.11.1 via
`gradle/actions/setup-gradle` instead of using the wrapper jar. For a local
Android Studio build from a fresh clone, run `pip install pillow` +
`python3 scripts/generate-icons.py` once, and let Android Studio/Gradle
regenerate the wrapper.

### Option B — Android Studio on laptop
1. `npm install` then `npx cap sync android`
2. `npx cap open android` → Build → Build APK(s), or `cd android && gradlew assembleDebug`
   (Windows: `gradlew.bat assembleDebug`).

## First-time setup on the phone
1. Make sure the 9Drive server is running (UserLAnd Ubuntu → `bash NGROK_9DRIVE.sh`).
2. Install + open the app → sign in with your 9Drive email/password.
3. Backup tab → **Grant photo/video permission** → Allow.
4. Tap **Create backup key & save it** (one tap — no copying keys around), check your
   folder/Wi-Fi/charging toggles → **Save settings**.
5. Tap **Back up now** for the first run and watch the notification + status line.
   First run uploads everything in the selected folders (100 files per run, newest
   first) — on Wi-Fi with the charger plugged in is best.

## Honest limits
- Backup only works while the 9Drive server is running in UserLAnd on this phone.
  If Android kills UserLAnd, uploads fail and retry automatically with backoff.
  Set UserLAnd battery to **Unrestricted** (Settings → Apps → UserLAnd → Battery).
- ngrok free tier has bandwidth limits; very large videos may be slow or fail and
  will retry. Uploads stream phone → ngrok → back to the same phone's server.
- Backed-up files land in Google **Drive** (the `9drive` folder of whichever account
  had space), not in Google Photos — no Photos search/memories for these copies.
- Debug APK: fine for personal use, not Play Store signed.

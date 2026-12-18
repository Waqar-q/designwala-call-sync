# Designwala Call Sync

Rebranded and patched call-log sync app for Tech Cluster / DesignWala (Indore).

Derived from [MarkoBL/AndroidCallLogSync](https://github.com/MarkoBL/AndroidCallLogSync)
(GPL-3.0). This fork keeps the original LICENSE and marks all changes below.

## Changes from upstream

1. **Branding** — app name `Designwala Call Sync`, Designwala navy/gold/blue
   colours (`assets/brand/brand.json`), Designwala logo as launcher icon and
   toolbar logo. Application id `com.designwala.callsync`.
2. **SIM slot in payload** — each call log entry now includes `SIM`, the physical
   SIM slot index (0 or 1), resolved from `subscription_id` through
   `SubscriptionManager`. This lets the server keep logs from only one SIM.
   Use `?sim=<slot>` on the endpoint URL to filter.
3. **UI freeze fix** — the endpoint test no longer joins the network thread on
   the UI thread, so a phone with a long call history does not freeze/close.
   Background worker joins as before.
4. **HMAC-SHA256 signing** — each POST payload is signed with a shared secret
   and sent as `?sig=<hex>`; the endpoint rejects unsigned/forged requests.
5. **Fixed daily schedule** — the 15-minute periodic worker is removed. An
   exact alarm (`setExactAndAllowWhileIdle`) fires at 11:15 local every day,
   compiled into the app; the time is not editable by staff. Works with
   battery optimisation ON. A wake lock keeps the POST alive.
6. **Designwala branded home screen** — logo, title, subtitle, navy gradient
   background, gold status card showing last sync and the fixed 11:15 next sync.
7. **Poppins font** (Regular/Medium/SemiBold/Bold) bundled in `res/font` and
   applied theme-wide. Brand colours applied to toolbar, themes, controls and
   dialogs (day and night).
8. **Minimal settings UI** — only endpoint, SIM choice, Enable Sync and Test
   on the main screen; token/last-id/device-name and reset are collapsed under
   "Advanced (optional)". A `SIM for call logs` selector (SIM 1 / SIM 2 / Both)
   overrides any `sim=` in the stored URL.
9. **Latest Android compatibility** — `SCHEDULE_EXACT_ALARM` declared for the
   11:15 alarm (Android 12+), `PendingIntent.FLAG_IMMUTABLE`, explicit
   `android:exported` on all receivers/activities, boot receiver reschedules
   the alarm.
10. **Logo placement** — launcher icon uses the cropped brand mark only;
    the home screen shows the full Designwala logo with preserved aspect ratio
    (`fitCenter`), inside a navy/gold layout.
11. Build fixes — removed dead `jcenter()`, Gradle/AGP unchanged.

## Endpoint

```
https://script.google.com/macros/s/<DEPLOYMENT_ID>/exec?sim=1
```

`sim` is optional; omit it to receive both SIMs.

## Privacy

The app only posts call logs to the endpoint configured in Settings. No other
data is collected. The server stores aggregate-only data for the dashboard.

## Build

GitHub Actions workflow `.github/workflows/build-apk.yml` builds a debug APK on
push / manual dispatch. Download the artifact `designwala-call-sync-apk`.

11. **Pinterest-inspired flat design** - warm off-white canvas, plum/navy text, generous 16-24dp radii, hairline borders, no shadows, circular gold accent chips, gold 16dp-radius button.

12. **Recording sync** - finds call-recording audio files in shared storage and uploads them at the hourly run. On office Wi-Fi/Ethernet it posts straight to the LAN PC first; on mobile data or other networks it uses the public HTTPS endpoint. Requires READ_MEDIA_AUDIO (or SAF folder grant) and the recording upload token. The app does not record audio itself; the employee's recorder (built-in dialer / JemRec / etc.) creates the files.

13. **Retry until online** - if the hourly :15 sync fails (e.g. no internet or server down), it retries every 15 minutes up to 24 times (6 hours). Success resets the counter; after the cap it waits for the next hourly :15 run.

14. **Recording diagnostic** - each sync (and the Sync NOW button) sends a small report of MediaStore audio files the app can see to /api/recordings/diag for troubleshooting OEM recorders that hide files in app-private folders.

15. **Any-folder recording discovery** - scans MediaStore audio and the user-granted folder (SAF) via one metadata cursor per folder (no per-file DocumentFile calls), sorts newest-first by the date/time in the filename, and uploads only files matching an office-SIM call window. Upload works over LAN on Wi-Fi and over public HTTPS on mobile data (v1.2.11+).

16. **Setup check on home screen** - permission/token/folder/internet/last-sync at a glance (last recording sync updates even when a backlog pass stops at the cap). Stable recording folder identity (Device Name + Number, not random token). Recording uploads carry mtime for server-side dedupe.

17. **Dialog buttons** - explicit navy (day) / white (night) text for endpoint and other preference dialogs so OK/Cancel can never wash out into a white background.

18. App display name changed to **Designwala Leads App** (v1.1.3).

19. **Endpoint test off the UI thread** - the whole call-history read/JSON encode runs on a background thread when saving the endpoint or tapping Test, so phones with long histories no longer freeze/close. Dialogs are posted back to the UI thread.

20. **Recording folder persistence** - SAF picker requests read+write persistable flags, URI is saved immediately and the settings chip is restored (with a persisted-permission check) whenever the screen is recreated after backgrounding. If an OEM refuses persistence, the chip says so explicitly instead of silently clearing.

21. **Hourly incremental sync + edge cases** - alarm hourly at :15 (watermarks make no-op runs cheap). One uploader at a time, 100 files/pass (500 on office LAN while plugged in), 401 stops the pass, zero-byte files skipped, uploaded files remembered; works on Wi-Fi and mobile data.

22. **Stable signing key** - pp/designwala-debug.p12 (committed) signs every build, so updates install over the previous APK and keep settings + SAF folder grants.

23. **SAF mtime=0 fix** - files whose provider reports no modified time are no longer skipped when the watermark is 0 (v1.1.8).

24. **Onboarding + fast folder scan** (v1.2.10-v1.2.13) - fresh launches request Call Log / Audio / Phone State permissions automatically and show the battery-optimisation dialog once; the Vivo 1,600-file recording folder is read in one cursor query and sorted by filename timestamp (newest first); Wi-Fi uses the direct LAN endpoint and falls back to the public HTTPS endpoint if the LAN is unreachable; home screen refreshes its last-sync line after a manual recording pass; 429 rate-limit responses are retried after a 3s pause (server allows 1,800 uploads/min per device).

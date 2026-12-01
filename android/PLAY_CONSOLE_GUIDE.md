# ASCII Cam on Google Play: walkthrough

Written 30 November 2026. Package `com.asciicam.myapp` (the code's namespace stays `com.asciimatrixcam.app`), version 1.0.0 (versionCode 1).
Play Console moves its menus around now and then; if a button isn't exactly where this says,
look for the same words nearby.

| Stage | Who | Status |
|---|---|---|
| Release bundle, signed with the upload key | Claude | Done: `./release.sh` → `app/build/outputs/bundle/release/app-release.aab` |
| Privacy policy page | Claude | Done: https://00shahaf.github.io/DF-Studio-Public-Docs/ascii-cam/ |
| Listing text, icon, feature graphic | Claude | Done: `store/` |
| Phone screenshots | Claude, from your photos | Done: `store/screenshots/`, uploaded |
| 1. Create the app | You | Done |
| 2. API robot access | You | Done (admin) |
| 3. Upload listing + bundle | Claude, `store/upload_to_play.py` | Done (build 1 is a draft on closed testing) |
| 4. Store settings + App content forms | **You**, in the browser | About 20 minutes; answers below |
| 5. Closed test with 12 testers for 14 days | You | Personal accounts need this before production |

The upload key is in `~/Documents/ASCII CAM Upload Key/` (outside the public repo). **Back that
folder up.**

---

## 1. Create the app (only the account owner can)

Play Console → **Create app**:
- App name: **ASCII Cam: Matrix Rain Camera**
- Default language: **English (United States) – en-US**
- **App**, **Free**
- Tick the two declarations → **Create app**

## 2. Give the API robot access

**Users and permissions** → find `play-listing-uploader@i-parked-here-9cae1.iam.gserviceaccount.com`
→ **App permissions** → **Add app** → ASCII Cam → same permissions as the other apps (everything
except admin) → **Apply** → **Save**. (Skip this if the robot has account-wide access; Claude
can check.)

## 3. Claude uploads the listing (and later bundles)

`~/.cache/hip-play-venv/bin/python store/upload_to_play.py` does a dry run (everything, then
discards); with `--commit` it keeps it: en-US name and descriptions, icon, feature graphic,
screenshots, contact email, and the bundle as a **draft** on closed testing (`alpha`).

**Done 30 November 2026:** listing, icon, feature graphic, contact email and build 1 (draft on
closed testing) are uploaded. Never use internal testing.

The first time a bundle is added, Play asks to turn on **Play App Signing**. Accept the default
(Google generates and protects the app signing key).

## 4. Browser-only settings

### Store settings (Grow users → Store presence → Store settings)
- **App category:** Photography
- **Tags:** Camera, Photo effects (or the nearest offered)
- **Contact email:** dumpsterfirestudio.art@gmail.com

### App content (Policy and programs → App content)

- **Privacy policy:** `https://00shahaf.github.io/DF-Studio-Public-Docs/ascii-cam/`
- **Ads:** No, my app does not contain ads.
- **App access:** All functionality is available without special access.
- **Content rating:** start the questionnaire, enter the contact email, category
  **All other app types** (it's a camera, not a game, not social). Answer **No** to violence,
  sexuality, language, controlled substances, gambling, and No to "users can interact or
  exchange content" (photos and videos stay on the phone; the user may share them with other apps
  themselves, which doesn't count). Shares location: No. Digital purchases: No.
- **Target audience:** 13–15, 16–17 and 18+. (Under 13 would bring the Families policy and extra
  review for no gain.) Appeals to children: No.
- **Data safety:** "Does your app collect or share any of the required user data types?" →
  **No**. That's accurate: the app has no internet permission at all, so nothing can leave the
  phone. Photos and videos saved to the phone's own gallery are not "collected" in Google's
  sense (collected means sent off the device). Then **Save**.
- **Advertising ID:** No (the app doesn't use it).
- **Government apps, Financial features, Health, News app:** No / none.
- **Permissions:** CAMERA and RECORD_AUDIO need no special declaration form.

## 5. Closed testing (personal developer accounts)

Google requires 12+ testers opted in for 14 days in a row on a **closed** test before you can
apply for production. Same as for Find My Car and Radio World:

1. **Test and release → Testing → Closed testing** → **Create track** (or use "Closed testing - Alpha").
2. **Countries / regions** → add all.
3. **Testers** → an email list or the Google Group from your testing service.
4. Open the draft release **1** (already uploaded) → **Edit** → release notes (below) →
   **Next** → fix any red errors → **Save** → **Start rollout to Closed testing**.
5. **Publishing overview** → **Send changes for review**.
6. After 14 days with 12+ testers, the Dashboard shows **Apply for production**.

Release notes for 1.0.0:

```
<en-US>
First release: live ASCII, block and Matrix rain camera, photos and videos with sound, pinch to zoom.
</en-US>
```

---

## Screenshots

Play needs at least 2 phone screenshots (Claude will make 4–6, 1080×2408). They have to show the
real app, so they're taken on the phone: point the camera at something with a clear shape (a
face is best, or a plant, a lamp, a window) in good light, and tell Claude. Claude switches the
styles over adb and saves the screenshots to `store/screenshots/`.

## Before each new version

1. Bump `versionCode` and `versionName` in `app/build.gradle.kts`.
2. `./release.sh` (bundle), then upload to the track (Claude can do it through the API).

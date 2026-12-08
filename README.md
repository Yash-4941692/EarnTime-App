# EarnTime for Android

A native Android focus and screen-time app inspired by the [EarnTime Chrome extension](https://github.com/Yash-4941692/EarnTime). It turns study-app time into a limited allowance for distracting apps.

## How it works

- Classify every launchable app as **Productive**, **Unproductive**, **Half-unproductive**, or **Unmentioned**. Unmentioned apps are ignored and remain unrestricted.
- Productive foreground time earns break time at a configurable rate (defaults to **5 minutes per 60 minutes studied**). Unproductive apps spend the balance and are covered by a blocker when it reaches zero. There is no debt mode.
- Half-unproductive apps ask for **Study mode** or **Break mode** once per visit. The selection survives short transitions such as opening the keyboard or an in-app screen, then resets after leaving the app.
- During first configuration, app rules and the earning ratio can be set freely. After tapping **Finish first configuration**, loosening an app rule or increasing the break reward per study minute costs **10 minutes**; tightening either is free. If the balance is below 10 minutes, EarnTime refuses that change.
- Study minutes award XP, daily progress, levels, and a consecutive-day streak.
- In YouTube Productive Mode (Productive category or Half-unproductive → Study), EarnTime detects the Home page and covers it with **“Homepage detected”** plus a **Go to Search** action. It tries to open YouTube's Search control, with a search-results deep link as fallback. YouTube's UI changes between versions, so this detection is best-effort; it does not inspect video content.

## App navigation and EarnTime switch

The app has five bottom-navigation pages: **Home** (live wallet, on/off switch, total enabled hours, milestone progress), **Apps** (searchable installed-app categories), **Insights** (today's focus, streak, XP and next-level progress), **Groups** (Google login, public/private groups, invites and leaderboards), and **Settings** (study-to-break ratio, access/privacy controls, and update check). The ratio controls allow 15–180 study minutes and 1–30 earned minutes.

The Home switch pauses/resumes all EarnTime tracking and blocking. The timer remains stopped until the user enables EarnTime's Accessibility service in Android Settings and explicitly turns tracking on; if access is revoked, no time accrues and blocking stops. While both are enabled, total on-time counts toward one-time 50, 100, 200, 500 and 1,000-hour celebrations; each awards bonus XP and break minutes. EarnTime automatically checks the branch update manifest when the app starts (without a four-hour suppression window), downloads and checksum-verifies newer APKs, then asks Android to show its normal install confirmation. Android requires the user to approve each install; silent installation is not available to sideloaded apps. Updates use the same package ID and stable sideload signing key and do not clear app-private data. A reinstall is different: Android removes local data, so sign in with the same Google account to restore the account backup; Android Accessibility permission must be granted again. Google authentication stays responsive while backup/restore runs in the background.

## Supabase social groups setup

Group accounts, membership, invite codes, and leaderboards use Supabase Auth + Postgres. Members can leave groups, and creators can permanently delete their groups; deletion also removes memberships and shared app categories. **Public groups** appear in Public Groups for signed-in users, who can join without an invite. **Private groups** are hidden from discovery and require an invite link or code; both types require Google sign-in. Once joined, group members can see the same leaderboard. App names are shared only if a member opts in, and per-app time is never shown. The leaderboard ranks cumulative productive focus time: Productive apps plus Half-unproductive apps while in Study mode, not general screen time. The same account can back up the complete EarnTime state: app-category rules, balance, earning ratio, setup state, daily study progress, XP, streak, milestones, tracking preference, and cumulative enabled time. **One-time required database setup:** open the [current Supabase schema](https://raw.githubusercontent.com/Yash-4941692/EarnTime-App/arena/d7e325e1-earntime-app/supabase/schema.sql), copy the entire file, paste it into Supabase Dashboard → SQL Editor → **New query**, and click **Run**. This creates the tables and RPCs for account backup sync, groups, leaderboard, leaving groups, and creator-only group deletion; the app cannot create database tables with the public anon key. The script is safe to rerun. Once it succeeds, return to EarnTime → Groups → **Sync now**. If you still see “table/function not found,” confirm the query completed without errors and that you ran it on the same Supabase project configured in the APK. Enable Google as an Auth provider in Supabase and configure the matching Google OAuth web client ID (and Android package/SHA-1 in Google Cloud). The app requires these build values:

- `SUPABASE_URL`
- `SUPABASE_ANON_KEY` (the public anon/publishable key, protected by the included RLS policies)
- `GOOGLE_WEB_CLIENT_ID`

For CI APKs, add them as GitHub Actions repository secrets with those exact names. For local builds, add the same keys to ignored `local.properties`. Until these values and the current database schema are configured, the Groups page shows setup instructions and online sign-in is unavailable. Local data remains usable offline. After sign-in, EarnTime uploads a snapshot immediately after account reconciliation and important settings changes, then retries periodically; the Groups account card reports backup status and provides **Sync now**. Sync runs in the background with timeouts suited to slower mobile connections; failures show the server/network reason and leave local data untouched. If the network/schema is unavailable, data remains in app-private storage and a later sync retries. On first sign-in, existing on-device data migrates to that account. Cloud writes are atomic and compare a monotonically increasing state timestamp: a stale snapshot is not allowed to replace a newer cloud or local state. A device's local state is not uploaded to a different Google account. Older releases only stored on-time in the profile; the first full-state backup carries that legacy total forward. Productive leaderboard time starts with the current day's already-tracked study time on upgrade; the older general on-time total is deliberately not presented as productive time. App-category sharing is opt-in under Groups: only names marked Productive or Half-unproductive are stored per group, and no per-app duration or Unproductive app is shared. Group invitations use a clickable HTTPS link to the mobile-friendly EarnTime invite website. The page passes the invite code into EarnTime when the recipient taps **Open in EarnTime**; signed-in recipients join automatically, and signed-out recipients are asked to sign in first. The invite code can also be copied as a fallback.

## Invitation website

The app shares HTTPS group invitations using `https://yash-4941692.github.io/EarnTime-App/join/`. The responsive site has an **Open in EarnTime** action, displays/copies the invite code, and provides the latest signed APK download. The Android build workflow refreshes `docs/download.json` whenever it adds a new APK to `handoff/`.

**One-time GitHub Pages setup is still required:** in the repository, open **Settings → Pages**. Under **Build and deployment**, choose **Deploy from a branch**, select branch `arena/d7e325e1-earntime-app`, select folder **/docs**, and click **Save**. Wait for the Pages deployment to finish; then the HTTPS invitation site will be live at `https://yash-4941692.github.io/EarnTime-App/`. This repository's Pages setting could not be enabled automatically from the available GitHub connection.

## Required Android access and platform limits

Enable **EarnTime app time monitor** under Android Settings → Accessibility, then turn on the Home tracking switch. Until both steps are done, the timer and blocker remain inactive; if Accessibility is revoked, time stops counting. That user-granted service observes the foreground package to account for time and can display the in-app blocker overlay. To identify YouTube's Home/Search UI, it reads UI labels and view IDs while YouTube is foregrounded; EarnTime only uses this transiently and does not save or transmit screen text. If you opt into Google sign-in, account rules, balance, ratio, study progress, streaks, milestones, cumulative enabled time, groups, memberships, and productive focus score sync to your configured Supabase project under row-level security. App names are shared with group members only after you explicitly enable group app sharing. Android permissions are not backed up and must be granted again after reinstall. Package visibility is limited to launchable apps and YouTube (no broad `QUERY_ALL_PACKAGES` permission).

Android does **not** allow normal apps to force-stop another app. EarnTime therefore covers restricted apps with a full-screen Accessibility overlay instead. System surfaces, OEM restrictions, or disabling the Accessibility Service can bypass or prevent a blocker. EarnTime is a self-discipline aid, not tamper-proof parental-control software. Accessibility access should be reviewed carefully before enabling it. Play Protect can warn or block sideloaded Accessibility apps, especially test-key builds. EarnTime does not hide its service, suppress warnings, or bypass Play Protect; a trusted Play Store distribution with the required accessibility-policy review is the supported route if Play Protect will not allow sideloading.

The initial balance is five minutes. EarnTime counts foreground study/break time only while its monitoring service and in-app switch are enabled. The default productive rate is 60:5.

## Build

Requirements: JDK 17, Android SDK platform 35, and Android build tools 35.0.0.

```sh
gradle assembleRelease
```

The current sideloadable APK is built from the non-debuggable `release` variant at `app/build/outputs/apk/release/app-release.apk`. For this self-distributed test build it uses a stable Android debug keystore cached by CI so later APKs can update it. It is not a Google Play upload key, and Play Protect may still warn or block the sideload; the project does not suppress or bypass security checks.

## Downloading the APK

The GitHub Actions workflow `.github/workflows/android-apk.yml` builds the APK on branch pushes and manual runs, and makes it available as an Actions artifact. On the active build branch it also puts the generated APK at `handoff/EarnTime-Android-<version>.apk` for a normal file download. A `v*` tag additionally publishes the APK as a GitHub Release; no release is created unless a version tag is pushed.

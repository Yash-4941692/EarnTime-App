# EarnTime for Android

A native Android focus and screen-time app inspired by the [EarnTime Chrome extension](https://github.com/Yash-4941692/EarnTime). It turns study-app time into a limited allowance for distracting apps.

## How it works

- Classify every launchable app as **Productive**, **Unproductive**, **Half-unproductive**, or **Unmentioned**. Unmentioned apps are ignored and remain unrestricted.
- Productive foreground time earns break time at a configurable rate (defaults to **5 minutes per 60 minutes studied**). Unproductive apps spend the balance and are covered by a blocker when it reaches zero. There is no debt mode.
- Half-unproductive apps ask for **Study mode** or **Break mode** once per visit. The selection survives short transitions such as opening the keyboard or an in-app screen, then resets after leaving the app.
- During first configuration, app rules and the earning ratio can be set freely. After tapping **Finish first configuration**, loosening an app rule or increasing the break reward per study minute costs **10 minutes**; tightening either is free. If the balance is below 10 minutes, EarnTime refuses that change.
- Study minutes award XP, daily progress, levels, and a consecutive-day streak.
- In YouTube Productive Mode (Productive category or Half-unproductive → Study), EarnTime detects the Home page and covers it with **“Homepage detected”** plus a **Go to Search** action. It tries to open YouTube's Search control, with a search-results deep link as fallback. YouTube's UI changes between versions, so this detection is best-effort; it does not inspect video content.

## App navigation

The app has four dedicated bottom-navigation pages: **Home** (live wallet, study goal, quick actions), **Apps** (searchable installed-app categories), **Insights** (today's focus, streak, XP and next-level progress), and **Settings** (study-to-break ratio and access/privacy controls). The ratio controls allow 15–180 study minutes and 1–30 earned minutes.

## Required Android access and platform limits

Enable **EarnTime app time monitor** under Android Settings → Accessibility. That user-granted Accessibility Service observes the foreground package to account for time and can display the in-app blocker overlay. To identify YouTube's Home/Search UI, it also reads the YouTube accessibility tree's labels and view IDs while YouTube is foregrounded; EarnTime only uses this transiently and does not save or transmit screen text. Rules and accounting data stay on-device. Package visibility is limited to launchable apps and YouTube (no broad `QUERY_ALL_PACKAGES` permission).

Android does **not** allow normal apps to force-stop another app. EarnTime therefore covers restricted apps with a full-screen Accessibility overlay instead. System surfaces, OEM restrictions, or disabling the Accessibility Service can bypass or prevent a blocker. EarnTime is a self-discipline aid, not tamper-proof parental-control software. Accessibility access should be reviewed carefully before enabling it. Play Protect can warn or block sideloaded Accessibility apps, especially test-key builds. EarnTime does not hide its service, suppress warnings, or bypass Play Protect; a trusted Play Store distribution with the required accessibility-policy review is the supported route if Play Protect will not allow sideloading.

The initial balance is five minutes. EarnTime counts foreground time only while its monitoring service is enabled. The default productive rate is currently built in at 60:5.

## Build

Requirements: JDK 17, Android SDK platform 35, and Android build tools 35.0.0.

```sh
gradle assembleRelease
```

The current sideloadable APK is built from the non-debuggable `release` variant at `app/build/outputs/apk/release/app-release.apk`. For this self-distributed test build it uses a stable Android debug keystore cached by CI so later APKs can update it. It is not a Google Play upload key, and Play Protect may still warn or block the sideload; the project does not suppress or bypass security checks.

## Downloading the APK

The GitHub Actions workflow `.github/workflows/android-apk.yml` builds the APK on branch pushes and manual runs, and makes it available as an Actions artifact. On the active build branch it also puts the generated APK at `handoff/EarnTime-Android-1.0.2.apk` for a normal file download. A `v*` tag additionally publishes the APK as a GitHub Release; no release is created unless a version tag is pushed.

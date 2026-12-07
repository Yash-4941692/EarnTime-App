# EarnTime for Android

A native Android focus and screen-time app inspired by the [EarnTime Chrome extension](https://github.com/Yash-4941692/EarnTime). It turns study-app time into a limited allowance for distracting apps.

## How it works

- Classify every launchable app as **Productive**, **Unproductive**, **Half-unproductive**, or **Unmentioned**. Unmentioned apps are ignored and remain unrestricted.
- Productive foreground time earns **5 minutes per 60 minutes studied**. Unproductive apps spend the balance and are covered by a blocker when it reaches zero. There is no debt mode.
- Half-unproductive apps ask for **Study mode** or **Break mode** on each visit. Study earns time; Break spends it. When an app is in Study mode, it is allowed while break apps are blocked.
- During first configuration, rules can be freely assigned. After tapping **Finish first configuration**, making a rule more permissive costs **10 minutes**; tightening a rule is free. If the balance is below 10 minutes, EarnTime refuses that loosening change.
- Study minutes award XP, daily progress, levels, and a consecutive-day streak.
- In YouTube Productive Mode (Productive category or Half-unproductive → Study), EarnTime detects the Home page and covers it with **“Homepage detected”** plus a **Go to Search** action. It tries to open YouTube's Search control, with a search-results deep link as fallback. YouTube's UI changes between versions, so this detection is best-effort; it does not inspect video content.

## Required Android access and platform limits

Enable **EarnTime app time monitor** under Android Settings → Accessibility. That user-granted Accessibility Service observes the foreground package to account for time and can display the in-app blocker overlay. To identify YouTube's Home/Search UI, it also reads the YouTube accessibility tree's labels and view IDs while YouTube is foregrounded; EarnTime only uses this transiently and does not save or transmit screen text. Rules and accounting data stay on-device. The app lists installed launchable apps so you can assign rules.

Android does **not** allow normal apps to force-stop another app. EarnTime therefore covers restricted apps with a full-screen Accessibility overlay instead. System surfaces, OEM restrictions, or disabling the Accessibility Service can bypass or prevent a blocker. EarnTime is a self-discipline aid, not tamper-proof parental-control software. Accessibility access should be reviewed carefully before enabling it; this debug APK is intended for direct sideload/testing, not Google Play distribution without a policy and disclosure review.

The initial balance is five minutes. EarnTime counts foreground time only while its monitoring service is enabled. The default productive rate is currently built in at 60:5.

## Build

Requirements: JDK 17, Android SDK platform 35, and Android build tools 35.0.0.

```sh
gradle assembleDebug
```

The sideloadable debug APK is `app/build/outputs/apk/debug/app-debug.apk`.

## Downloading the APK

The GitHub Actions workflow `.github/workflows/android-apk.yml` builds the APK on branch pushes and manual runs, and makes it available as an Actions artifact. On this working branch it also puts the generated APK at `handoff/EarnTime-Android-1.0.0.apk` for a normal file download. A `v*` tag additionally publishes the APK as a GitHub Release; no release is created unless a version tag is pushed.

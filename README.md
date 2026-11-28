# Tunnelfin

**An unofficial fork of [Jellyfin for Android](https://github.com/jellyfin/jellyfin-android) that works with servers protected by Cloudflare Access (Zero Trust).**

Upstream Jellyfin clients can't send custom HTTP headers, so a server behind a Cloudflare Tunnel plus an Access policy is unreachable from the app unless it is exposed publicly or you run a VPN. Tunnelfin adds per-server **service token** support, so the server can stay completely private and still be used from anywhere.

## Features

- **Cloudflare Access service tokens** (`CF-Access-Client-Id` / `CF-Access-Client-Secret`) plus arbitrary extra headers, configured **per server host**. Credentials are only ever sent to the host they belong to.
- **Encrypted at rest** with a non-exportable AES-GCM key in the Android Keystore.
- **Settings → Server access**: masked secret field, **Test** button that tells you *why* a connection fails (missing headers, rejected token, unreachable), and import via **clipboard** or **QR code**.
- Works across the whole app: API calls, websocket, ExoPlayer video, downloads, images and the embedded web client.
- **Fast and resilient web UI**: static web client files are cached on disk, so the app starts quickly on a poor connection and can show its interface when the server is briefly unreachable.
- **Music that seeks and skips reliably**, with a small audio cache and background prefetch of the next track in the queue.

## Setup

1. In Cloudflare Zero Trust create a **service token** (Access → Service Auth).
2. On the Access application for your Jellyfin hostname add a policy with action **Service Auth** that includes that token.
3. Install the APK from the [releases page](../../releases).
4. In the app open **Jellyfin Settings → Server access → Add server**, enter the host, then paste or scan the token and tap **Test**.

### Import formats

Both the clipboard and QR import accept any of these:

```text
tunnelfin://profile?host=jellyfin.example.com&id=<client-id>&secret=<client-secret>
{"host":"jellyfin.example.com","clientId":"<client-id>","clientSecret":"<client-secret>"}
CF-Access-Client-Id: <client-id>
CF-Access-Client-Secret: <client-secret>
<client-id> <client-secret>
```

## How it works

| Layer | Approach |
| --- | --- |
| Jellyfin SDK API client and websocket | Shared OkHttp client with an interceptor that adds the host's headers |
| ExoPlayer, downloads, image loading | Same client / data source wrapper |
| Embedded web client | Page requests are proxied through OkHttp via `shouldInterceptRequest`; a document-start script adds the headers to `fetch` and `XMLHttpRequest`; GET responses for `/web/` assets are cached |
| Music in the web client | Audio is fetched with the headers and played from a blob URL, because byte-range requests can't be served through the WebView request interceptor |

Cloudflare Access does not issue a session cookie to service-token requests, so the headers have to accompany every request, which is why the WebView layer works the way it does.

## Building

```sh
./gradlew assembleLibreDebug
```

Pushing a tag named `tunnelfin-v*` builds the APK in GitHub Actions and attaches it to a release.

## Upstream

This project follows [jellyfin/jellyfin-android](https://github.com/jellyfin/jellyfin-android) and is licensed under the same GPL-2.0 terms. It is not affiliated with or endorsed by the Jellyfin project.

---

<h1 align="center">Jellyfin for Android</h1>
<h3 align="center">Part of the <a href="https://jellyfin.org">Jellyfin Project</a></h3>

---

<p align="center">
<img alt="Logo Banner" src="https://raw.githubusercontent.com/jellyfin/jellyfin-ux/master/branding/SVG/banner-logo-solid.svg?sanitize=true"/>
<br/>
<br/>
<a href="https://github.com/jellyfin/jellyfin-android">
<img alt="GPL 2.0 License" src="https://img.shields.io/github/license/jellyfin/jellyfin-android.svg"/>
</a>
<a href="https://github.com/jellyfin/jellyfin-android/releases">
<img alt="Current Release" src="https://img.shields.io/github/release/jellyfin/jellyfin-android.svg"/>
</a>
<a href="https://translate.jellyfin.org/projects/jellyfin-android/jellyfin-android/">
<img alt="Translation Status" src="https://translate.jellyfin.org/widgets/jellyfin-android/-/jellyfin-android/svg-badge.svg"/>
</a>
<br/>
<a href="https://opencollective.com/jellyfin">
<img alt="Donate" src="https://img.shields.io/opencollective/all/jellyfin.svg?label=backers"/>
</a>
<a href="https://features.jellyfin.org">
<img alt="Feature Requests" src="https://img.shields.io/badge/fider-vote%20on%20features-success.svg"/>
</a>
<a href="https://matrix.to/#/+jellyfin:matrix.org">
<img alt="Chat on Matrix" src="https://img.shields.io/matrix/jellyfin:matrix.org.svg?logo=matrix"/>
</a>
<a href="https://www.reddit.com/r/jellyfin/">
<img alt="Join our Subreddit" src="https://img.shields.io/badge/reddit-r%2Fjellyfin-%23FF5700.svg"/>
</a>
<br/>
<a href="https://play.google.com/store/apps/details?id=org.jellyfin.mobile">
<img width="153" src="https://jellyfin.org/images/store-icons/google-play.png" alt="Jellyfin on Google Play"/>
</a>
<a href="https://www.amazon.com/gp/aw/d/B081RFTTQ9">
<img width="153" src="https://jellyfin.org/images/store-icons/amazon.png" alt="Jellyfin on Amazon Appstore"/>
</a>
<a href="https://f-droid.org/en/packages/org.jellyfin.mobile/">
<img width="153" src="https://jellyfin.org/images/store-icons/fdroid.png" alt="Jellyfin on F-Droid"/>
</a>
<br/>
<a href="https://repo.jellyfin.org/releases/client/android/">Download archive</a>
</p>

Jellyfin Mobile is an Android app that connects to Jellyfin instances and integrates with the [official web client](https://github.com/jellyfin/jellyfin-web).
We welcome all contributions and pull requests! If you have a larger feature in mind please open an issue so we can discuss the implementation before you start.
Even though the client is only a web wrapper there are still lots of improvements and bug fixes that can be accomplished with Android and Kotlin knowledge.

Most of the translations can be found in the [web client](https://translate.jellyfin.org/projects/jellyfin/jellyfin-web) since it's the base for the Android client as well. Translations for the app can also be improved very easily from our [Weblate](https://translate.jellyfin.org/projects/jellyfin-android/jellyfin-android) instance. Look through the following graphic to see if your native language could use some work!

<a href="https://translate.jellyfin.org/engage/jellyfin-android/">
<img alt="Detailed Translation Status" src="https://translate.jellyfin.org/widgets/jellyfin-android/-/jellyfin-android/multi-auto.svg"/>
</a>

This client was rewritten from scratch with a fresh git history in July to August 2020, and replaces the old Cordova-based client,
which can still be found [in the archives](https://github.com/jellyfin-archive/jellyfin-android-original).

## Build Process

### Dependencies

- Android SDK

### Build

1. Clone or download this repository

   ```sh
   git clone https://github.com/jellyfin/jellyfin-android.git
   cd jellyfin-android
   ```

2. Open the project in Android Studio and run it from there or build an APK directly through Gradle:

   ```sh
   ./gradlew assembleDebug
   ```

### Deploy to device/emulator

   ```sh
   ./gradlew installDebug
   ```

*You can also replace the "Debug" with "Release" to get an optimized release binary.*

## Release Flavors

There are two flavors (variants) of the Jellyfin for Android app:

- The **proprietary** version comes with Google Chromecast support
- The **libre** version comes without Google Chromecast support

The proprietary version is available on [Google Play](https://play.google.com/store/apps/details?id=org.jellyfin.mobile) and the [Amazon Appstore](https://www.amazon.com/gp/aw/d/B081RFTTQ9), while the libre version is available on [F-Droid](https://f-droid.org/en/packages/org.jellyfin.mobile/).
Additionally, `beta` releases exist for both flavors, but only the proprietary version is published to a beta track on [Google Play](https://play.google.com/store/apps/details?id=org.jellyfin.mobile).
If you'd like to test the beta outside of Google Play, you can simply download it from the [GitHub releases](https://github.com/jellyfin/jellyfin-android/releases/latest).

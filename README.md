# Bookmarks

[![Android 16+](https://img.shields.io/badge/Android-16%2B-3DDC84)](android/build.gradle)
[![Node.js 22.18+](https://img.shields.io/badge/Node.js-22.18%2B-417E38)](package.json)
[![Chrome extension](https://img.shields.io/badge/Chrome-extension-ff5000)](chrome-extension/)

**Bookmarks keeps your links, articles and notes on your Android phone.** Save a page for offline reading and find it later by a phrase you remember. Open the same library on your computer over Wi-Fi, without an account or a separate server.

<a href="docs/android-library.png"><img src="docs/android-library.png" width="32%" alt="Android library with recent bookmarks, thumbnails and reading filters"></a>
<a href="docs/android-reader.png"><img src="docs/android-reader.png" width="32%" alt="Reading In Saturn’s Shadow offline on Android"></a>
<a href="docs/android-tags.png"><img src="docs/android-tags.png" width="32%" alt="Reviewing suggested tags for The rings of Saturn on Android"></a>

[Features](#features) · [Install](#installation) · [Android demo](#android-app) · [Web demo](#web-ui) · [Chrome extension](#chrome-extension) · [Backups and sync](#backups-and-sync)

## Features

- **Save from Android or Chrome.** Share a link, paste a list of URLs or capture an article or X thread from the tab you’re reading.
- **Read offline.** Keep article text, links and pictures alongside the source URL. Refresh the offline copy without losing your notes.
- **Write notes.** Annotate a bookmark or create a standalone note. Attach pictures and open the original from the reader.
- **Find and organize.** Search across titles, text, notes and tags. Combine filters, mark items for later and tag several results at once.
- **Import, export and sync.** Preview a Pinboard or browser bookmark export before importing. Back up to a ZIP or sync through your own Dropbox account.
- **Optional summaries and tags.** Run Gemma on the phone or configure a cloud provider. Review suggestions before accepting them. Captured X posts stay out of cloud AI.

## Installation

Build a standalone APK from this checkout for an **ARM64 phone running Android 16 (API 36) or later**. The computer is only needed to build and install it.

You’ll need Node.js 22.18 or later, npm, JDK 17, Make, OpenSSL and the [Android SDK command-line tools](https://developer.android.com/tools/sdkmanager). Set `ANDROID_HOME` to your SDK directory. From the project root:

```sh
npm ci
"$ANDROID_HOME/cmdline-tools/latest/bin/sdkmanager" \
  'platform-tools' 'platforms;android-37.0' 'build-tools;37.0.0' \
  'ndk;27.1.12297006' 'cmake;3.22.1'
```

If you want [Dropbox sync](#backups-and-sync), add your app key **before building**. Otherwise skip that step.

```sh
make ota-keys     # First build only
make ota-apk      # Builds and signs .ota/bookmarks-release.apk
```

**Back up `~/bookmarks-keys/` privately.** Android requires the same signing key for future upgrades. On a new computer, restore that directory instead of running `make ota-keys` again.

Enable [USB debugging](https://developer.android.com/studio/debug/dev-options) on the phone, connect it and approve the computer when prompted. Then run:

```sh
make ota-install
```

To upgrade over USB, run `npm ci`, `make ota-apk` and `make ota-install` again with the same keys.

<details>
<summary>Publish signed updates over Wi-Fi</summary>

On a trusted network, run `make ota-serve` on the computer. It advertises `bookmarks.local:8088` via Avahi. Keep that terminal open and publish from another:

- **App screens, web UI or capture rules:** run `make ota-release`.
- **Native Android code, dependencies or build settings:** increment `android.versionCode` in `app.config.js`, update the version in `package.json` and the lockfile, then run `make ota-native`.

On the phone, tap **Settings → Check for updates**. Restart for an app update, or download and install the new APK for a native update. Reload open web tabs. Chrome extension updates are separate: reload the extension in `chrome://extensions`.

Stop the server with Ctrl+C. Don’t expose port 8088 to the internet.

</details>

## Android app

Read a saved article offline, approve a suggested tag and follow it to another Cassini photograph. [Android demo · 26 seconds (MP4)](docs/android-demo.mp4)

https://github.com/user-attachments/assets/7abbf78e-b17a-4175-8e22-5d2a9807d741

### Save your first page

1. In your Android browser, open [In Saturn’s Shadow](https://science.nasa.gov/resource/in-saturns-shadow/). Choose **Share → Bookmarks**, check the URL and tap **Save**.
2. In **Recent**, open the bookmark. Tap **+** beside **Confirmed tags** to add `saturn`, then **Read later** to put it in **Unread**.
3. Scroll to **Offline copy** to read the saved article. Tap a picture to see the original, or **Open** to visit the live page.

If the automatic download misses the article, tap **Capture in browser**. Sign in if needed, wait for the article to appear and tap **Save content**. For X posts, use the [Chrome extension](#chrome-extension).

### Notes and pictures

Tap **Edit** on a bookmark to write a note or attach pictures. For a note without a URL, tap the orange **+** at the top of the library, choose **Note** and tap **Save note** when you’re done. Find standalone notes with the **Notes** filter.

### Browse and organize

- **Recent** shows the newest saves first. Switch to **A–Z** for titles or **Tags** to browse by topic. Tap the pencil beside a tag to rename it or merge it into another.
- **Pending tags** shows items with suggestions. Open one and use the check or cross beside each suggestion to accept or dismiss it. Tap a confirmed tag to find related items.
- **Select** or long-press a bookmark, choose more items, then tap **Actions** to change tags or reading status in bulk.

Swipe across the filter row for more options, or combine filters with words in the search bar:

| To find | Search for |
| --- | --- |
| Saved articles about rings | `rings is:offline` |
| Unread pages from NASA Science | `site:science.nasa.gov is:unread` |
| Your observing notes | `tag:fieldwork is:note` |
| Items waiting for tag review | `is:pending` |

## Web UI

Search for Saturn, add a note and tag the article `fieldwork` to find it alongside an observing log. [Web demo · 30 seconds (MP4)](docs/bookmarks-demo.mp4)

https://github.com/user-attachments/assets/0b016fb6-f491-45a3-9439-803e3a3b3b89

The phone serves the web UI and stores your changes. There’s nothing to install on the computer. To open **Settings** on Android, tap the sliders beside the search bar.

1. Connect both devices to the same trusted Wi-Fi network (private IPv4, no VPN). On the phone, open **Settings → Web access**, choose a hostname and a password of at least 12 characters, then tap **Start web access**.
2. Open the HTTPS address shown on the phone. If the `.local` name doesn’t resolve, use the displayed IP address.
3. The phone generates its own certificate. **Compare the certificate’s SHA-256 fingerprint with the one on the phone** before accepting the browser warning. Sign in with the web password.

Press `/` to search, `↑` or `↓` to browse results and `Esc` to close the reader. Stop web access from the phone or its notification to end all sessions.

Screenshots: [Library and reader](docs/bookmarks-library.png) · [Tag directory](docs/bookmarks-tags.png) · [Article with a note](docs/bookmarks-note.png)

## Chrome extension

1. With [web access](#web-ui) running, open `chrome://extensions`, enable **Developer mode**, click **Load unpacked** and select [chrome-extension/](chrome-extension/).
2. Open the extension’s **Settings**, enter the phone’s HTTPS address and click **Verify phone**. Use the same address you verified in the browser.
3. On the phone, tap **Web access → Generate code**. Enter the eight digits in the extension and click **Pair** within five minutes.

Keep web access running while saving. Press **Alt+Shift+K** on a page. **Send link** saves the URL. **Capture content** saves the article and available images from an HTTPS tab.

On X, open an individual post and wait for the thread to load. The extension captures the post, quoted text, consecutive replies by the author, photos and video posters from the loaded thread. Timelines and HTTP pages are link-only.

The extension can save items but can’t browse or delete your library. Tap **Revoke** on the phone to unpair it.

## Backups and sync

- **Import:** open **Settings → Import bookmarks & notes**. Choose a browser HTML export, a Pinboard JSON or XML export, or paste a list of links. Select the folders or items you want, review duplicates and tap **Import**.
- **Backups:** open **Settings → Backup & restore → Export ZIP**. **Restore from ZIP** merges the backup into the current library. Keep an independent backup even if you sync.
- **Dropbox:** register a scoped **App Folder** app with `files.metadata.read`, `files.content.read` and `files.content.write` in the [Dropbox console](https://www.dropbox.com/developers/apps). Add `DROPBOX_APP_KEY=your-public-app-key` to `android/local.properties`, rebuild and connect in Settings. Don’t include an app secret.

**Keep backups private.** ZIPs are unencrypted and Dropbox sync isn’t end-to-end encrypted. Both can include original pictures with location metadata. Bookmarks uses smaller previews when needed without replacing the originals.

<details>
<summary>Import standalone Pinboard notes</summary>

Pinboard’s notes index doesn’t include the note bodies. If you don’t already have the full notes in JSON or XML, run the [export helper](scripts/pinboard-notes.mjs) in Bash on a trusted computer. Enter your [Pinboard API token](https://pinboard.in/settings/password) at the prompt so it stays out of shell history.

```bash
( read -rs -p 'Pinboard username:token: ' PINBOARD_TOKEN; echo
  export PINBOARD_TOKEN
  node scripts/pinboard-notes.mjs notes.json )
```

Transfer `notes.json` and any numbered batches to your phone privately. Import each file separately. These files are unencrypted.

</details>

## Development

Run `npm run android` with an emulator for development. Use a separate device or emulator from your signed installation: debug and release keys differ. The checked-in Android project contains the Kotlin library and web server. Don’t regenerate it with Expo prebuild.

| Task | Command |
| --- | --- |
| Check TypeScript and browser code | `npm run typecheck` |
| Lint JavaScript and Android | `npm run lint` |
| Run Node, Chromium and Kotlin tests | `npm test` |

Set `CHROMIUM` to your Chromium executable if it isn’t called `chromium`. See the [Makefile](Makefile) for build and update targets.

Demo images: [NASA Image and Video Library](https://images.nasa.gov/). Cassini images courtesy of NASA/JPL/Space Science Institute.

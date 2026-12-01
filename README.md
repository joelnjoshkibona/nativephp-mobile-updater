# Blutrixx Mobile Updater

A [NativePHP Mobile](https://nativephp.com) plugin for self-hosted over-the-air APK updates — no Play Store required. It downloads a full APK from a URL you supply, verifies its size/checksum, and hands off to the Android system installer. Your app is responsible for deciding *when* an update is available (fetching your own update manifest and comparing versions); this package only handles the download/verify/install mechanics.

Composer package: `blutrixx/nativephp-mobile-updater`
Repo: `joelnjoshkibona/nativephp-mobile-updater`
Current release: `v1.3.0` (bundle updates; see [Bundle updates](#bundle-updates-12))

## Requirements

- PHP ^8.1
- A Laravel app running under `nativephp/mobile` ^3.3 or ^4.0 (enforced by `composer.json`; used on 4.7 in Hodie)
- Android: requests `REQUEST_INSTALL_PACKAGES` (to launch the system installer) and `POST_NOTIFICATIONS` (download progress notification) permissions.
- A place to host APKs + an update manifest — see [Recommended manifest shape](#recommended-manifest-shape) below.

## Installation

Not on Packagist yet.

**As a git submodule (how this repo itself consumes it):**

```bash
git submodule add https://github.com/joelnjoshkibona/nativephp-mobile-updater.git packages/nativephp-mobile-updater
```

```json
// composer.json
{
    "repositories": [
        {"type": "path", "url": "packages/nativephp-mobile-updater"}
    ],
    "require": {
        "blutrixx/nativephp-mobile-updater": "@dev"
    }
}
```

**Without a submodule:**

```json
{
    "repositories": [
        {"type": "vcs", "url": "https://github.com/joelnjoshkibona/nativephp-mobile-updater"}
    ],
    "require": {
        "blutrixx/nativephp-mobile-updater": "^1.0"
    }
}
```

Laravel auto-discovers `MobileUpdaterServiceProvider` and the `MobileUpdater` facade alias.

## How the bridge works

`checkVersion()`, `cancelDownload()`, `installApk()`, and `checkDownloadStatus()` are **synchronous** — they return a real result immediately. `download()` is **asynchronous**: it starts a background download and returns right away; progress and completion arrive later as native-core events (`Native\Mobile\Events\MobileUpdater\DownloadProgress` / `DownloadComplete` / `DownloadFailed`) that NativePHP itself dispatches — not classes this package defines, since they're part of NativePHP's own event surface. Listen for them the same way described in `blutrixx/nativephp-device-utils`' README (matching by `.endsWith()` on the event name), or poll `checkDownloadStatus()` if you'd rather not wire up a listener.

## API reference

| Method | Sync? | Returns | Notes |
|---|---|---|---|
| `checkVersion()` | Sync | `array` | Reads the **currently installed** app version from the embedded `.env` — does not check a remote manifest itself |
| `download(string $url, ?int $expectedSize = null, ?string $sha256 = null, ?string $version = null)` | **Async** | `array` | Starts the download; fires `DownloadProgress`/`DownloadComplete`/`DownloadFailed` |
| `cancelDownload()` | Sync | `array` | Cancels an in-progress download; the partial file is kept so a later `download()` call to the same URL can resume |
| `installApk()` | Sync | `array` | Launches the Android system package installer for the already-downloaded APK |
| `checkDownloadStatus(?string $expectedVersion = null)` | Sync | `{ready: bool, size: int, inProgress: bool}` | Check whether an APK is already downloaded and ready to install, without starting a new download |

```php
use Blutrixx\MobileUpdater\Facades\MobileUpdater;

$installed = MobileUpdater::checkVersion();

MobileUpdater::download(
    url: 'https://updates.example.com/apps/myapp/2.1.0.apk',
    expectedSize: 41_943_040,
    sha256: 'a1b2c3...',
);

$status = MobileUpdater::checkDownloadStatus();
if ($status['ready']) {
    MobileUpdater::installApk();
}
```

## Bundle updates (1.2)

A bundle update ships a new copy of the app's **Laravel files** (PHP, views, the built web interface) without a new APK: about a quarter of the APK's size, no system installer, and it applies when the app next starts cold. Anything native (plugins, permissions, the PHP runtime, Android resources) still needs an APK.

NativePHP Mobile 4's Android core already applies `{storage}/updates/pending.zip` at a cold start: it replaces the `laravel/` tree, keeps the installed `.env` and the shell's version, and never touches `persisted_data` (databases, storage). An APK with a new version code throws a queued or applied bundle away, so a bundle only ever runs on the APK it was built for. This plugin supplies the client side core leaves out:

| Method | Sync? | Returns | Notes |
|---|---|---|---|
| `downloadBundle(string $url, string $sha256, int $bundle, ?int $size = null)` | **Async** | `{status: "downloading" \| "ready"}` | DownloadManager download, checked against `$sha256` **before** it becomes `pending.zip` (a wrong or cut file never reaches core). Fires `BundleProgress` / `BundleReady` / `BundleFailed` |
| `checkBundleStatus(int $bundle = 0)` | Sync | `{queued: int, ready: bool, inProgress: bool, downloading: int}` | `queued` is the bundle waiting for the next cold start (0 = none; core deletes `pending.zip` once applied) |
| `restart()` | Sync | `{status: "restarting"}` | Relaunches the app in a new process, so core applies the queued bundle now (a live process skips it). It first writes `files/applog/planned-exit.marker`, so the app's log (blutrixx/nativephp-device-utils 1.11+) does not report the restart as a crash (1.3) |
| `resetBundle()` | Sync | `{status: "reset"}` | Back to the APK's own files at the next cold start: drops a queued bundle and marks the extracted tree as not this APK's |

What the payload must be:

- **The `laravel_bundle.zip` NativePHP built for the very APK the phone runs** (`nativephp/android/app/src/main/assets/laravel_bundle.zip` after `native:package`), with your changes. Its `.version` must equal that APK's `<version>b<versionCode>`: otherwise core sees a mismatch at the next start and re-extracts the APK's own files, undoing the bundle. Build bundles with the published APK's version and code, not raised ones.
- **The native side unchanged** since that APK: same plugins (and versions), permissions, PHP runtime. Fingerprint it at APK time and refuse a bundle when it differs.
- Something the app can read to know which bundle it runs (e.g. a `bundle.json` at the zip's root), so it never downloads the one it already has.
- Your feed names the APK version code each bundle is for; ignore bundles for another code.

Events (`Native\Mobile\Events\MobileUpdater\…`): `BundleProgress {percent, bytesDownloaded, totalBytes}`, `BundleReady {bundle, size}`, `BundleFailed {error}`. The download shows Android's ordinary download notification while it runs.

Notes from testing (NativePHP Mobile 4.6, Android 16 emulator): the restart takes about a second and a half including the apply; a WebView's `localStorage` (a sign-in token) survives it. A debug build whose version is `DEBUG` never applies a pending bundle (core skips it so local changes show); give debug builds a real version to test.

## Recommended manifest shape

This package doesn't fetch or parse a remote manifest for you — your app hits its own update-check endpoint (however you host it) and decides what to pass to `download()`. A shape that works well in practice, one entry per architecture/variant:

```json
{
  "latestVersion": "2.1.0",
  "versions": [
    {
      "version": "2.1.0",
      "architecture": "universal",
      "apkUrl": "https://updates.example.com/apps/myapp/2.1.0-universal.apk",
      "checksum": "sha256:a1b2c3...",
      "size": 41943040,
      "changelog": "Bug fixes and performance improvements",
      "mandatory": false,
      "releaseDate": "2026-08-01",
      "buildNumber": 210,
      "minSdkVersion": 26,
      "targetSdkVersion": 36
    }
  ]
}
```

Compare `latestVersion` against `MobileUpdater::checkVersion()`'s result client-side (or server-side, in the controller that serves your update-check route), and only call `download()` if there's actually a newer version — the `mandatory` flag is a convention for your own UI to decide whether the update screen is skippable, not something this package enforces.

## Quick start: full update flow

```php
// routes/api.php
Route::get('/app/check-update', function () {
    $installed = \Blutrixx\MobileUpdater\Facades\MobileUpdater::checkVersion();
    $manifest  = Http::get(config('services.updates.manifest_url'))->json();

    return [
        'installed' => $installed,
        'latest'    => $manifest['latestVersion'],
        'update'    => $manifest['versions'][0] ?? null,
    ];
});

Route::post('/app/start-update', function (Request $request) {
    return \Blutrixx\MobileUpdater\Facades\MobileUpdater::download(
        url: $request->string('apkUrl'),
        expectedSize: $request->integer('size'),
        sha256: $request->string('checksum')->after('sha256:'),
    );
});

Route::post('/app/install-update', fn () => \Blutrixx\MobileUpdater\Facades\MobileUpdater::installApk());
```

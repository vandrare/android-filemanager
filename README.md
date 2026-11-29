# TV File Manager

A file manager for Android TV that you can drive entirely with the remote. It browses local storage, USB drives and network shares (SMB, FTP/FTPS, SFTP, WebDAV), streams media straight from any of them, and keeps your server passwords encrypted on the device.

Built with Kotlin and Jetpack Compose. Requires Android 8.0 (API 26) or newer.

## Features

### Storage and network
- **Local storage**: internal storage, USB drives, SD cards and the system root, with quick links to Downloads, Movies, Music, Pictures and DCIM.
- **Network shares**:
  - SMB 1/2/3 (Windows, Samba, NAS)
  - FTP and FTPS
  - SFTP, with a password or a private key
  - WebDAV over HTTP or HTTPS (Nextcloud, Synology and similar)
- **Saved passwords**: encrypted with AES-256-GCM using a key held in the Android Keystore. You can also enter a password for one session without saving it.
- **Network scan**: finds servers through mDNS/Bonjour and a quick port scan of the local subnet.

### Managing files
- **File operations**: copy, cut/paste, rename, delete and new folder, between any two locations (for example SMB → USB, or FTP → SFTP).
  - They run in the background with progress and can be cancelled.
  - When a file already exists you choose rename, overwrite or skip.
- **Multi-select**, recursive search, sorting (natural, name, size, date, type), list or grid view with thumbnails, hidden files, bookmarks and a properties dialog that counts folder sizes.
- **ZIP**: create archives and extract them, including archives on network shares.

### Viewing and playing
- **Media player** (ExoPlayer / Media3):
  - streams directly from any share, with seeking
  - plays a folder as a playlist
  - loads matching `.srt`, `.vtt` and `.ass` subtitles automatically
  - remembers where you stopped
- **Photo viewer** with slideshow, rotation and EXIF orientation.
- **Text viewer and editor** for files up to 2 MB.
- **APK install** and **Open with…** other apps. Network files are downloaded to a cache first.

### Other
- **Web share**: any browser on your network can browse, download and upload files on the TV.
- Optional **PIN lock** for the app.

## Remote controls

| Key | Action |
|---|---|
| D-pad | Move focus |
| OK | Open / select |
| Hold OK, or Menu | Options for the focused item (copy, rename, delete, zip…) |
| Back (Esc on a keyboard) | Up one folder, then back to the previous screen |
| Text fields | Press OK to open the keyboard. Up/Down move out of the field. |
| Player: Left / Right | Seek 10 s (when the controls are hidden) |
| Player: OK | Show controls (subtitles, next/previous) |
| Photos: Left / Right | Previous / next |
| Photos: OK / Up / Down | Slideshow / rotate / info |
| Text viewer: Up / Down / Left / Right | Scroll / page |

## Install

Download `TvFileManager.apk` from the [latest release](https://github.com/vandrare/android-filemanager/releases/latest), or build it yourself (see below). Then:

```sh
# On the TV, enable Developer options → USB/Network debugging first
adb connect <tv-ip>:5555
adb install -r TvFileManager.apk

# Most Android TVs have no "All files access" settings screen, so grant it from adb:
adb shell appops set --uid app.tvfiles MANAGE_EXTERNAL_STORAGE allow
```

You can also copy the APK to a USB stick and install it with a file manager or the "Downloader" app. Network shares work without storage access. Only local files need it.

## Build

Requirements:
- JDK 17–21. `mise.toml` pins Temurin 21. If your default `java` is newer, run Gradle as `mise exec -- ./gradlew …`.
- The Android SDK, with platform 35 and build-tools. Point `local.properties` at it with `sdk.dir=/path/to/Android/Sdk`.

```sh
./gradlew assembleRelease   # → app/build/outputs/apk/release/app-release.apk
./gradlew assembleDebug     # → app/build/outputs/apk/debug/app-debug.apk
```

The release build is minified with R8. It is signed with the debug key so it installs straight away. Use your own keystore for anything you distribute.

### Trying it in the emulator

```sh
sdkmanager "system-images;android-34;android-tv;x86"
avdmanager create avd -n tvtest -k "system-images;android-34;android-tv;x86" -d tv_1080p
emulator -avd tvtest &
adb install -r app/build/outputs/apk/release/app-release.apk
```

## Project layout

```
app/src/main/java/app/tvfiles/
├── App.kt                 Application setup
├── data/Store.kt          Connections, bookmarks, settings, Keystore-backed password encryption
├── vfs/                   Virtual file system: one FileProvider per protocol
│   ├── Model.kt           VFile, FileProvider interface, path helpers, provider registry
│   ├── LocalProvider.kt
│   ├── SmbProvider.kt     jcifs-ng
│   ├── FtpProvider.kt     Apache Commons Net
│   ├── SftpProvider.kt    JSch (mwiede fork)
│   └── WebDavProvider.kt  OkHttp
├── ops/Transfers.kt       Background copy / move / delete / zip / unzip queue
├── net/
│   ├── Discovery.kt       mDNS and subnet scan
│   └── WebShare.kt        Built-in web server (NanoHTTPD)
├── media/
│   ├── Player.kt          ExoPlayer activity and a DataSource that streams from any provider
│   └── ImageLoader.kt     Thumbnails and the full-size image loader
├── ui/                    Compose screens: home, browser, connections, viewers, tools
└── util/Util.kt           File types, formatting, permissions, storage roots
```

Every protocol implements the same `FileProvider` interface (list, stat, openRead with offset, openWrite, mkdir, rename, delete). That is why copying, playback, ZIP and thumbnails work the same way between any pair of locations.

## Permissions

| Permission | Why |
|---|---|
| `INTERNET`, `ACCESS_NETWORK_STATE`, `ACCESS_WIFI_STATE` | Network shares, web share |
| `CHANGE_WIFI_MULTICAST_STATE` | mDNS server discovery |
| `MANAGE_EXTERNAL_STORAGE` (and legacy read/write) | Managing local and USB files |
| `REQUEST_INSTALL_PACKAGES` | Installing APKs from the file browser |

## Security notes

- Saved passwords (and SFTP key passphrases) are stored encrypted. The encryption key never leaves the Android Keystore, and uninstalling the app destroys it. SFTP private keys are read from the file path you choose, so keep that file somewhere private.
- Web share has no authentication. Anyone on your LAN can reach it while it is running, so turn it off when you are done. Paths are confined to the shared folder.
- FTP and plain WebDAV send credentials in clear text. Use FTPS, SFTP or WebDAV over HTTPS on untrusted networks.

## License

MIT. See [LICENSE](LICENSE).

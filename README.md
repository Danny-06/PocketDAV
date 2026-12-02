# PocketDAV

An Android app (Kotlin + Jetpack Compose, Material 3) that turns your phone into a **WebDAV server** you can map as a drive in **Windows 11 File Explorer**. You don't need to install anything on the PC.

## Features
- One-tap start/stop with a foreground service. It keeps running with the screen off (wake lock + Wi-Fi lock).
- Shows the exact address to paste into File Explorer, a ready-made `net use` command, and copy/share buttons.
- Lets you share any folder: all of phone storage, Download, Camera, and others, with a built-in folder picker.
- Password sign-in with **HTTP Digest**. Windows accepts Digest over plain HTTP; it blocks Basic by default.
- Optional read-only mode.
- An Activity log of files opened, saved, moved and deleted from the PC.
- Handles everything Windows Explorer needs: PROPFIND, PROPPATCH (keeps Windows timestamps), LOCK/UNLOCK, MKCOL, COPY/MOVE, Range requests (video seeking), and disk space quota (Explorer shows free space).
- Dynamic "Material You" colours and dark mode.

## Fast drive (SMB)
Alongside WebDAV the app runs a small SMB server (SMB 3.0.2, falling back to 2.1; port 4450, share `Phone`). From a drive mapped this way, videos play and seek at once, there is no 50 MB limit, and copying is quick. Android apps can't use SMB's normal port 445, so this needs **Windows 11 24H2 or newer**, which can connect to another port:
```powershell
net use S: \\<phone-ip>\Phone /TCPPORT:4450 /user:android <password> /persistent:yes
```
SMB always signs in with the app's username and password (NTLMv2), even when WebDAV sign-in is off. Message signing is supported; encryption is not.

**Caching.** The server grants read/handle leases on files and folders and answers Windows' `MxAc`/`QFid` create contexts, so Windows caches file details, folder listings and file content instead of asking again. This matters a lot over Wi-Fi, where each request costs about 10 ms: opening one photo in the Photos app went from 391 requests to 56, and listing a 786-file folder from 1.2 s to about 0.02 s. Android can't report changes made by other apps, so leased folders are re-checked every second and leased files every 5 seconds; the lease is taken back when something changed.

**Tracing.** `adb shell setprop log.tag.PocketSMB DEBUG`, restart sharing, then `adb logcat -s PocketSMB` shows every request with its timing.

Measured on the test setup (Wi-Fi limited to about 19 MB/s): 200 MB up at 15 MB/s and down at 16 MB/s, opening a file and reading its first 1 MB in 0.45 s, seeking to 80% in 0.07 s.

## Helper files on the share
While sharing is on, the shared folder contains a **PocketDAV tools** folder with scripts to double-click on the PC: connect as SMB drive, connect as WebDAV drive, lift the 50 MB WebDAV limit (asks for administrator permission), disconnect, and a browser shortcut. The scripts contain no password. The folder is removed when sharing is turned off. If Android kills the app instead, the folder stays until the next start or stop.

## Build & install
Requires JDK 17 (set `JAVA_HOME`) and the Android SDK (API 35). The release build is signed with your local Android debug key; add your own signing config for a store release.
```powershell
.\gradlew.bat assembleRelease
```
```powershell
adb install -r app\build\outputs\apk\release\app-release.apk
```
On first launch, tap **Allow access** and enable *All files access* for PocketDAV.

## Connect from Windows 11
1. Phone and PC on the same network (or PC joined to the phone's hotspot).
2. In the app tap the power button.
3. On the PC: File Explorer â†’ **This PC** â†’ **â‹¯** â†’ **Map network drive**.
4. Folder: `\\<phone-ip>@8080\DavWWWRoot` (shown in the app) â†’ Finish â†’ sign in with the username/password from the app.

Or in PowerShell:
```powershell
net use P: \\<phone-ip>@8080\DavWWWRoot /user:android <password> /persistent:yes
```

### Windows tips
- **Files larger than 50 MB:** Windows' WebDAV client limits file size to 50 MB by default. Run once as Administrator:
  ```powershell
  Set-ItemProperty -Path HKLM:\SYSTEM\CurrentControlSet\Services\WebClient\Parameters -Name FileSizeLimitInBytes -Value 0xFFFFFFFF; Restart-Service WebClient
  ```
- **Big videos take long to open:** Windows' WebDAV client downloads the *whole* file before any app can read it (a 500 MB file took about 27 s on a 19 MB/s Wi-Fi link). To stream instead, open the web browser address (`http://<phone-ip>:8080/`) and click the video. The player page uses Range requests, so playback starts at once and seeking is instant. In VLC, use *Media â†’ Open Network Stream* with the file's `http://` address.
- **Slow first connection:** Settings â†’ Network & internet â†’ Proxy â†’ turn off *Automatically detect settings*.
- **"Network path not found":** check both devices are on the same network, and that the `WebClient` service is running (`Start-Service WebClient` as Admin).

## Project layout
| Path | What |
|---|---|
| `server/DavHandler.kt` | WebDAV methods (Windows-compatible) |
| `server/DavAuth.kt` | Digest + Basic authentication |
| `server/DavXml.kt`, `DavPaths.kt` | XML parsing/rendering, URL encoding, dates |
| `server/DavServer.kt` | Ktor CIO embedded server |
| `smb/` | SMB server: protocol engine, NTLMv2 sign-in, signing, leases |
| `service/WindowsTools.kt` | Helper scripts written to the share |
| `service/DavService.kt` | Foreground service, notification, wake/Wi-Fi locks |
| `ui/` | Compose screens: Home, Activity, Settings, folder picker |

Traffic is plain HTTP, so use it on networks you trust.

## Release signing
Release builds are signed with the key described in `keystore.properties` at the project root (not in git):
```properties
storeFile=pocketdav-release.jks
storePassword=...
keyAlias=pocketdav
keyPassword=...
```
Without that file, `assembleRelease` falls back to the debug key.

## Credits
This app was written by [Claude](https://claude.com/claude-code) (Anthropic's AI model, through Claude Code), directed and tested by [Danny-06](https://github.com/Danny-06).

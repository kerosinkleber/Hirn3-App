# Hirn³ for Android

A browser that shows only Hirn³, with its own VPN (WireGuard) to the FRITZ!Box at home.

## What it does

- Only this app uses the VPN (`IncludedApplications` with the app's own name). All other apps keep their normal connection.
- The VPN leads only to the PC with Hirn³ (`AllowedIPs` is narrowed to its address), although the key from the FRITZ!Box would allow the whole home network.
- The VPN opens with the app and closes 3 minutes after leaving it, so that uploads can finish.
- Hirn³ itself has no encryption, so the app never contacts the PC without the VPN (`MainActivity.Pages`). This also holds at home.
- You sign in on the page of Hirn³ with your name and password. The app keeps only the cookie of that session, never the password.
- After the address of the PC was changed in the settings, the app does not contact the old address any more.
- Links to other websites open in the phone's normal browser. Files such as PDFs are saved in `Downloads/Hirn3` and opened.
- "Take a photo" keeps the photo in the gallery too (album `Hirn3`).
- The VPN key is stored encrypted with a key of the phone's Android Keystore. It is never shown, and it is left out of backups.
- Connection settings: button on the error page, or hold the app icon → **Connection settings**.
- Other apps can share to **Hirn³ Inbox**: web addresses, texts (also .txt files), pictures and documents (PDF, EPUB, Word, Excel, PowerPoint, OpenDocument, RTF, DjVu, .mhtml). Several things shared at once: the app asks whether they become one find or one find each (`Share`, `Inbox`). What waits to be sent is kept on the phone and sent when Hirn³ can be reached, always through the VPN; an answer that got lost does not make a find twice. Something shared while nobody, or another profile, was signed in is sent only after asking.

Android allows one active VPN at a time: while the app is connected, another VPN app is switched off.

## Lost phone

1. FRITZ!Box page → **Internet** → **Permit Access** → **VPN (WireGuard)**: delete the connection of the phone.
2. Hirn³ on the PC: gear menu → **Profile**: sign the phone out.

## Building

Tools are in `C:\Claude\Hirn3-Tools` (Java 17, Gradle, Android SDK). In PowerShell:

```powershell
$t='C:\Claude\Hirn3-Tools'; $env:JAVA_HOME="$t\jdk"; $env:ANDROID_HOME="$t\android-sdk"; $env:ANDROID_USER_HOME="$t\android-user"; $env:GRADLE_USER_HOME="$t\gradle-home"
& "$t\gradle\bin\gradle.bat" -p C:\Claude\Hirn3-App :app:testDebugUnitTest :app:lintRelease :app:assembleRelease
```

Result: `app\build\outputs\apk\release\app-release.apk`. Raise `versionCode` in `app/build.gradle` for every update.

**Keep `signing\` and `local.properties`.** They hold the signing key and its password and are not in git. Without them, an update cannot be
installed over the old app; it would have to be removed and set up again.

## Code

`Vpn.java` (opening, checking and closing the VPN), `TunnelConfig.java` (narrows the settings of the FRITZ!Box), `PcAddress.java`,
`Store.java` (encrypted storage), `MainActivity.java` (browser), `FilePicker.java`, `Download.java`, `SetupActivity.java`.
Libraries: [WireGuard tunnel](https://github.com/WireGuard/wireguard-android) and
[ZXing Android Embedded](https://github.com/journeyapps/zxing-android-embedded) (QR codes).

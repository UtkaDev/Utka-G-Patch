# Utka G-Patch — Utka Google Patch

> [!WARNING]
> **Use Utka G-Patch at your own risk.** The software is provided as is, without warranty. To the fullest extent permitted by applicable law, the authors and contributors accept no liability for bootloops, bricked devices, data loss, system failures or any other damage arising from installing, using, updating or removing Utka G-Patch. Back up your data and prepare a recovery method before installation.

**[Beta 1.1](https://github.com/UtkaDev/Utka-G-Patch/releases/tag/v1.0.3-beta.1.1)** · **[Download APK](https://github.com/UtkaDev/Utka-G-Patch/releases/download/v1.0.3-beta.1.1/Utka-G-Patch-beta1.1.apk)**

[Русский](README_RU.md) · [Compatibility](COMPATIBILITY.md) · [Audit](AUDIT.md)

An LSPosed module for ColorOS. It integrates Google search gestures, launcher and dock customizations, monochrome icons, scrolling translation, font changes, Google Phone integration and optional Pixel system sounds. The corresponding Google apps and their services must already support the requested capabilities.

## Install and update

**Upgrading from a test build?** Beta 1.1 uses Android version code 70. Install over a build signed with the same release key. Debug builds use a different key. The release APK includes all 93 sounds.

1. Use a recoverable test device with Android 15 or later, KernelSU Next and LSPosed supporting libxposed API 101. Back up your settings and confirm root ADB recovery access before enabling system hooks.
2. Install a signed APK with `adb install -r Utka-G-Patch-beta1.1.apk`. Extract any distribution archive first. It contains an app, not a flashable module. Use the same signer for updates. Back up selections before changing packs. CI debug signatures can change between runs.
3. Enable Utka G-Patch in LSPosed. Review the [recommended scope](app/src/main/resources/META-INF/xposed/scope.list) and select installed hosts. Grant the app root, open it and reboot. Enable one feature at a time. Check the original behavior again after disabling it.

## Recovery and removal

From a trusted ADB shell with root access run `su -c 'sh /data/adb/utka-guard/guard.sh safe'`, disable Utka G-Patch in LSPosed and reboot. If Android cannot start, use the root manager's recovery mode to disable LSPosed. After fixing the cause, use the app recovery controls or replace `safe` with `clear` and reboot. Reapply restored fonts or sounds manually if needed.

Before uninstalling, select stock tones in Settings and Clock, turn off each feature, disable the module, reboot and verify restoration. Then run `adb uninstall dev.utkats`. Check [limitations](AUDIT.md) before relying on automatic cleanup.

## Build

Use JDK 21, Android SDK platform 36, Build Tools 35.0.0, Python 3.11+ and a POSIX shell. Set ANDROID_HOME and JAVA_HOME. On Windows use gradlew.bat.

```sh
python tools/audit.py
python -m unittest discover -s tests -v
./gradlew :app:lintDebug :app:assembleDebug :app:assembleRelease
```

Find APKs in `app/build/outputs/apk`. Release builds require external signing for installation. Set GPATCH_KEYSTORE to an absolute path outside Git and supply GPATCH_STORE_PASSWORD, GPATCH_KEY_ALIAS and GPATCH_KEY_PASSWORD through the environment. Keep the signing identity stable.

### Pixel System Sounds

Turn on **Google Pixel System Sounds** and reboot when prompted. The release APK includes 26 system sounds, 22 ringtones, 23 notification tones and 22 alarms. No ZIP is needed. Builds from source without the audio pack offer local ZIP import instead.

### Private build

The public source omits proprietary audio and tester contact details. With a licensed local audio tree containing ui, alarms, notifications and ringtones, run

```sh
python -m pip install mutagen
python tools/import_sounds.py /path/to/system/media/audio
./gradlew -PlocalPack=true :app:assembleDebug
```

Keep builds with personal assets local. Optional private/assets/community.properties keys are inName, inId, cnName and cnId. See [third-party notices](THIRD_PARTY.md) and [MIT terms](LICENSE).

## Contributors

- [@UtkaDev](https://github.com/UtkaDev) — Project owner

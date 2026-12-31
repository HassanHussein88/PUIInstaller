# PUI Installer 3.8.92 — fork build (upstream 3.8.91 merged)

Fork of [sakurakingfifth-debug/PUIInstaller](https://github.com/sakurakingfifth-debug/PUIInstaller),
built for a OnePlus 15 (CPH2747) on ColorOS 17 / Android 17 (API 37), rooted with
KernelSU/BreKSU + SUSFS and NoMount as the metamodule.

This build is upstream **v3.8.91** (2026-12-29) merged into the fork, so it carries
both sides:

## From upstream 3.8.91

- **Normal-app install sessions** no longer register a foreign installer package
  name. `createSession` used to throw `Package com.android.vending does not belong
  to <uid>` and nothing ever installed. The installer name is now set only when PUI
  actually holds `INSTALL_PACKAGES`.
- **`.res` and other non-standard-suffix packages** can be deleted after install.
- **Packages shared by in-app updates** are read through the grant the sharing app
  gave; root `content read` is only used for providers whose class or authority
  contains `fileprovider`. URI-grant diagnostics added to the log.

## From the fork

- **Root-first install.** With `su` available PUI runs `pm install -r -d -t` and
  creates no session at all: no confirm dialog, no `INSTALL_PACKAGES`, no module,
  and the session flow stays as the fallback when root is not granted.
- **Confirm-intent loop guard.** When the system's `STATUS_PENDING_USER_ACTION`
  intent resolves back at PUI itself, it stops re-entering its own confirm screen.
- **`UninstallActivity` on API 37.** It crashed before `onCreate` with
  `Resources.addLoaders(...) on a null object reference` inside
  `ActivityThread.performLaunchActivity`; the activity is now declared like the
  screens that do launch on that device and every resource-touching call is guarded.
- **No shared-view kit.** The proprietary `gsai.sdk:sharedview-kit` AAR is removed so
  the build runs on GitHub runners and redistributes nothing proprietary.

## Merge resolution

One conflict, in `InstallEngine.kt`: both sides had fixed the installer-package-name
bug. Upstream's shape was kept (`resolveInstallerPackage` returns null without
`INSTALL_PACKAGES`, the call site skips `setInstallerPackageName`), and the fork's
`applyInstallerPackage` helper was dropped because upstream's version does the same
thing. No fork behaviour is lost.

## Which APK

| File | Package name | Use |
|---|---|---|
| `PUIInstaller-standalone-*.apk` | `com.panl.pui` | Normal app next to the stock installer; installs through root. |
| `PUIInstaller-google-*.apk` | `com.google.android.packageinstaller` | For the module that takes over the system installer on ColorOS / Pixel. |
| `PUIInstaller-aosp-*.apk` | `com.android.packageinstaller` | Same, for ROMs whose installer is the AOSP one. |

Signatures are generated inside the CI run, so they will not match a previously
installed PUI signed with another key.

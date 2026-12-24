# PUI Installer 3.8.91 — fork build

Fork of [sakurakingfifth-debug/PUIInstaller](https://github.com/sakurakingfifth-debug/PUIInstaller)
built for a OnePlus 15 (CPH2747) on ColorOS 17 / Android 17 (API 37), rooted with
KernelSU/BreKSU + SUSFS and NoMount as the metamodule.

## What changed

**1. Installs no longer loop on "installing" when PUI is not privileged.**
The loop was: PUI commits a session, the system answers `STATUS_PENDING_USER_ACTION`
with a confirm intent, that intent resolves back to PUI itself (it is the installer
package), PUI's own confirm screen commits its own session again, forever
(9 `CONFIRM_INSTALL` intents in 6 seconds). Now, when PUI is unprivileged and the
confirm intent points back at itself, the receiver stops re-entering the confirm flow
and completes the session with root (`pm install-commit`), or fails with a clear
message when root is unavailable.

**2. Root-first install path.**
When `su` is available, PUI does not create a `PackageInstaller` session at all: it
runs `pm install -r -d -t` as root. No session, no confirm dialog, no
`INSTALL_PACKAGES`, no module, and it does not care that the system partitions are
EROFS + dm-verity. The session flow stays as the fallback when root is not granted.

**3. Unprivileged sessions no longer set a foreign installer package name.**
Setting `com.android.vending` / `com.android.shell` on a session without
`INSTALL_PACKAGES` made `createSession` throw
`Package com.android.vending does not belong to <uid>`, so nothing ever installed.
The installer name is now only set when PUI actually holds the permission.

**4. `UninstallActivity` on API 37.**
It crashed before `onCreate` with `Resources.addLoaders(...) on a null object
reference` inside `ActivityThread.performLaunchActivity`. The activity is now declared
exactly like the screens that do launch on that device (plain theme, no
`launchMode`), and every resource-touching call in `onCreate` is guarded.

**5. No shared-view kit.**
The `gsai.sdk:sharedview-kit` dependency (ITGSA internal Maven, proprietary AAR) is
removed so the build works on GitHub runners and the fork redistributes nothing
proprietary. Page transitions fall back to the theme's own window animation. Nothing
else changes.

**6. Module scripts work with NoMount on EROFS.**
When NoMount is detected the module no longer overlays whole `priv-app` directories
(which made PMS find zero installers on NoMount 2.4.0 and hang at boot) and does not
create bind mounts. It injects the single APK file through `nm rule add` instead, and
only falls back to `mount --bind` when NoMount is not there. No system partition is
ever written to, so dm-verity stays intact.

## Which APK

| File | Package name | Use |
|---|---|---|
| `PUIInstaller-standalone-*.apk` | `com.panl.pui` | Install this one. Lives next to the stock installer and next to an existing PUI, installs through root. Can be set as the default handler for APK files. |
| `PUIInstaller-google-*.apk` | `com.google.android.packageinstaller` | Only for the module route that takes over the system installer. Cannot coexist with an existing PUI of the same name. |

Both are signed with a keystore generated inside the CI run. The signature is
therefore **not** the AOSP test key and will not match a previously installed PUI
signed with one — uninstall the old copy first, or install the standalone build
alongside it.

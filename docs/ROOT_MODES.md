# PRoot and Chroot runtime modes

The existing Omalauncher app keeps its Android/Wayland window model and rootfs. PRoot remains the default; Chroot is an optional mode selected in Settings → Linux after the Linux session is fully stopped.

## Compatibility

- Keep the existing `applicationId` and namespace (`dev.omalauncher`).
- Keep manifest component names, existing preference keys, rootfs location and user data.
- Existing installs default to PRoot. Changing modes does not reinstall or move the rootfs.
- Linux GUI apps continue to use the existing Wayland server and Android window tasks.

## Implementation

The existing `Proot` class remains the shared owner of path translation, rootfs and process lifecycle. Its `process()` method selects the persisted `RuntimeMode`:

- `PROOT` uses the existing patched Termux PRoot invocation without changing its environment.
- `CHROOT` runs the same guest command through the root provider in a private mount namespace. It binds the existing `/dev`, `/proc`, `/sys`, temporary, runtime, storage and launcher-data paths.
- Chroot mount targets are checked to remain inside the existing app-private rootfs. Bind mounts are cleaned up when the command exits.
- Guest commands run through the rootfs `setpriv` with an empty capability bounding set and `no-new-privs`; no general-purpose root shell is exposed to widgets.
- Chroot is only selectable after Linux is fully stopped. PRoot remains selectable without root access.

## Capability checks

Before enabling Chroot, the app checks that:

1. The root provider responds as UID 0.
2. `unshare` can create a private mount namespace.
3. Bind mounts and unmounts work inside that namespace.
4. `chroot`, `mount` and the rootfs `/usr/bin/setpriv` are available.
5. The existing rootfs is present inside the app's private data directory.

A failed check leaves PRoot available. Android system partitions are never remounted and verified-boot state is never changed.

## Validation still required

The code path is implemented, but must still be built and tested on rooted and non-rooted arm64 devices. In particular, confirm that the device's root provider, mount namespace behavior and Android graphics/device permissions work with the selected rootfs. Chroot remains opt-in; do not treat a successful capability probe as proof that every Linux GUI application will work.

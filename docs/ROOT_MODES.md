# PRoot and Chroot runtime modes

This change adds PRoot/Chroot selection to the existing Omalauncher codebase while preserving its Android/Wayland window model.

Compatibility is mandatory: keep the existing `applicationId` and namespace (`dev.omalauncher`), manifest component names, persisted preference keys, rootfs location and existing installation data. Do not rename the app, package, activities, services or internal identifiers as part of this feature.

## Product goals

- Keep PRoot as the default and fully supported unprivileged mode.
- Offer Chroot only when the device has a working root provider and the
  required kernel/mount features are available.
- Reuse one distribution root filesystem and the same home directory in both
  modes. Switching modes must stop the current session cleanly first.
- Keep Linux GUI applications as normal Omalauncher Android tasks/windows;
  do not replace the compositor with a separate VNC desktop.
- Never silently elevate privileges. The user explicitly selects Chroot and
  approves the root-provider prompt.

## Runtime model

The existing `Proot` object remains the owner of the rootfs, path translation and process lifecycle. Its `process()` method selects the persisted runtime mode, so the terminal, app launcher, widgets and Wayland windows keep using their existing interfaces:

- `LinuxRuntime`: start, stop, execute, queryStatus and capability checks.
- `ProotRuntime`: wraps the existing patched Termux PRoot invocation. It must
  preserve the current environment, path translation, signals and exit codes.
- `ChrootRuntime`: uses a narrowly scoped root helper. The helper validates
  the selected rootfs path, prepares only the mounts needed by the distro,
  enters the rootfs, drops unnecessary capabilities where possible, and
  launches the requested command. It must not expose a general-purpose
  privileged shell to widgets or guest applications.
- `RuntimeMode`: persisted setting with `PROOT` as the default. A mode change
  is applied only after all Linux processes/windows are shut down.

## Chroot capability checks

Chroot is not equivalent to PRoot and cannot be enabled merely because a
`su` binary exists. Before offering it, the app checks:

1. A root provider responds to a harmless identity/capability probe.
2. The device permits the required mount namespace and bind mounts.
3. The rootfs is on a filesystem/location usable by the helper.
4. Required `/dev`, `/proc`, `/sys` and Android integration mounts can be
   prepared safely for this device.
5. The target architecture and userspace match the device ABI.

If a check fails, explain the missing capability and leave PRoot available.
Do not remount Android system partitions or change verified-boot state.

## UI

Add Settings → Linux environment → Runtime mode:

- PRoot (recommended; no root required)
- Chroot (requires root; show a capability check before activation)

Show the active mode and a clear status/error message. The Linux app launcher,
terminal and window manager should not need to know which runtime is active.

## Migration and compatibility

- Existing installations remain in PRoot mode after updating.
- Do not move, delete or recreate the existing rootfs when changing modes.
- Back up runtime configuration before migration.
- If Chroot fails to start, offer an explicit switch back to PRoot; never
  silently retry a privileged command in another mode.
- Keep the original upstream license and third-party notices intact.

## Implementation sequence

1. Trace the current PRoot launch, process lifecycle, environment and window
   launch paths; add tests around the existing behavior.
2. Extract the runtime interface without changing PRoot behavior.
3. Add settings model/UI and capability-reporting tests.
4. Implement a minimal, auditable root helper and Chroot integration behind
   an experimental feature flag.
5. Test on rooted and non-rooted arm64 devices, including failure and rollback
   paths, before enabling Chroot by default.

## Device-specific note

Root availability, Android version and CPU architecture do not prove that a
particular kernel supports all Chroot requirements. Device capability checks
must determine availability at runtime. PRoot remains the safe fallback.

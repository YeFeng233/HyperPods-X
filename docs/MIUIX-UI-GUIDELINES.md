# HyperPods-X Miuix UI guidelines

Read this file before changing the Miuix settings renderer. The source is
[Mishka's UI guidelines](https://github.com/YuKongA/Mishka/blob/bbd7960527d38c50b330a5e72ff93b605d1df644/docs/ui-guidelines.md),
retrieved on 2026-10-30. An unchanged copy is in
[reference/mishka-ui-guidelines.md](reference/mishka-ui-guidelines.md).
The rules below adapt its reusable UI conventions to this single-activity,
physical-device settings app. Mishka's proxy, subscription, traffic and tab-rail
rules do not apply here.

- Keep routes, section order, capability filtering and labels in `SettingsCatalog`.
  Both themes render that catalog; the Miuix renderer owns no device settings.
  Preserve the iOS component tree, materials and typography when updating shared data.
- Follow the [miuix demo](https://github.com/compose-miuix-ui/miuix/tree/593e74a4aecad2ab64754a2be5507d7f0426b193/example/shared)
  for HyperOS 4 controls and semantic theme colors. Use native arrow, switch and
  radio preferences. Use `GlassDropdownPreference` for appearance and language,
  `GlassTextField` for renaming, and `GlassDialog` for action errors.
- Each page owns its `GlassTopAppBar`, list state and blur backdrop. The large
  title collapses with the list on phones. Wide and short windows use a compact
  bar. Use the same app bar scroll behavior for overscroll and the scrollbar.
- Center lists within an 800dp column on wide screens and respect system insets.
  Use 12dp side margins and 6dp between cards. The first card has 12dp of top
  spacing. A leading section title supplies its own spacing.
- Multirow groups use individually keyed lazy card segments. First/last segments
  use clipped 16dp squircle corners, middle rows use a plain fill. Native preference
  content owns row padding. Static explanatory cards may remain a single item.
- Use squircle backgrounds for noninteractive fills, squircle clipping for images,
  and squircle surfaces for clickable custom shapes. Do not add offscreen clipping
  to pure fills. Native controls already supply their own shapes and feedback.
- Prefer Miuix icons. The native AirPods selector uses the installed Settings
  plugin's day/night circles and selection rings with the same inner mode artwork
  as the iOS theme. Battery levels and charging states use the miuix `BatteryNew` symbols. These renderer-specific resources must not replace iOS resources.
- Read confirmed values from `PodsState`, write through `PodsService` or
  `DeviceRepository`, and retain existing capability and pending checks. App-side
  ear automation and the earbud firmware sensor setting are different controls.
  Listening changes reuse the tested optimistic-intent reducer and serial command
  queue, including disconnect and timeout recovery.
- Collect screen flows with lifecycle awareness. Keep high-frequency state reads in
  draw/layout when possible. Do not create global device caches or perform protocol,
  root, host-restart or permission work during composition.
- Preserve the explicit device-settings entry point and current application data.
  Use `adb install -r` for updates; the user performs visual acceptance on the phone.

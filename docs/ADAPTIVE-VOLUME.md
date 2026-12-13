# AirPods volume synchronization

## Evidence

The reference was macOS 27.3 (26C60), arm64e, with AirPods Pro 3. Addresses below are local to that build. Packet examples are reconstructed from the sender and receiver and checked against the decoded logs. They are not captures of Android traffic.

| Component | Function | Observed behavior |
| --- | --- | --- |
| bluetoothd | `0x100512CE0`, `0x1002CE448`, `0x1002D79C8`, `0x1000D0E44` | Source support selector 0 controls bit 3 of the 64-bit source mask sent in `0x4D`. Preserve the module's other bits. |
| bluetoothd | `0x1000D0B78`, `0x1000D1864` | `0x4C` has a little-endian two-byte payload length. The transmitted length excludes the extra allocation byte. |
| bluetoothd | `0x1002E9E94`, `0x1002EA1FC` | Target percentages become scalars. Both timing fields are unsigned 16-bit milliseconds. DRC reports go through a separate handler. |
| BTAudioHALPlugin | `0x2DF60`, `0x31280`, `0x397B0`, `0x39D6C` | Update the media and telephony devices when present, then write the active device level back. This path consumes two targets and does not synthesize a timed sequence of volume steps. |
| BTAudioHALPlugin | `0x78C70`, `0x12BC8` | Classify manual changes by active profile. The observed manual path sets ramp-in-progress to zero. |
| bluetoothd | `0x10035C2D8`, `0x1004C96E4`, `0x1004C959C` | Category values are media 1, phone 2 and voice command 3. Manual changes use subtype 3. A separate ramp-end sender uses subtype 2. |
| bluetoothd | `0x1006D28F0` | Truncate the normalized value multiplied by 127 for AVRCP. |

The 23:14:46 reference transfer confirmed ownership at +141 ms, reported media 56, phone 53 and voice 56 at +307 ms, then wrote `0x47`. The AVRCP report at +381 ms was 55.905510%. A2DP started at +406 ms. A second transfer at 22:34:44 also placed the target after ownership and before stream start. This establishes an observed order, not a fixed delay.

## Wire examples

```
04 00 04 00 4D 00 DF 00 00 00 00 00 00 00   source mask used by HyperPods
04 00 04 00 4C 00 08 00 01 38 35 38 64 00 64 00   target 56/53/56, 100/100 ms
04 00 04 00 4C 00 05 00 03 01 32 37 00   manual media change from 50 to 55
04 00 04 00 4C 00 03 00 04 01 00   DRC enablement
04 00 04 00 4C 00 03 00 04 37 01   DRC coefficient 55
```

## Android behavior and limits

The hub scopes reports to one AACP session. It waits for `0x26` enablement. An explicit takeover also waits for `0x06` ownership or a local active `0x0E` source report. A device that has yielded cannot regain ownership from a stale source report. A target expires after 1.5 s. The 100 ms readiness retry, 250 ms manual priority window and 1 s broadcast echo window are Android choices.

The Bluetooth process verifies the selected device, actual media or SCO route, mute and absolute-volume support. On the inspected HyperOS Bluetooth build, `AvrcpVolumeManager.setVolume` applies an accessory volume through AudioService, updates the per-device cache and may show the system volume panel. The module checks the resulting index before echoing the raw level. The ordinary `sendVolumeChanged` skips cached indexes. A direct per-device write avoids a temporary level change. Older services may only support an index-based fallback. Android retains control of AVRCP registration and incoming changes. An observed remote report is diagnostic and cannot establish acoustic gain.

Only the active Android stream is updated. Voice-command targets and DRC metadata are decoded without applying an unverified DSP effect. No ramp-end message is generated because this path does not start a software ramp. Android's stream-change broadcast can also come from other apps, and an identical index may have no broadcast. The automatic echo filter relies on the before/after pair.

## Device verification

1. After installing, restart the Bluetooth process to load the updated native host and reconnect so the feature mask is renegotiated. With personalized volume enabled, compare `Adaptive volume` entries with the A2DP device index and any `AVRCP report` entries. On a 150-step device, target 56 maps to AVRCP 71 and index 84.
2. Switch from the Mac during media playback. Verify that the active route belongs to the bound earbuds. Verify the absence of the old temporary down/up pair. Repeat with personalized volume off and check the current-index resync.
3. Change the phone volume or swipe the stem. Check `Manual volume` entries. An automatic change must not cause a manual report back. Repeat with mute, another output, a call and an interrupted takeover.
4. Compare audible level before and after a small manual adjustment at a comfortable volume. Record both devices' clock offsets for cross-device timelines.

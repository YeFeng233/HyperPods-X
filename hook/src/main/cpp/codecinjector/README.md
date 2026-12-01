# CodecInjector audio port

Source: https://github.com/wxxsfxyzm/CodecInjector/tree/c9230b3575843b2336eedf4069aed655911d2873

Copyright (C) 2026 wxxsfxyzm. GPL-3.0-or-later.

This directory includes the generic Bluetooth stack adapter, AAC-ELD plugin, Dolby effect
client, AOSP Audio Effect AIDL bindings and xz-embedded decoder. HyperPods-X adapts the
peer selection and render controls to its bound AirPods and forwards the calibrated
rotation vector directly to the effect. The APK builds the codec adapter from source and
uses the system FDK AAC encoder and vendor Dolby effect on the device.

The upstream Section 7 permission is preserved in `app/src/main/assets/licenses/CodecInjector.txt`.
The AOSP code uses Apache 2.0. The xz-embedded terms are in `third_party/xz-embedded/COPYING`.

# HyperDesk — Apple Sidecar Wireless 2nd Hyprland Monitor & Touchscreen

Part of the **[HyperSuite](https://github.com/sntdashi/HyperSuite)** Continuity Ecosystem bridging **POCO F6 (HyperOS 4 / Android 17)** and **Arch Linux (Hyprland + Caelestia Shell / Quickshell)**.

## Features
- **On-Demand Hyprland Virtual Display (`HYPERDESK`):** Creates a native headless 1080p60 virtual output right beside `eDP-1` when started, and cleanly removes it when ended.
- **Zero-Latency Hardware H.264 Streaming (`:47293`):** Streams `libx264` zero-latency Annex-B frames (`bframes=0`, `repeat-headers=1`) directly into Snapdragon 8s Gen 3's hardware `MediaCodec` (`KEY_LOW_LATENCY=1`) OLED `SurfaceView`.
- **Full Multitouch Backchannel:** 1-finger tap/drag, long-press right-click, 2-finger smooth scroll (mapped via Hyprland native IPC socket + `/dev/uinput`), plus 1-tap **"Pull Win"** to teleport your active Arch window straight onto POCO F6.

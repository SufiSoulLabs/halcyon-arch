# Halcyon Arch

Lean native Android 13–16 (OxygenOS 16) living **Museum Arch** standalone home-screen widget (plus optional Live Wallpaper mode) powered by Halcyon's 3 painted worlds (**Momiji Mist**, **Ember Lagoon**, **Fuji Sakura**).

- **True Standalone Living Widget (keeps your own wallpaper untouched):**
  - **Layer 1 (`ViewFlipper` + read-only `FrameProvider`):** Bakes a seamless 24-frame (12fps) sculpted Museum Arch WebP loop on disk (shimmering mirror-lake waves, rising wish lanterns, solar daylight grading, and live weather) — OxygenOS Launcher plays it natively at **0.0% app CPU** and pauses automatically when offscreen.
  - **Layer 2 (`ProgressBar` `<animated-vector>`):** Native 60fps RenderThread floating stardust & shooting-star shimmer overlay.
  - **2-zone taps:** Tap upper sky to cycle worlds & summon a shooting star; tap lower lake for expanding ripples.
- **Optional Live Wallpaper Mode:** Hardware-accelerated AGSL `RuntimeShader` adding 60Hz phone-tilt parallax and zero-permission `AudioManager` music beats.
- **Zero third-party runtime dependencies & zero sensitive permissions:** No `NotificationListenerService`, no microphone, no GPS, no Accessibility service (Play Protect clean).

## Build & Install (OnePlus / OxygenOS 16)

```bash
gradle testDebugUnitTest assembleRelease
adb install -r app/build/outputs/apk/release/app-release.apk
```

1. Open **Halcyon Arch** → tap **Pin Living Arch Widget (4×3)** (or add **Halcyon Living Arch** from your home-screen widget picker).
2. Tap upper sky on the widget to cycle worlds, or tap lower lake for a ripple burst.
3. *(Optional)* Use **Set as Live Wallpaper** inside the app if you also want 60Hz phone-tilt gyro & live music beats.

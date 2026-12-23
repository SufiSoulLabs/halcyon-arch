# Halcyon Arch

Lean native Android 13–16 (OxygenOS 16) living **Museum Arch** home-screen portal powered by Halcyon's 3 painted worlds (**Momiji Mist**, **Ember Lagoon**, **Fuji Sakura**) and an Android AGSL `RuntimeShader`.

- **Zero third-party runtime dependencies** (pure Android SDK + Kotlin + AGSL; no WebView, no Three.js, no Compose in the wallpaper service).
- **0.0% standby CPU/GPU**: `Choreographer` and gravity sensor immediately stop in `onVisibilityChanged(false)`; auto-freezes on Battery Saver.
- **Reacts automatically** to real solar time (auto-cycles Fuji → Momiji → Ember, or pin any world), Open-Meteo weather (free, zero API key, 60-min Doze-friendly `JobScheduler`), and active music playback via zero-permission `AudioManager.isMusicActive()`.
- **Zero sensitive permissions** — no `NotificationListenerService`, no microphone, no GPS, no Accessibility service.
- **2-zone transparent Museum Arch `AppWidget`** reserves grid space so icons never cover the arch and forwards sky taps (shooting star) & lake taps (ripples + rising wish lantern).

## Build & Install (OnePlus / OxygenOS 16)

```bash
gradle testDebugUnitTest assembleRelease
adb install -r app/build/outputs/apk/release/app-release.apk
```

1. Open **Halcyon Arch** → tap **Set as Live Wallpaper**.
2. Tap **Pin Transparent Arch Widget (4×3)** to reserve grid space over the Arch (or adjust Arch Vertical Position / Width sliders to match your launcher grid).
3. *(Optional)* Tap **OxygenOS Battery Settings** → set Battery to **Unrestricted** so OxygenOS never evicts the live wallpaper after heavy games.

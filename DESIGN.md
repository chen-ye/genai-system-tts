---
name: GenAI System TTS
description: A quiet, purely tonal Material Design 3 voice console inspired by Google Pixel Recorder for on-device ML Kit GenAI System TTS management.
colors:
  deep-pine-teal: "#0e6b5e"
  mint-container: "#a2f2e2"
  deep-pine-ink: "#00201b"
  muted-sage: "#4a635e"
  sage-container: "#cce8e1"
  sage-ink: "#06201b"
  steel-slate: "#436278"
  steel-container: "#c8e6ff"
  steel-ink: "#001e2e"
  recording-crimson: "#ba1a1a"
  crimson-container: "#ffdad6"
  crimson-ink: "#410002"
  mineral-mist: "#f5faf8"
  surface-container-lowest: "#ffffff"
  surface-container-low: "#eff5f2"
  surface-container: "#e9efed"
  surface-container-high: "#e3e9e7"
  surface-container-highest: "#dae5e1"
  ink-charcoal: "#171d1b"
  ink-muted: "#3f4946"
  outline-hairline: "#bfc9c5"
  night-pine-bg: "#0e1513"
  night-surface-low: "#171d1b"
  night-surface: "#1b211f"
  night-teal: "#86d6c6"
  night-teal-container: "#005046"
  night-coral: "#ffb4ab"
rounded:
  xs: "4px"
  sm: "8px"
  md: "10px"
  lg: "12px"
  xl: "16px"
  full: "9999px"
spacing:
  xs: "4px"
  sm: "6px"
  md: "8px"
  base: "10px"
  lg: "12px"
  gutter: "14px"
  xl: "16px"
  xxl: "24px"
---

# Design System: GenAI System TTS

North Star: "The Quiet Console"
- **Semantic Signal Rule**: Saturated `primary`, `tertiary`, and `error` containers belong strictly to active voice selection, readiness/download status, and primary CTAs; resting cards stay within neutral `surfaceContainer*` steps.
- **Dynamic-First Fallback Rule**: Components consume `MaterialTheme.colorScheme` roles so Material You wallpaper theming and dark mode resolve cleanly.
- **Tonal Step Over Shadow Rule**: Separate cards and voice rows by stepping `surfaceContainer*` levels rather than drop shadows or heavy borders.
- **Touch & Scale Discipline**: Maintain `>=48dp` minimum touch targets and Material 3 `sp` typography roles without fixed-height wrappers that clip scaled text.
- **Platform Alignment (API 37.1 / Material 3)**: Built against `androidx.compose:compose-bom:2026.12.00` (`material3` 1.5.0) with `compileSdk = 37`, `compileSdkMinor = 1` targeting Android 17 (`targetSdk = 37`, `minSdk = 30`) with `enableEdgeToEdge()`, `Scaffold` + `imePadding()` / `navigationBarsPadding()`, and predictive back enabled.
- **Launcher Icon (Bridge 2 · Sine-Wave Bridge)**: Adaptive + Material You monochrome icon (`mipmap-anydpi/ic_launcher.xml` + `drawable/ic_launcher_{background,foreground,monochrome}.xml`) pairing a radial `#137D6E` → `#095046` background with split `#FFFFFF` ceramic vessels and a `#A2F2E2` tangent-arc sine wave inside foreground `r <= 33` (`min_feature >= 4.4`, `min_gap >= 4.0`) and baked `0.88×` monochrome paths around `(54, 54)` inside `r <= 29.5` (`min_gap >= 3.6`) for stock Pixel themed-icon breathing room. Regenerate or verify via `python3 scripts/generate_icon.py [--check]`.

export const FPS = 60;
export const WIDTH = 1080;
export const HEIGHT = 1920;

export const SCENES = {
  hook: { from: 0, duration: 180 },        // 0:00 - 0:03
  preClass: { from: 180, duration: 300 },  // 0:03 - 0:08
  inClass: { from: 480, duration: 360 },   // 0:08 - 0:14
  settings: { from: 840, duration: 240 },  // 0:14 - 0:18
  outro: { from: 1080, duration: 240 },    // 0:18 - 0:22
} as const;

export const TOTAL_DURATION = 1320; // 22s @ 60fps

export const BRAND = {
  teal: "#0F8F7F",
  tealBright: "#14B8A6",
  tealMint: "#5EEAD4",
  amber: "#F59E0B",
  bgDark: "#061211",
  bgMid: "#0B2220",
  textPrimary: "#F4FFFD",
  textMuted: "rgba(218, 245, 240, 0.76)",
} as const;

/**
 * Adjust startFromSec / playbackRate after dropping your real screen recordings
 * into public/footage/ so the most important moment hits right on beat.
 */
export const CLIP_TUNING = {
  lockscreen: {
    file: "footage/01_lockscreen.mp4",
    startFromSec: 0,
    playbackRate: 1.0,
  },
  expand: {
    file: "footage/02_island_expand.mp4",
    startFromSec: 0,
    playbackRate: 1.0,
  },
  settings: {
    file: "footage/03_settings.mp4",
    startFromSec: 0,
    playbackRate: 1.15,
  },
  bgm: {
    file: "footage/bgm.mp3",
    volume: 0.35,
  },
} as const;

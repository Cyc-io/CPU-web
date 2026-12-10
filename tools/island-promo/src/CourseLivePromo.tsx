import React from "react";
import {
  AbsoluteFill,
  Audio,
  Easing,
  OffthreadVideo,
  Sequence,
  interpolate,
  spring,
  staticFile,
  useCurrentFrame,
  useVideoConfig,
} from "remotion";
import { BRAND, CLIP_TUNING, FPS, SCENES, TOTAL_DURATION } from "./config";
import footageManifest from "./footageManifest.json";
import { PhoneFrame } from "./components/PhoneFrame";
import { MockScreen } from "./components/MockScreen";

const FONT_STACK = '"PingFang SC", "MiSans", "HarmonyOS Sans SC", "Microsoft YaHei", sans-serif';

const AmbientBackground: React.FC = () => {
  const frame = useCurrentFrame();
  const drift = Math.sin(frame / 90) * 45;

  return (
    <AbsoluteFill
      style={{
        background: `linear-gradient(165deg, ${BRAND.bgDark} 0%, ${BRAND.bgMid} 52%, #04100F 100%)`,
        overflow: "hidden",
      }}
    >
      <div
        style={{
          position: "absolute",
          top: -160 + drift,
          left: -120,
          width: 760,
          height: 760,
          borderRadius: "50%",
          background: "radial-gradient(circle, rgba(20, 184, 166, 0.24) 0%, transparent 70%)",
          filter: "blur(40px)",
        }}
      />
      <div
        style={{
          position: "absolute",
          bottom: -220 - drift,
          right: -140,
          width: 820,
          height: 820,
          borderRadius: "50%",
          background: "radial-gradient(circle, rgba(15, 143, 127, 0.22) 0%, transparent 72%)",
          filter: "blur(48px)",
        }}
      />
    </AbsoluteFill>
  );
};

const SceneHeader: React.FC<{
  kicker?: string;
  title: string;
  subtitle: string;
  accentColor?: string;
}> = ({ kicker, title, subtitle, accentColor = BRAND.tealMint }) => {
  const frame = useCurrentFrame();
  const { fps } = useVideoConfig();
  const enter = spring({ frame, fps, config: { damping: 16, stiffness: 120 } });
  const opacity = interpolate(frame, [0, 16], [0, 1], { extrapolateRight: "clamp" });

  return (
    <div
      style={{
        width: "100%",
        paddingTop: 128,
        paddingInline: 76,
        textAlign: "center",
        fontFamily: FONT_STACK,
        opacity,
        transform: `translateY(${(1 - enter) * 32}px)`,
        zIndex: 10,
      }}
    >
      {kicker && (
        <div
          style={{
            display: "inline-block",
            padding: "8px 22px",
            borderRadius: 999,
            background: "rgba(20, 184, 166, 0.16)",
            border: "1px solid rgba(94, 234, 212, 0.32)",
            color: accentColor,
            fontSize: 26,
            fontWeight: 600,
            letterSpacing: 1.5,
            marginBottom: 22,
          }}
        >
          {kicker}
        </div>
      )}
      <div
        style={{
          fontSize: 68,
          fontWeight: 800,
          color: BRAND.textPrimary,
          lineHeight: 1.18,
          letterSpacing: -0.5,
        }}
      >
        {title}
      </div>
      <div
        style={{
          marginTop: 18,
          fontSize: 34,
          fontWeight: 500,
          color: BRAND.textMuted,
          lineHeight: 1.4,
        }}
      >
        {subtitle}
      </div>
    </div>
  );
};

const FootageOrMock: React.FC<{
  kind: "lockscreen" | "expand" | "settings";
  zoom?: number;
  zoomOrigin?: string;
}> = ({ kind, zoom = 1, zoomOrigin = "50% 10%" }) => {
  const hasReal = footageManifest[kind];
  const cfg = CLIP_TUNING[kind];

  return (
    <div
      style={{
        width: "100%",
        height: "100%",
        transform: `scale(${zoom})`,
        transformOrigin: zoomOrigin,
      }}
    >
      {hasReal ? (
        <OffthreadVideo
          src={staticFile(cfg.file)}
          startFrom={Math.round(cfg.startFromSec * FPS)}
          playbackRate={cfg.playbackRate}
          muted
          style={{
            width: "100%",
            height: "100%",
            objectFit: "cover",
          }}
        />
      ) : (
        <MockScreen mode={kind} />
      )}
    </div>
  );
};

const HookScene: React.FC = () => {
  const frame = useCurrentFrame();
  const { fps } = useVideoConfig();
  const pop = spring({ frame, fps, config: { damping: 14, stiffness: 110 } });
  const phoneRise = spring({ frame: Math.max(0, frame - 24), fps, config: { damping: 18, stiffness: 90 } });
  const fadeOut = interpolate(frame, [155, 180], [1, 0], { extrapolateLeft: "clamp", extrapolateRight: "clamp" });

  return (
    <AbsoluteFill style={{ alignItems: "center", opacity: fadeOut }}>
      <div
        style={{
          marginTop: 220,
          paddingInline: 72,
          textAlign: "center",
          fontFamily: FONT_STACK,
          transform: `scale(${0.92 + 0.08 * pop})`,
        }}
      >
        <div style={{ fontSize: 74, fontWeight: 800, color: BRAND.textPrimary, lineHeight: 1.24 }}>
          赶早八，
          <br />
          还要解锁翻课表？
        </div>
        <div style={{ marginTop: 24, fontSize: 34, color: BRAND.tealMint, fontWeight: 600 }}>
          药大拾间 Android · 全新「上课实况」
        </div>
      </div>

      <div style={{ marginTop: 84 }}>
        <PhoneFrame
          scale={1.08}
          translateY={(1 - phoneRise) * 260}
          rotateX={(1 - phoneRise) * 14}
          highlightTopCard={interpolate(frame, [70, 110], [0, 0.9], {
            extrapolateLeft: "clamp",
            extrapolateRight: "clamp",
          })}
        >
          <FootageOrMock kind="lockscreen" />
        </PhoneFrame>
      </div>
    </AbsoluteFill>
  );
};

const PreClassScene: React.FC = () => {
  const frame = useCurrentFrame();
  const { fps } = useVideoConfig();
  const enter = spring({ frame, fps, config: { damping: 18, stiffness: 100 } });
  const zoom = interpolate(frame, [45, 140, 250, 290], [1.0, 1.24, 1.24, 1.04], {
    easing: Easing.inOut(Easing.cubic),
    extrapolateLeft: "clamp",
    extrapolateRight: "clamp",
  });
  const fadeOut = interpolate(frame, [275, 300], [1, 0], { extrapolateLeft: "clamp", extrapolateRight: "clamp" });

  return (
    <AbsoluteFill style={{ alignItems: "center", opacity: fadeOut }}>
      <SceneHeader
        kicker="课前提醒"
        title="上课实况 · 来了"
        subtitle="课前自动浮现，教室与时间一眼看清"
      />
      <div style={{ marginTop: 56 }}>
        <PhoneFrame
          scale={1.02}
          translateY={(1 - enter) * 120}
          highlightTopCard={interpolate(frame, [60, 110, 240, 280], [0, 1, 1, 0], {
            extrapolateLeft: "clamp",
            extrapolateRight: "clamp",
          })}
        >
          <FootageOrMock kind="lockscreen" zoom={zoom} zoomOrigin="50% 14%" />
        </PhoneFrame>
      </div>
    </AbsoluteFill>
  );
};

const InClassScene: React.FC = () => {
  const frame = useCurrentFrame();
  const { fps } = useVideoConfig();
  const enter = spring({ frame, fps, config: { damping: 18, stiffness: 100 } });
  const zoom = interpolate(frame, [40, 130, 280, 340], [1.0, 1.22, 1.22, 1.0], {
    easing: Easing.inOut(Easing.cubic),
    extrapolateLeft: "clamp",
    extrapolateRight: "clamp",
  });
  const pillOpacity = interpolate(frame, [95, 125, 295, 330], [0, 1, 1, 0], {
    extrapolateLeft: "clamp",
    extrapolateRight: "clamp",
  });
  const fadeOut = interpolate(frame, [335, 360], [1, 0], { extrapolateLeft: "clamp", extrapolateRight: "clamp" });

  return (
    <AbsoluteFill style={{ alignItems: "center", opacity: fadeOut }}>
      <SceneHeader
        kicker="ANDROID 16 原生实况"
        title="进度条实时推进"
        subtitle="下课倒计时常驻顶栏，点一下直达课表"
      />
      <div style={{ marginTop: 56, position: "relative" }}>
        <PhoneFrame
          scale={1.04}
          translateY={(1 - enter) * 100}
          highlightTopCard={interpolate(frame, [50, 100, 280, 320], [0, 0.85, 0.85, 0], {
            extrapolateLeft: "clamp",
            extrapolateRight: "clamp",
          })}
        >
          <FootageOrMock kind="expand" zoom={zoom} zoomOrigin="50% 12%" />
        </PhoneFrame>

        {/* Floating callout pill */}
        <div
          style={{
            position: "absolute",
            bottom: 120,
            left: "50%",
            transform: "translateX(-50%)",
            padding: "16px 32px",
            borderRadius: 999,
            background: "rgba(6, 18, 17, 0.86)",
            border: "1.5px solid rgba(94, 234, 212, 0.45)",
            color: BRAND.textPrimary,
            fontFamily: FONT_STACK,
            fontSize: 28,
            fontWeight: 600,
            whiteSpace: "nowrap",
            boxShadow: "0 18px 44px rgba(0, 0, 0, 0.45)",
            opacity: pillOpacity,
          }}
        >
          ✓ 实时进度条 · 透明右侧倒计时
        </div>
      </div>
    </AbsoluteFill>
  );
};

const SettingsScene: React.FC = () => {
  const frame = useCurrentFrame();
  const { fps } = useVideoConfig();
  const enter = spring({ frame, fps, config: { damping: 18, stiffness: 105 } });
  const fadeOut = interpolate(frame, [215, 240], [1, 0], { extrapolateLeft: "clamp", extrapolateRight: "clamp" });

  return (
    <AbsoluteFill style={{ alignItems: "center", opacity: fadeOut }}>
      <SceneHeader
        kicker="自由可控"
        title="不打断听歌 · 抬手即看"
        subtitle="支持自定义课前 15 / 30 / 45 / 60 分钟提醒"
      />
      <div style={{ marginTop: 56 }}>
        <PhoneFrame scale={1.0} translateY={(1 - enter) * 140}>
          <FootageOrMock kind="settings" />
        </PhoneFrame>
      </div>
    </AbsoluteFill>
  );
};

const OutroScene: React.FC = () => {
  const frame = useCurrentFrame();
  const { fps } = useVideoConfig();
  const logoPop = spring({ frame, fps, config: { damping: 14, stiffness: 110 } });
  const textFade = interpolate(frame, [20, 50], [0, 1], { extrapolateLeft: "clamp", extrapolateRight: "clamp" });

  return (
    <AbsoluteFill
      style={{
        alignItems: "center",
        justifyContent: "center",
        fontFamily: FONT_STACK,
        paddingInline: 80,
        textAlign: "center",
      }}
    >
      {/* 药大拾间 Brand Mark */}
      <div
        style={{
          width: 176,
          height: 176,
          borderRadius: 44,
          background: `linear-gradient(145deg, ${BRAND.tealBright} 0%, ${BRAND.teal} 100%)`,
          display: "flex",
          alignItems: "center",
          justifyContent: "center",
          boxShadow: "0 28px 80px rgba(15, 143, 127, 0.52)",
          transform: `scale(${0.75 + 0.25 * logoPop})`,
        }}
      >
        <svg width="104" height="104" viewBox="0 0 60 60" fill="none">
          <rect x="8" y="13" width="38" height="6" rx="3" fill="#FFFFFF" />
          <rect x="8" y="25" width="22" height="6" rx="3" fill="#FFFFFF" />
          <rect x="8" y="37" width="14" height="6" rx="3" fill="#FFFFFF" />
          <path
            d="M28 38 L35 45 L51 28"
            stroke="#FFB020"
            strokeWidth="6.5"
            strokeLinecap="round"
            strokeLinejoin="round"
          />
        </svg>
      </div>

      <div
        style={{
          marginTop: 48,
          opacity: textFade,
          transform: `translateY(${(1 - textFade) * 24}px)`,
        }}
      >
        <div style={{ fontSize: 72, fontWeight: 800, color: BRAND.textPrimary }}>药大拾间 Android</div>
        <div style={{ marginTop: 20, fontSize: 38, fontWeight: 600, color: BRAND.tealMint }}>
          让每一节课，都在手边
        </div>
        <div
          style={{
            marginTop: 52,
            display: "inline-block",
            padding: "14px 30px",
            borderRadius: 999,
            background: "rgba(255, 255, 255, 0.08)",
            border: "1px solid rgba(255, 255, 255, 0.16)",
            color: BRAND.textMuted,
            fontSize: 24,
          }}
        >
          支持 Android 16 原生实况 · 旧版系统自动兼容
        </div>
      </div>
    </AbsoluteFill>
  );
};

export const CourseLivePromo: React.FC = () => {
  return (
    <AbsoluteFill>
      <AmbientBackground />

      {footageManifest.bgm && (
        <Audio
          src={staticFile(CLIP_TUNING.bgm.file)}
          volume={(f) =>
            interpolate(
              f,
              [0, 30, TOTAL_DURATION - 90, TOTAL_DURATION],
              [0, CLIP_TUNING.bgm.volume, CLIP_TUNING.bgm.volume, 0],
              { extrapolateLeft: "clamp", extrapolateRight: "clamp" },
            )
          }
        />
      )}

      <Sequence from={SCENES.hook.from} durationInFrames={SCENES.hook.duration}>
        <HookScene />
      </Sequence>
      <Sequence from={SCENES.preClass.from} durationInFrames={SCENES.preClass.duration}>
        <PreClassScene />
      </Sequence>
      <Sequence from={SCENES.inClass.from} durationInFrames={SCENES.inClass.duration}>
        <InClassScene />
      </Sequence>
      <Sequence from={SCENES.settings.from} durationInFrames={SCENES.settings.duration}>
        <SettingsScene />
      </Sequence>
      <Sequence from={SCENES.outro.from} durationInFrames={SCENES.outro.duration}>
        <OutroScene />
      </Sequence>
    </AbsoluteFill>
  );
};

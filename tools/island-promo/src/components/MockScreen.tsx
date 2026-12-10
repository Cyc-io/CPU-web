import React from "react";
import { useCurrentFrame, interpolate } from "remotion";
import { BRAND } from "../config";

type MockMode = "lockscreen" | "expand" | "settings";

/**
 * Clean fallback mockup rendered only when the corresponding real-device MP4
 * has not been placed into public/footage/ yet.
 */
export const MockScreen: React.FC<{ mode: MockMode }> = ({ mode }) => {
  const frame = useCurrentFrame();
  const progress = interpolate(frame, [0, 300], [0.22, 0.72], {
    extrapolateLeft: "clamp",
    extrapolateRight: "clamp",
  });
  const secondsLeft = Math.max(0, 28 - Math.floor(frame / 60));
  const timerText = `00:${String(secondsLeft).padStart(2, "0")}`;

  return (
    <div
      style={{
        width: "100%",
        height: "100%",
        background:
          mode === "settings"
            ? "#F5F7F7"
            : "radial-gradient(circle at 30% 25%, #164E63 0%, #0C2B3A 48%, #07131B 100%)",
        display: "flex",
        flexDirection: "column",
        padding: "56px 22px 32px",
        boxSizing: "border-box",
        fontFamily: '"PingFang SC", "MiSans", "Microsoft YaHei", sans-serif',
      }}
    >
      {/* Status bar */}
      <div
        style={{
          display: "flex",
          justifyContent: "space-between",
          alignItems: "center",
          color: mode === "settings" ? "#111827" : "#FFFFFF",
          fontSize: 18,
          fontWeight: 600,
          marginBottom: 22,
          paddingInline: 6,
        }}
      >
        <div style={{ display: "flex", alignItems: "center", gap: 8 }}>
          <span>07:50</span>
          {mode !== "settings" && (
            <span
              style={{
                background: BRAND.tealBright,
                color: "#fff",
                fontSize: 13,
                padding: "3px 10px",
                borderRadius: 999,
              }}
            >
              {mode === "lockscreen" ? "10分后" : timerText}
            </span>
          )}
        </div>
        <span style={{ opacity: 0.85, fontSize: 15 }}>5G · 92%</span>
      </div>

      {mode === "settings" ? (
        <div style={{ display: "flex", flexDirection: "column", gap: 16 }}>
          <div style={{ fontSize: 28, fontWeight: 700, color: "#0F172A" }}>课表设置</div>
          <div
            style={{
              background: "#FFFFFF",
              borderRadius: 22,
              padding: 20,
              boxShadow: "0 6px 20px rgba(15, 23, 42, 0.06)",
              display: "flex",
              flexDirection: "column",
              gap: 18,
            }}
          >
            <div style={{ display: "flex", justifyContent: "space-between", alignItems: "center" }}>
              <div>
                <div style={{ fontSize: 20, fontWeight: 700, color: "#0F172A" }}>开启上课实况</div>
                <div style={{ fontSize: 14, color: "#64748B", marginTop: 4 }}>
                  Android 16 原生实况通知 · 不打断听歌
                </div>
              </div>
              <div
                style={{
                  width: 56,
                  height: 32,
                  borderRadius: 999,
                  background: BRAND.teal,
                  padding: 4,
                  display: "flex",
                  justifyContent: "flex-end",
                }}
              >
                <div style={{ width: 24, height: 24, borderRadius: "50%", background: "#fff" }} />
              </div>
            </div>
            <div style={{ display: "flex", gap: 8 }}>
              {["15 分钟", "30 分钟", "45 分钟", "60 分钟"].map((item, idx) => (
                <div
                  key={item}
                  style={{
                    flex: 1,
                    textAlign: "center",
                    padding: "10px 0",
                    borderRadius: 12,
                    fontSize: 14,
                    fontWeight: 600,
                    background: idx === 0 ? BRAND.teal : "#EEF2F2",
                    color: idx === 0 ? "#fff" : "#475569",
                  }}
                >
                  {item}
                </div>
              ))}
            </div>
          </div>
        </div>
      ) : (
        <>
          {mode === "lockscreen" && (
            <div style={{ textAlign: "center", color: "#fff", marginTop: 32, marginBottom: 42 }}>
              <div style={{ fontSize: 18, opacity: 0.8 }}>12月10日 星期四</div>
              <div style={{ fontSize: 92, fontWeight: 700, letterSpacing: -2, lineHeight: 1.05 }}>
                07:50
              </div>
            </div>
          )}

          {/* Live Update Card Mock */}
          <div
            style={{
              background: "rgba(244, 253, 251, 0.94)",
              borderRadius: 28,
              padding: "20px 22px 18px",
              boxShadow: "0 18px 42px rgba(0, 0, 0, 0.32)",
            }}
          >
            <div style={{ display: "flex", alignItems: "center", gap: 14 }}>
              <div
                style={{
                  width: 52,
                  height: 52,
                  borderRadius: "50%",
                  background: mode === "lockscreen" ? BRAND.amber : BRAND.teal,
                  display: "flex",
                  alignItems: "center",
                  justifyContent: "center",
                  color: "#fff",
                  fontSize: 24,
                  fontWeight: 700,
                }}
              >
                {mode === "lockscreen" ? "⏳" : "📖"}
              </div>
              <div style={{ flex: 1 }}>
                <div style={{ fontSize: 22, fontWeight: 700, color: "#0F172A" }}>药理学</div>
                <div style={{ fontSize: 15, color: "#475569", marginTop: 3 }}>
                  {mode === "lockscreen" ? "A101 · 08:00 上课" : "A101 · 08:00–09:40"}
                </div>
              </div>
              <div style={{ textAlign: "right" }}>
                <div style={{ fontSize: 13, fontWeight: 600, color: BRAND.teal }}>
                  {mode === "lockscreen" ? "距上课" : "距下课"}
                </div>
                <div
                  style={{
                    fontSize: 26,
                    fontWeight: 800,
                    color: BRAND.tealBright,
                    fontVariantNumeric: "tabular-nums",
                  }}
                >
                  {mode === "lockscreen" ? "10分" : timerText}
                </div>
              </div>
            </div>

            {/* Progress bar */}
            <div
              style={{
                marginTop: 18,
                height: 7,
                borderRadius: 999,
                background: "rgba(15, 143, 127, 0.2)",
                position: "relative",
              }}
            >
              <div
                style={{
                  width: `${progress * 100}%`,
                  height: "100%",
                  borderRadius: 999,
                  background: BRAND.tealBright,
                }}
              />
              <div
                style={{
                  position: "absolute",
                  left: `${progress * 100}%`,
                  top: "50%",
                  transform: "translate(-50%, -50%)",
                  width: 18,
                  height: 18,
                  borderRadius: "50%",
                  background: "#fff",
                  border: `4px solid ${BRAND.tealBright}`,
                }}
              />
            </div>
          </div>
        </>
      )}

      {/* Subtle hint badge so user knows mock is active */}
      <div
        style={{
          marginTop: "auto",
          alignSelf: "center",
          padding: "6px 14px",
          borderRadius: 999,
          background: "rgba(15, 23, 42, 0.55)",
          color: "rgba(255,255,255,0.75)",
          fontSize: 12,
        }}
      >
        预览占位画面 · 放入 public/footage/ 后自动替换真机实测
      </div>
    </div>
  );
};

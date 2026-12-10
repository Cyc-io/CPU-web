import React from "react";

interface PhoneFrameProps {
  children: React.ReactNode;
  scale?: number;
  translateY?: number;
  rotateX?: number;
  highlightTopCard?: number; // 0..1 glow intensity around top Live Update area
}

export const PhoneFrame: React.FC<PhoneFrameProps> = ({
  children,
  scale = 1,
  translateY = 0,
  rotateX = 0,
  highlightTopCard = 0,
}) => {
  const frameWidth = 540;
  const frameHeight = 1170;

  return (
    <div
      style={{
        width: frameWidth,
        height: frameHeight,
        borderRadius: 68,
        padding: 14,
        background: "linear-gradient(145deg, #2B3938 0%, #101918 55%, #1E2D2C 100%)",
        boxShadow:
          "0 44px 110px rgba(0, 0, 0, 0.65), 0 0 0 1.5px rgba(94, 234, 212, 0.22), inset 0 1px 2px rgba(255,255,255,0.22)",
        transform: `translateY(${translateY}px) perspective(1400px) rotateX(${rotateX}deg) scale(${scale})`,
        transformOrigin: "center top",
        position: "relative",
      }}
    >
      {/* Screen viewport */}
      <div
        style={{
          width: "100%",
          height: "100%",
          borderRadius: 56,
          overflow: "hidden",
          backgroundColor: "#0A1413",
          position: "relative",
        }}
      >
        {children}

        {/* Punch-hole camera */}
        <div
          style={{
            position: "absolute",
            top: 16,
            left: "50%",
            transform: "translateX(-50%)",
            width: 24,
            height: 24,
            borderRadius: "50%",
            backgroundColor: "#040808",
            boxShadow: "inset 0 0 4px rgba(255,255,255,0.18)",
            zIndex: 20,
          }}
        />

        {/* Subtle highlight glow around the top Live Update card */}
        {highlightTopCard > 0.01 && (
          <div
            style={{
              position: "absolute",
              top: 52,
              left: 18,
              right: 18,
              height: 170,
              borderRadius: 28,
              border: `2.5px solid rgba(94, 234, 212, ${0.85 * highlightTopCard})`,
              boxShadow: `0 0 36px rgba(20, 184, 166, ${0.55 * highlightTopCard})`,
              pointerEvents: "none",
              zIndex: 15,
            }}
          />
        )}
      </div>
    </div>
  );
};

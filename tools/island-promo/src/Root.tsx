import React from "react";
import { Composition } from "remotion";
import { CourseLivePromo } from "./CourseLivePromo";
import { FPS, HEIGHT, TOTAL_DURATION, WIDTH } from "./config";

export const RemotionRoot: React.FC = () => {
  return (
    <Composition
      id="CourseLivePromo"
      component={CourseLivePromo}
      durationInFrames={TOTAL_DURATION}
      fps={FPS}
      width={WIDTH}
      height={HEIGHT}
    />
  );
};

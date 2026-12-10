import { existsSync, mkdirSync, writeFileSync } from "node:fs";
import { dirname, resolve } from "node:path";
import { fileURLToPath } from "node:url";

const root = resolve(dirname(fileURLToPath(import.meta.url)), "..");
const footageDir = resolve(root, "public", "footage");
const manifestPath = resolve(root, "src", "footageManifest.json");

mkdirSync(footageDir, { recursive: true });

const check = (name) => existsSync(resolve(footageDir, name));

const manifest = {
  lockscreen: check("01_lockscreen.mp4"),
  expand: check("02_island_expand.mp4"),
  settings: check("03_settings.mp4"),
  bgm: check("bgm.mp3"),
};

writeFileSync(manifestPath, `${JSON.stringify(manifest, null, 2)}\n`, "utf8");

console.log("[island-promo] Footage scan complete:", manifest);
if (!manifest.lockscreen && !manifest.expand && !manifest.settings) {
  console.log(
    "[island-promo] Tip: drop 01_lockscreen.mp4, 02_island_expand.mp4, 03_settings.mp4 into public/footage/ to replace mock previews.",
  );
}

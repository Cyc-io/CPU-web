# 药大拾间 Android「上课实况」宣传视频（Remotion）

9:16 竖屏（1080×1920，60fps，22 秒），自带手机样机边框、顶部实况卡片局部放大高亮与品牌落版。

## 1. 放入真机实测录屏

将小米手机录制的 3 段竖屏视频放入 `public/footage/`：

* `01_lockscreen.mp4`：锁屏亮屏展示课前/上课实况卡片（约 5–8 秒）
* `02_island_expand.mp4`：桌面顶栏胶囊 → 点击展开实况进度条与右侧倒计时 → 点击跳回课表（约 6–10 秒）
* `03_settings.mp4`：课表设置里开关「上课实况」及切换提前分钟数（约 5 秒）
* `bgm.mp3`（可选）：轻快背景音乐，首尾自动淡入淡出

> 没放素材时也能直接预览，会自动显示模拟占位画面；放入对应 `.mp4` 后运行命令会自动切换为真机实测画面。

## 2. 本地预览与微调（Windows PowerShell）

```powershell
cd tools/island-promo
npm install
npm run studio
```

在浏览器打开 Remotion Studio 即可逐帧拖动预览。如需微调某段录屏的起始秒数或倍速，直接改 `src/config.ts` 里的 `CLIP_TUNING`。

## 3. 一键渲染导出 MP4

```powershell
npm run render
```

成品输出在 `tools/island-promo/out/course-live-promo.mp4`（想要更快导出 30fps 版本可跑 `npm run render:fast`）。

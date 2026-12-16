# Avatar animation materials (2026-12-14)

Atom-ready materials per TODO.md avatar animation spec. All videos: 240x240, H.264 baseline, yuv420p, no audio, CRF28. Pure black background (UI background #101418 mismatch: black panel / rounded mask recommended at integration).

Note: idle / disconnected were originally flipbook, changed to low-fps video per user (2026-12-14).

| State | File | Format | Source |
|---|---|---|---|
| 待機 idle | video/idle.mp4 (74,947 B, 10s, 6fps) | low-fps video | v4: 4 reference images, strong eye spec; standing, tail swaying |
| 録音 recording | video/recording.mp4 (139,010 B, 10s, 12fps) | video | v4: 4 reference images, strong eye spec; listening (headphones/laptop appeared) |
| 考え中 thinking | video/thinking.mp4 (39,256 B, 5s, 12fps) | video | Current state animation working, dark version (black background), converted 480->240 (2026-12-14, 0.14.3) |
| 読み上げ speaking | video/speaking.mp4 (89,355 B, 5.5s, 12fps) | video | v4: 4 reference images, strong eye spec; talking section only (1-6.5s trimmed) |
| 未接続 disconnected | video/disconnected.mp4 (86,200 B, 8.5s, 6fps) | low-fps video | v5: 4 reference images, strong eye spec; curled-up sleeping, lighter fur, black background throughout (intro trimmed) |
| 画面復帰 waking | video/waking.mp4 (69,552 B, 8s, 12fps) | video | Reused goma album vid-dark-waking.mp4 |
| 接続中 connecting | video/connecting.mp4 (85,515 B, 8s, 12fps) | video | Reused goma album vid-dark-making.mp4 |
| ペアリング待ち pairing | video/pairing.mp4 (84,123 B, 10s, 12fps) | video | v4: 4 reference images, strong eye spec; loaf pose |
| タッチ反応 touch | video/touch.mp4 (39,958 B, 4s, 12fps) | video | Generated: 4 reference images, strong eye spec; petted/happy, eyes narrowed (2026-12-14, 0.14.3) |
| 逆さ upside-down | video/upside-down.mp4 (75,027 B, 4s, 12fps) | video | Regenerated 2026-12-16 (record 79): 4 reference images, strong eye spec; upright idle -> flips upside down in image -> falls toward top of image (gravity) -> gets up to idle. Trimmed 0.8-7.2s at 1.6x |
| スクリーンセーバー screensaver | video/screensaver.png (42,138 B, 240x240) | still | goma_base on black |

Total video/ ≈ 748 KB.

src/ holds generation inputs (black-background stills, face crop) and raw generated videos (960x960, 10s, with audio track stripped in conversion).
v2 (2026-12-14): the 5 generated videos were regenerated after user feedback that v1 looked too realistic/striped. v2 prompts emphasized flat 2D anime style, cel shading, soft colors, minimal markings, no fur texture/stripes; frame check confirms much flatter, faint markings, anime eyes (fur reads slightly paler/cream vs stills). v1 files kept in src/v1/.

v3 (2026-12-14): user said v2 changed the character too much, so the 5 generated videos were regenerated strictly from the canonical image goma_base.png (full body on black; face crop of goma_base.png for recording/speaking) with minimal-motion, no-style-drift prompts. Frame check: character design/colors/proportions match the canonical image (markings slightly stronger than the still). disconnected/pairing intros trimmed to the settled pose. v2 files kept in src/v2/, v3 inputs in src/v3-input/, raw v3 videos in src/media-generation-goma-*-v3*.mp4.

v4 (2026-12-14): user noted the eyes felt different in v3. Regenerated the 5 generated videos with FOUR reference images on every generation (goma_base canonical, goma_idle, goma_working, goma_stamp_ohayo) and a strong eye specification (small almond eyes, dark navy-black irises, thin eyeliner, one small upper highlight; no enlarging/rounding/brightening/sparkles). Frame check: idle/disconnected/pairing eyes stay small and almond-shaped, close to the references. recording/speaking eyes still read somewhat larger and bluer than the references, and props appeared (recording: headphones + laptop throughout; speaking: headphones/laptop at start and a raised paw later, so only the clean 1-6.5s talking section is used). v3 files kept in src/v3/, raw v4 videos in src/media-generation-goma-*-v4*.mp4.

v5 (2026-12-14): disconnected only regenerated after user feedback (fur too dark, background transitioned white to black). Same 4-reference + strong-eye method, explicit light fur and pure black background from first frame; frame check confirms black throughout and lighter fur. Standing intro trimmed (1.5s-). v4 disconnected kept in src/v4/.

v6 (2026-12-14, 0.14.3): thinking replaced with the current avatar state animation `working` (dark version, pure black background matching the UI; grey desk band at bottom is part of the clip), 480x480/24fps/5s converted to 240x240/12fps. Old thinking kept in src/v6/. touch reaction generated (1 video) with the v4 4-reference + strong-eye method: petted/happy, eyes narrowed shut, tail swaying, black background, no props/hands; trimmed to first 4s. Raw generation in src/media-generation-goma-touch-v1-*.mp4.

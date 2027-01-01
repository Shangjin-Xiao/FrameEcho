<div align="center">

<img src="assets/banner.svg" alt="FrameEcho Banner" width="100%" />

<a id="frameecho"></a>

# FrameEcho (帧迹)

**定格你所爱的每一帧 · Freeze Every Frame You Love**<br/>
免费开源的 Android 视频抽帧应用 · Open-Source Video Frame Capture for Android

从任意视频中精确提取画面，支持 10-bit HDR 色调映射、动态照片导出与完整 EXIF 元数据保留。所有处理均在手机本地离线完成，无广告、不上传文件。

Extract exact frames from any video on Android with GPU HDR tone mapping, Motion Photo export, and full EXIF preservation. Everything runs 100% offline on your device with no ads and no uploads.

[![License: MIT](https://img.shields.io/badge/License-MIT-blue.svg)](LICENSE)
[![Min SDK](https://img.shields.io/badge/Min%20SDK-26%20(Android%208.0)-green.svg)](https://developer.android.com/about/versions/oreo)
[![Target SDK](https://img.shields.io/badge/Target%20SDK-36-brightgreen.svg)](https://developer.android.com/about/versions/16)
[![Kotlin](https://img.shields.io/badge/Kotlin-2.1.10-purple.svg)](https://kotlinlang.org/)
[![Build](https://img.shields.io/github/actions/workflow/status/Shangjin-Xiao/FrameEcho/ci.yml?label=CI)](https://github.com/Shangjin-Xiao/FrameEcho/actions)

<p align="center">
  <a href="https://play.google.com/store/apps/details?id=com.shangjin.frameecho">
    <img src="https://play.google.com/intl/en_us/badges/static/images/badges/en_badge_web_generic.png" height="68" alt="Get it on Google Play" />
  </a>
</p>

<p align="center">
  <sub>推荐通过 <a href="https://play.google.com/store/apps/details?id=com.shangjin.frameecho">Google Play</a> 安装（自动更新、无后台网络权限），或前往 <a href="https://github.com/Shangjin-Xiao/FrameEcho/releases/latest">GitHub Releases</a> 下载开源签名 APK。</sub><br/>
  <sub>Recommended via <a href="https://play.google.com/store/apps/details?id=com.shangjin.frameecho">Google Play</a> (auto-updates, no background network permission), or download the signed open-source APK from <a href="https://github.com/Shangjin-Xiao/FrameEcho/releases/latest">GitHub Releases</a>.</sub>
</p>

[English ↓](#-frameecho-1)　·　[官网 / Website](https://frameecho.shangjinyun.cn)　·　[Google Play](https://play.google.com/store/apps/details?id=com.shangjin.frameecho)　·　[Releases](https://github.com/Shangjin-Xiao/FrameEcho/releases)　·　[隐私政策 / Privacy](https://frameecho.shangjinyun.cn/privacy.html)

</div>

---

## 功能特性

- **帧级精准定位**：使用 `MediaMetadataRetriever.OPTION_CLOSEST` 直接从视频流按原分辨率解码目标帧，不回退到关键帧。
- **高清静态图与动态照片**：默认按原始分辨率（支持 4K）与 100% 画质导出高兼容 JPEG；一键保存符合 [Google MicroVideo 规范](https://developer.android.com/media/camera/motion-photo-specification) 的动态照片，可自定义前后片段时长与静音开关。
- **相机音频兼容转码**：导出动态照片时，遇到相机录制的 LPCM 等非标音轨会自动转码为 AAC，避免导出后无声。
- **HDR 与杜比视界色调映射**：识别 HDR10、HDR10+、HLG 与杜比视界视频，优先通过 GPU OpenGL 管线映射为自然 sRGB 静态图，并在动态照片中保留源 HDR 色彩元数据。
- **完整 EXIF 元数据保留**：自动读取源视频拍摄日期、GPS 经纬度、设备型号、焦距与旋转信息，写入导出照片，自然融入系统相册时间线。
- **相册直达与一键分享**：支持从系统相册或文件管理通过「分享」「打开方式」直接送入视频；导出后在帧信息卡片即可预览缩略图并一键分享。
- **自定义命名与保存目录**：支持预设或手动自定义文件名（带长度校验），通过 `MediaStore` 与 SAF 保存到 Pictures、DCIM、Movies 或任意自定义文件夹。
- **轻量流畅与低内存占用**：时间线缩略图从当前播放位置向两侧按需加载，配合显式 `recycle()` 与 `Dispatchers.IO` 避免 4K 视频 OOM。
- **纯本地离线与 Material 3**：零广告、无追踪、不上传任何视频；支持 Android 12+ 动态取色，提供简体中文、英文、西班牙语与日语界面。

## 界面预览

<table>
  <tr>
    <td align="center"><img src="assets/screenshot_empty.jpg" width="240" alt="尚未选择视频" /></td>
    <td align="center"><img src="assets/screenshot_player.jpg" width="240" alt="视频抽帧界面" /></td>
    <td align="center"><img src="assets/screenshot_export.jpg" width="240" alt="导出设置界面" /></td>
  </tr>
  <tr>
    <td align="center"><strong>首页状态</strong><br/>选择本地视频，或从相册直接分享进入。</td>
    <td align="center"><strong>抽帧预览</strong><br/>时间线缩略图与播放器联动，支持逐帧步进与精确微调。</td>
    <td align="center"><strong>导出设置</strong><br/>画质、动态照片、元数据、文件名与导出目录选项集中在底部面板。</td>
  </tr>
</table>

## 🏗️ 架构

```
FrameEcho/
├── app/                          # 应用模块（MVVM + Compose）
│   └── ui/
│       ├── player/               # 视频播放器 & 抽帧界面
│       │   ├── PlayerScreen.kt   # M3 Compose 界面
│       │   └── PlayerViewModel.kt# 状态管理 + 缩略图缓存
│       ├── about/                # 关于页面
│       ├── export/               # 导出设置底部弹窗
│       ├── components/           # ThumbnailTimeline（LazyRow）
│       └── theme/                # M3 主题（动态取色）
├── core/
│   ├── model/                    # 数据模型（ExportConfig、ColorSpaceInfo 等）
│   ├── media/                    # 媒体处理引擎
│   │   ├── extraction/           # FrameExtractor
│   │   ├── colorspace/           # HDR 检测 & 色调映射
│   │   ├── metadata/             # MetadataExtractor + MetadataWriter（EXIF）
│   │   └── export/               # FrameExporter（静态 + MicroVideo 动态照片）
│   └── common/                   # 共享工具（FileUtils）
├── .github/workflows/            # CI — 构建 APK & 运行测试
└── gradle/libs.versions.toml     # 版本目录
```

### 技术栈

| 层级 | 技术 |
|------|------|
| 语言 | **Kotlin 2.1.10** |
| UI | **Jetpack Compose** + Material 3（动态取色） |
| 视频播放 | **Media3 / ExoPlayer** |
| 帧提取 | `MediaMetadataRetriever`（`OPTION_CLOSEST`） |
| 缩略图时间线 | `getScaledFrameAtTime` + `LazyRow` |
| 色彩空间检测 | `MediaExtractor` → `MediaFormat` color-transfer / color-standard |
| 色调映射 | `HdrToneMapper`（HDR 源自动映射为 sRGB） |
| 元数据 | `ExifInterface`（AndroidX）+ `MediaMetadataRetriever` |
| 动态照片 | `MediaMuxer` 剪辑提取 + XMP 注入（Google MicroVideo 规范） |
| 导出 | `MediaStore`（Scoped Storage），`Bitmap.compress`，可选择自定义目录（SAF） |
| 内存安全 | 显式 `recycle()`，缩略图缓存，`Dispatchers.IO` |
| 构建 | Gradle Kotlin DSL，版本目录 |
| CI | GitHub Actions |
| 最低 SDK | **26**（Android 8.0） |
| 目标 SDK | **36** |

## 🚀 构建

```bash
# 调试包
./gradlew assembleDebug

# 单元测试
./gradlew test

# 发布包
./gradlew assembleRelease
```

## 🔐 安装包校验与构建溯源

从 [GitHub Releases](https://github.com/Shangjin-Xiao/FrameEcho/releases) 下载 `app-github-release.apk` 后，建议同时下载同版本的 `app-github-release.apk.sha256` 校验文件，并通过以下方式核验文件完整性与官方构建来源：

```bash
# 1. 离线校验 SHA-256 哈希（需将两个文件放在同一目录）
sha256sum -c app-github-release.apk.sha256

# 2. 使用 GitHub CLI 验证 SLSA 构建溯源证明（需要安装 gh）
gh attestation verify app-github-release.apk --repo Shangjin-Xiao/FrameEcho
```

也可以在仓库的 [Attestations 页面](https://github.com/Shangjin-Xiao/FrameEcho/attestations) 查看各版本的加密构建溯源记录。

## 📄 许可证

本项目基于 [MIT License](LICENSE) 开源。

---

<div align="center">

<a id="english"></a>
<a id="-frameecho-1"></a>

## FrameEcho

**Freeze Every Frame You Love**

Open-source video frame capture for Android

Extract exact frames from any video with GPU HDR tone mapping, Motion Photo export, and full EXIF preservation. Quick toggles and a bottom sheet let you adjust quality, export folder, filename, metadata, Motion Photo duration, and audio muting.

<p align="center">
  <a href="https://play.google.com/store/apps/details?id=com.shangjin.frameecho">
    <img src="https://play.google.com/intl/en_us/badges/static/images/badges/en_badge_web_generic.png" height="64" alt="Get it on Google Play" />
  </a>
</p>

[中文 ↑](#frameecho)　·　[Website](https://frameecho.shangjinyun.cn/en.html)　·　[Google Play](https://play.google.com/store/apps/details?id=com.shangjin.frameecho)　·　[Releases](https://github.com/Shangjin-Xiao/FrameEcho/releases)　·　[Privacy Policy](https://frameecho.shangjinyun.cn/privacy-en.html)

</div>

## Features

- **Frame-accurate decoding**: Uses `MediaMetadataRetriever.OPTION_CLOSEST` to decode the exact target frame at native resolution (up to 4K) without snapping to keyframes.
- **Static JPEG and Motion Photos**: Exports 100% quality JPEG by default, or packages clips into standard [Google MicroVideo](https://developer.android.com/media/camera/motion-photo-specification) Motion Photos with configurable clip duration and optional audio mute.
- **Camera audio transcoding**: Automatically transcodes LPCM and non-standard camera audio tracks to AAC during Motion Photo export.
- **HDR and Dolby Vision tone mapping**: Detects HDR10, HDR10+, HLG, and Dolby Vision, tone-maps stills via GPU OpenGL to natural sRGB, and preserves HDR metadata in Motion Photo clips.
- **Full EXIF preservation**: Reads capture date, GPS coordinates, device model, and orientation from the source video and writes them to the exported photo.
- **Open from gallery and quick share**: Accepts videos directly via Android Share and Open With, and previews exported thumbnails in the frame info card for one-tap sharing.
- **Custom naming and storage**: Presets or custom filenames with length validation, saving to Pictures, DCIM, Movies, or any SAF-picked folder via Scoped Storage.
- **Memory-safe 4K handling**: Loads timeline thumbnails outward from the current playhead with explicit `recycle()` calls and `Dispatchers.IO` workers.
- **100% offline, Material 3, multilingual**: No ads, no tracking, and zero uploads. Supports Material You dynamic color (Android 12+) in English, Simplified Chinese, Spanish, and Japanese.

## Screens

<table>
  <tr>
    <td align="center"><img src="assets/screenshot_empty_en.jpg" width="240" alt="No Video Selected" /></td>
    <td align="center"><img src="assets/screenshot_player_en.jpg" width="240" alt="Video Player Screen" /></td>
    <td align="center"><img src="assets/screenshot_export_en.jpg" width="240" alt="Export Settings" /></td>
  </tr>
  <tr>
    <td align="center"><strong>Start clean</strong><br/>Pick a video or share one straight from your gallery.</td>
    <td align="center"><strong>Capture view</strong><br/>Synced timeline thumbnails with frame stepping and fine scrubbing.</td>
    <td align="center"><strong>Export sheet</strong><br/>Quality, folder, filename, metadata, and Motion Photo controls in one place.</td>
  </tr>
</table>

## 🏗️ Architecture

### Tech Stack

| Layer | Technology |
|-------|-----------|
| Language | **Kotlin 2.1.10** |
| UI | **Jetpack Compose** + Material 3 (Dynamic Color) |
| Video Playback | **Media3 / ExoPlayer** |
| Frame Extraction | `MediaMetadataRetriever` (`OPTION_CLOSEST` always) |
| Thumbnail Timeline | `getScaledFrameAtTime` + `LazyRow` |
| Color Space | `MediaExtractor` → `MediaFormat` color-transfer / color-standard |
| Tone Mapping | `HdrToneMapper` (HDR sources are tone-mapped to sRGB) |
| Metadata | `ExifInterface` (AndroidX) + `MediaMetadataRetriever` |
| Motion Photo | `MediaMuxer` clip extraction + XMP injection (Google MicroVideo spec) |
| Export | `MediaStore` (scoped storage), `Bitmap.compress`, optional custom folder (SAF) |
| Memory Safety | explicit `recycle()`, thumbnail caching, `Dispatchers.IO` |
| Build | Gradle Kotlin DSL, Version Catalog |
| CI | GitHub Actions |
| Min SDK | **26** (Android 8.0) |
| Target SDK | **36** |

## 🚀 Build

```bash
./gradlew assembleDebug    # Debug APK
./gradlew test             # Unit tests
./gradlew assembleRelease  # Release APK
```

## 🔐 Checksum & Build Provenance Verification

When downloading `app-github-release.apk` from [GitHub Releases](https://github.com/Shangjin-Xiao/FrameEcho/releases), also download the accompanying `app-github-release.apk.sha256` file from the same release to verify file integrity and official build provenance:

```bash
# 1. Offline SHA-256 checksum verification (keep both files in the same directory)
sha256sum -c app-github-release.apk.sha256

# 2. Verify SLSA build provenance with GitHub CLI (requires gh)
gh attestation verify app-github-release.apk --repo Shangjin-Xiao/FrameEcho
```

Signed build provenance records can also be inspected on the repository [Attestations page](https://github.com/Shangjin-Xiao/FrameEcho/attestations).

## 📄 License

MIT License.

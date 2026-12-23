<div align="center">

# Seiun – Japanese Immersion

![Platform](https://img.shields.io/badge/platform-Android-lightgrey)
![License](https://img.shields.io/badge/license-GPLv3-blue)
[![Download](https://img.shields.io/github/downloads/MKLOL/Hoshi-Reader-Android/total?label=download)](https://github.com/MKLOL/Hoshi-Reader-Android/releases)
[![Latest download](https://img.shields.io/github/downloads/MKLOL/Hoshi-Reader-Android/latest/total?label=latest%20download)](https://github.com/MKLOL/Hoshi-Reader-Android/releases/latest)

[English](README.md) | **简体中文**

Seiun（星雲）是一款面向 Android 日语沉浸学习的 EPUB 与 mokuro 漫画阅读器 App，支持 Yomitan 辞典查词、Anki 制卡、有声书跟读、漫画翻译、同步，以及墨水屏专用的模式选项。

本项目派生自 [HuangAntimony 的 Hoshi Reader Android](https://github.com/HuangAntimony/Hoshi-Reader-Android)，其上游是 [Manhhao 的 Hoshi Reader](https://github.com/Manhhao/Hoshi-Reader)。

<table>
  <tr>
    <td><img src="docs/images/readme/bookshelf.jpg" alt="书架" width="100%"></td>
    <td><img src="docs/images/readme/reader-lookup-popup.jpg" alt="阅读器查词弹窗" width="100%"></td>
    <td><img src="docs/images/readme/reader-dark-theme.jpg" alt="深色阅读器" width="100%"></td>
    <td><img src="docs/images/readme/reader-eink-mode.jpg" alt="墨水屏阅读器" width="100%"></td>
  </tr>
  <tr>
    <td><img src="docs/images/readme/sasayaki-audiobook.jpg" alt="Sasayaki 有声书" width="100%"></td>
    <td><img src="docs/images/readme/reader-statistics.jpg" alt="阅读统计" width="100%"></td>
    <td><img src="docs/images/readme/reader-highlights.jpg" alt="阅读器高亮" width="100%"></td>
    <td><img src="docs/images/readme/dictionary-recursive-lookup.jpg" alt="辞典递归查词" width="100%"></td>
  </tr>
  <tr>
    <td><img src="docs/images/readme/reader-appearance-settings.jpg" alt="阅读器外观设置" width="100%"></td>
    <td><img src="docs/images/readme/dictionary-management.jpg" alt="辞典管理" width="100%"></td>
    <td><img src="docs/images/readme/anki-card-settings.jpg" alt="Anki 制卡设置" width="100%"></td>
    <td><img src="docs/images/readme/sync-settings.jpg" alt="同步设置" width="100%"></td>
  </tr>
</table>

</div>

## 功能

### 书架

- 导入单本或多本 EPUB，并在书架查看阅读进度。
- 导入 mokuro `.zip` / `.cbz` 文件或输出文件夹，在漫画页面上显示可选择的 OCR 文本。
- 使用自定义书架整理书籍。

### 阅读

- 以竖排或横排阅读日文书籍，并在分页和连续滚动之间切换。
- 自定义主题、字体、间距。
- 支持专注模式、音量键翻页和墨水屏显示选项。

### 查词

- 导入和管理 Yomitan 辞典，支持一键更新。
- 在阅读器中点击文本查词，在辞典页搜索，或从其他 Android App 选中文本查词。
- 点击释义中的生词进行递归查询。
- 注入自定义 CSS 样式。
- 使用在线或本地单词音频。

### 标注与统计

- 阅读时添加五色高亮标注，并随时进行跳转。
- 阅读数据统计，包括阅读的字符数、时长、阅读速度，可在阅读时实时显示。

### Anki 制卡

- 通过 AnkiDroid 或 AnkiConnect 制卡。
- 使用 [Lapis](https://github.com/donkuri/lapis) 兼容字段、支持重复检查。

### 有声书跟读

- 将有声书字幕文件匹配到书籍以高亮当前句子。
- 跟随高亮自动翻页。
- 控制播放速度、跳转动作和 Android 系统媒体控制。

### 数据同步与迁移

- 通过 Google Drive 同步阅读进度和统计数据，兼容 ッツ Reader。
- 通过书籍同步（可选的自托管 HTTP 服务）同步书籍、阅读进度、书架和阅读器数据。
- 使用 `.hoshi` 归档备份或恢复书籍和辞典，兼容 Hoshi Reader iOS。

## 下载 Seiun APK

请从 [GitHub Releases](https://github.com/MKLOL/Hoshi-Reader-Android/releases/latest) 下载最新的 Seiun APK。

- `Hoshi-Manga-vX.Y.Z.apk` 包含视频播放器。如果不确定，请选择这个。
- `Hoshi-Manga-vX.Y.Z-no-video.apk` 更小，不含视频播放器，适合墨水屏设备。

之后可在 **设置 → 关于** 中切换，书籍和设置都会保留。

Seiun 需要 Android 9 或更高版本。

## 使用指南

App 交互指南可以参考这篇 Hoshi Reader iOS 使用文档：[Hoshi Reader 使用文档](https://my.feishu.cn/wiki/SXzUw9F6AiPw99kdzwac5Cv8n0f)。

日语学习方法可以参考这篇基于二语习得理论的指南：[基于二语习得理论的日语学习指南](https://my.feishu.cn/wiki/YeOSwsG7giLuQxkcDFscUXVZn2f)。

## 开发状态

已完成与 iOS 版的功能对齐，当前的开发重点是打磨 UI 与用户交互。

已发布的用户可见变化见 [docs/CHANGELOG.md](docs/CHANGELOG.md)。

## 功能请求

通用功能请求请优先提交到 iOS 仓库。

若为 Android 特有功能，或因 iOS 系统限制无法实现的功能（例如墨水屏主题、音量键翻页等），请在本仓库提交 Issue。

## 隐私与数据

Seiun 会把导入的书籍、辞典、字体、有声书数据、阅读进度、高亮、统计和设置保存在 App 本地存储中。

Google Drive 同步使用由用户配置的 Google Cloud OAuth 设备代码流程。Anki 制卡会与 AnkiDroid 或已配置的 AnkiConnect 地址通信。更新检查会读取 GitHub Release 元数据。

匿名使用统计默认开启，可在 **设置 → 高级 → 共享匿名使用统计** 中关闭。App 每天最多一次向 `https://dragos.games/api/book_sync/v1/stats` 发送随机安装 ID、App 与 Android 版本、设备型号、屏幕尺寸、语言、书籍 / 漫画 / 辞典数量，以及少量设置（同步是否开启、阅读排版）；不会发送到你的同步服务器，也不带同步令牌，不包含名称、书名或账号信息。安装或更新后的首次报告会等待一天；关闭后会删除安装 ID，该 ID 不会被备份。

## 鸣谢

Seiun 基于以下生态：

- [Hoshi Reader iOS](https://github.com/Manhhao/Hoshi-Reader)：参考实现。
- [hoshidicts](https://github.com/Manhhao/hoshidicts) 及 [hoshidicts-kotlin-bridge](https://github.com/Manhhao/hoshidicts-kotlin-bridge)：Yomitan 辞典支持。
- [Yomitan](https://github.com/yomidevs/yomitan)：辞典格式和查词体验参考。
- [AnkiDroid](https://github.com/ankidroid/Anki-Android)：Android 制卡集成。
- [Ankiconnect Android](https://github.com/KamWithK/AnkiconnectAndroid)：本地音频行为和 AnkiDroid 重复范围 / checksum 查询参考。
- [ッツ Ebook Reader](https://github.com/ttu-ttu/ebook-reader)：阅读器、统计和同步兼容性参考。

## 许可证

本项目基于 GNU General Public License v3.0 发布。详情见 [LICENSE](LICENSE)。

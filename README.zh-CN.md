<div align="center">

# Seiun – Japanese Immersion

![Platform](https://img.shields.io/badge/platform-Android-lightgrey)
![License](https://img.shields.io/badge/license-GPLv3-blue)
[![Download](https://img.shields.io/github/downloads/MKLOL/Hoshi-Reader-Android/total?label=download)](https://github.com/MKLOL/Hoshi-Reader-Android/releases)
[![Latest download](https://img.shields.io/github/downloads/MKLOL/Hoshi-Reader-Android/latest/total?label=latest%20download)](https://github.com/MKLOL/Hoshi-Reader-Android/releases/latest)

[English](README.md) | **简体中文**

</div>

Seiun（星雲，日语“星云”）是一款 Android 日语沉浸学习应用。你可以看漫画、读书、看带日语字幕的视频、听播客、读简单日语新闻，还可以浏览日语网页。遇到不认识的词，点一下就能查看释义，并保存到 Anki。

本应用免费且开源。下载好辞典后，查词无需联网。

<p align="center">
  <img src="Pictures/readme/library.jpg" alt="包含漫画和书籍的书库" width="165">
  <img src="Pictures/readme/manga-lookup.jpg" alt="在漫画气泡中查词" width="165">
  <img src="Pictures/readme/book-vertical.jpg" alt="竖排书籍与辞典卡片" width="165">
  <img src="Pictures/readme/web-lookup.jpg" alt="在网页中查词" width="165">
</p>

**[下载最新版本](https://seiun.moe/android)** ·
[该下载哪个文件？](#下载与安装) · [开始使用](#开始使用) · [更新日志](docs/CHANGELOG.md)

## 功能

### 看漫画

- 点击对话气泡，显示清晰的文字；再点击其中的词即可查词。Seiun 可以为文字自动加上假名注音。
- 翻译整个气泡，并查看词汇和语法讲解。也可以框选页面的任意部分，翻译气泡以外的文字。
- 从右向左翻页，支持双指缩放、放大小字和跳转到指定页。

Seiun 读取由 [mokuro](https://github.com/kha-white/mokuro) 处理过的漫画。mokuro 会识别每一页上的文字，导入它生成的 `.zip`、`.cbz` 或文件夹即可。没有 mokuro 文本的普通扫描图无法导入。

### 看视频

- 打开自己的视频（MP4、MKV、WebM 等）和日语字幕文件（SRT、ASS、SSA 或 WebVTT），字幕上方会显示假名注音。
- 点击字幕中的词查词。查看辞典卡片时，视频会暂停。
- 可以添加翻译好的 SRT 字幕。译文平时不显示，需要时点击 **查看译文**，即可看到当前这句的翻译和讲解。
- 搜索字幕、跳转到任意一句、校准字幕时间、调整播放速度、裁掉黑边。
- 按节目整理剧集，并从上次的位置继续观看。之后单独打开的字幕文件，会加到同名视频中。

<p align="center">
  <img src="Pictures/readme/video-lookup.jpg" alt="暂停视频，查询字幕中的词" width="560">
</p>

### 读书

- 以竖排或横排阅读 EPUB，可以逐页翻阅，也可以连续滚动。
- 自定义字体、字号、间距和主题，并用五种颜色标注重点。
- 使用逐句模式，一次只读一句。
- 跟读有声书：为书籍匹配 SRT 文件和 MP3 或 M4B 音频后，Seiun 会高亮正在朗读的句子并自动翻页。

### 播客、新闻与网页

- **播客：** 播放时日语文稿会同步跟随。点击词语即可暂停并查词，点击时间可以重听该句，需要时再显示英文翻译。播客由提供该功能的[书籍同步](#同步与备份)服务器提供，需要登录后使用。
- **新闻：** 阅读 NHK Easier、Slow Communication 和 MATCHA Easy Japanese 的文章，也可以添加自己的 RSS 订阅。把文章保存到书库，就能像读书一样阅读。
- **网页：** 打开网页或搜索，点击日语文字即可查词。可以把文章保存到书库，离线阅读。

### 随处查词

- Seiun 能识别活用形，例如点击 食べなかった 会找到 食べる。释义中的词也可以继续点击查询。
- 支持导入 Yomitan 的词义、词频和音调辞典。首次启动时，可以下载 JMdict（日英辞典）和 Jiten（词频）。
- 通过在线音源或本地音频数据库播放单词发音。
- 在其他应用中选中文本并发送到 Seiun，即可打开同样的辞典卡片。

### 保存到 Anki

- 在辞典卡片中一键添加单词，并附上读音、释义和例句。卡片还可以包含发音、音调和词频；从漫画和书籍制卡时，还可以加入封面；使用有声书时，也可以加入句子录音。
- 支持本机的 [AnkiDroid](https://github.com/ankidroid/Anki-Android) 和 AnkiConnect。[Lapis](https://github.com/donkuri/lapis) 笔记类型会自动填好字段，并支持重复检查。

### 查看学习进度

- 设定每日目标，保持连续阅读。
- 查看今天的阅读时间、多次查询的词，以及数周、数月的变化趋势。
- 估算读完当前漫画或书籍还需要多久。

<p align="center">
  <img src="Pictures/readme/translation.jpg" alt="气泡翻译与词汇讲解" width="165">
  <img src="Pictures/readme/podcast-transcript.jpg" alt="在播客文稿中查词" width="165">
  <img src="Pictures/readme/statistics.jpg" alt="今天的阅读时间、阅读时段和多次查询的词" width="165">
  <img src="Pictures/readme/eink-mode.jpg" alt="墨水屏模式下的书籍" width="165">
</p>

### 墨水屏设备

开启 **墨水屏模式** 后，界面只使用纯黑和纯白，并关闭翻页动画。还可以设置用音量键翻页。另有不含视频播放器的[较小安装包](#下载与安装)。

## 下载与安装

需要 Android 9 或更高版本，以及 64 位 ARM 设备。大多数 Android 手机、平板和电子书阅读器都符合要求。

1. 在 [Android 下载页面](https://seiun.moe/android) 选择是否包含视频播放器，也可以打开[最新版本](https://github.com/MKLOL/Hoshi-Reader-Android/releases/latest)页面，下载其中一个文件：
   - `Hoshi-Manga-vX.Y.Z.apk`：包含全部功能。如果不确定，请选择这个。
   - `Hoshi-Manga-vX.Y.Z-no-video.apk`：更小，不含视频播放器，适合墨水屏设备。
2. 打开文件。如果 Android 提示，请允许浏览器或文件管理器安装应用。

两个文件是同一个应用，可以互相覆盖安装。之后可在 **设置 → 关于** 中通过 **包含视频播放器** 切换，书库和设置都会保留。后续更新会沿用当前安装的版本，除非你更改勾选状态或手动安装另一版本。

## 开始使用

1. 首次打开时，登录书籍同步或选择 **暂时跳过**。然后按提示下载两部辞典。
2. 在 **书库** 中点击 **+** 添加漫画或 EPUB；在 **视频** 中添加视频和字幕。新闻、播客、查词和网页在 **更多** 中。
3. 点击任意一个词。
4. 如果要保存单词，请安装 AnkiDroid，然后打开 **设置 → Anki**，选择牌组和笔记类型。

翻译是可选功能。在 **设置 → ChatGPT** 中填入你自己的 OpenAI、Anthropic、Google、DeepSeek、通义千问（Qwen）或 Kimi API 密钥即可使用。也可以下载模型，在设备上离线翻译，但需要性能较好的设备，结果也较为简单。

交互方式与原版 Hoshi Reader 相近，可以参考这篇 iOS 版指南：[Hoshi Reader 使用文档](https://my.feishu.cn/wiki/SXzUw9F6AiPw99kdzwac5Cv8n0f)。学习方法可以参考：[基于二语习得理论的日语学习指南](https://my.feishu.cn/wiki/YeOSwsG7giLuQxkcDFscUXVZn2f)。

### 同步与备份

- **书籍同步**（Book Sync）在你的所有设备之间同步书籍、漫画、阅读进度、统计和设置，包括 [iPhone 和 iPad 版](https://github.com/MKLOL/Seiun-iOS)，也可以上传视频。可在 [seiun.moe 创建或管理账号](https://seiun.moe/book-sync?tab=sync)，然后前往 **设置 → 高级 → 书籍同步**，输入用户名和密码登录。密码栏也接受已有的书库令牌，已连接的设备无需重新登录。如果想自己搭建服务器，请参阅[协议文档](docs/HTTP_SYNC_KV.md)。
- **ッツ 同步** 通过你的 Google Drive，与 [ッツ Ebook Reader](https://github.com/ttu-ttu/ebook-reader) 同步书籍的阅读进度和统计。
- **备份** 可以把全部书籍或全部辞典保存为一个文件，也可以恢复 iPhone 和 iPad 版的备份。

## 问题与建议

打开 **设置 → 反馈问题**，描述问题、选择已有截图，或点 **截取应用画面**，进入出现问题的页面后再点 **截图**。在视频中还可以附上暂停画面。请预览图片，检查是否包含隐私信息，必要时移除图片。通过书籍同步发送后，可以复制报告编号以便跟进。如需账号方面的帮助，请访问[书籍同步支持页面](https://seiun.moe/support)。你也可以发送邮件或[在 GitHub 公开提交问题](https://github.com/MKLOL/Hoshi-Reader-Android/issues)。

## 隐私

你的书籍、漫画、视频、辞典、阅读记录和设置都保存在**你的设备上**。应用没有广告，也不需要注册账号。有关书籍同步服务如何处理数据的详情，请参阅[书籍同步隐私政策](https://seiun.moe/privacy)。应用会在以下情况联网：

- **使用统计默认关闭。** 从旧版升级或迁移设备后也会保持关闭。若愿意帮助改进 Seiun，可开启 **设置 → 高级 → 共享使用统计**。开启 20 小时后，应用每 20 小时最多向 `https://seiun.moe/api/book_sync/v1/stats` 发送一次随机安装 ID、应用与 Android 版本、设备及屏幕信息、语言、书库和辞典数量、同步开关与阅读排版。该 ID 用于关联同一次安装的报告，与账号无关。报告不含同步令牌、姓名、书名或阅读历史。服务器保留 90 天的活动记录，连续 90 天无报告后删除安装记录。关闭即可停止发送并删除本机 ID，再次开启会使用新 ID。安装 ID 与开启记录均不会备份。
- **问题报告** 仅在你已连接到 `seiun.moe` 且点击 **通过书籍同步发送** 后，才会提交给 Seiun 支持团队。报告包括表单中显示的问题类别、描述、应用版本、设备型号、Android 版本和你附加的图片或视频。**附加日志** 默认勾选。发送或分享前，你可以预览近期应用事件和相对时间，也可以取消勾选。日志仅保存在内存中，不含标题、文本、账号信息或系统日志。应用会移除图片元数据。支持团队会将报告保留 30 天。
- **检查更新** 会从 `api.github.com` 读取版本信息，下载时可能使用镜像。可在 **设置 → 应用与阅读** 中关闭自动检查。
- **你主动打开的内容。** 网页、新闻和辞典下载会连接相应的网站。网页中的搜索使用 DuckDuckGo。播放单词发音时，会把单词和读音发送到你使用的音源。
- **翻译**（设置后才会使用）。你选择的文字或页面截图，以及提示词，会直接发送给你选择的服务商。API 密钥只保存在设备上。使用设备上的模型时，不会发送任何内容。
- **书籍同步和 ッツ 同步**（设置后才会使用）。书籍同步会把书库、阅读记录和使用日志发送到你填写的服务器。使用日志记录阅读时段、翻页、查过的词和漫画气泡，用于“今天”和“趋势”统计，不会包含在 Android 备份中。

## 开发者指南

需要准备：

- JDK 21
- Android SDK（platform 36、build-tools 36）、NDK 28.2.13676358 和 CMake 3.22.1
- Rust 与 `cargo-ndk`
- 支持子模块的 Git。与 iOS 版共用的规则位于 [Seiun Core](https://github.com/MKLOL/Seiun-Core)

```bash
git clone --recurse-submodules https://github.com/MKLOL/Hoshi-Reader-Android.git
cd Hoshi-Reader-Android
./bootstrap.sh                       # macOS（Homebrew）：安装上述工具
source ./.bootstrap-env
./gradlew :app:assembleDebug         # app/build/outputs/apk/debug/app-debug.apk
                                     # 加上 -PvideoPlayer=false 可以不包含视频播放器
```

在 Linux 上请自行安装这些工具。`./install.sh` 会构建应用并安装到已连接的设备。

没有签名密钥时，release 构建会使用 Android 调试密钥和与 debug 构建相同的包名，因此两者可以互相覆盖安装。如需使用自己的密钥签名，请设置 `ANDROID_KEYSTORE_FILE`、`ANDROID_KEYSTORE_PASSWORD`、`ANDROID_KEY_ALIAS` 和 `ANDROID_KEY_PASSWORD`。

更多文档：[漫画文件格式](docs/MOKURO_ZIP_FORMAT.md)、[同步协议](docs/HTTP_SYNC_KV.md)、[播客](docs/PODCASTS.md)、[测试](docs/VALIDATION.md)。

## 鸣谢

Seiun 派生自 **HuangAntimony** 的 [Hoshi Reader Android](https://github.com/HuangAntimony/Hoshi-Reader-Android)，后者把 **Manhhao** 的 [Hoshi Reader](https://github.com/Manhhao/Hoshi-Reader) 带到了 Android。书籍阅读器、有声书、高亮和大部分界面设计都来自这两个项目，感谢两位作者。

Seiun 还基于以下项目：

- [hoshidicts](https://github.com/Manhhao/hoshidicts) 和 [hoshidicts-kotlin-bridge](https://github.com/Manhhao/hoshidicts-kotlin-bridge)：查询 Yomitan 辞典
- [Yomitan](https://github.com/yomidevs/yomitan)：辞典格式和查词弹窗
- [mokuro](https://github.com/kha-white/mokuro)：识别漫画页面中的文字
- [mokuro-reader（Gnathonic 分支）](https://github.com/Gnathonic/mokuro-reader)：让文字适应对话气泡
- [AnkiDroid](https://github.com/ankidroid/Anki-Android)：添加卡片
- [AnkiConnect Android](https://github.com/KamWithK/AnkiconnectAndroid)：本地音频和重复检查
- [ッツ Ebook Reader](https://github.com/ttu-ttu/ebook-reader)：进度同步和统计
- VideoLAN 的 [libVLC](https://code.videolan.org/videolan/libvlcjni) 和 [AndroidX Media3](https://github.com/androidx/media)：播放视频和音频
- [kuromoji](https://github.com/atilika/kuromoji)：假名注音
- [llama.cpp](https://github.com/ggml-org/llama.cpp)：设备上的翻译

推荐辞典为 Electronic Dictionary Research and Development Group 的 [JMdict](https://www.edrdg.org/wiki/index.php/JMdict-EDICT_Dictionary_Project) 和 [Jiten 词频表](https://jiten.moe/frequency-dictionaries)，两者均采用 CC BY-SA 4.0 许可。

截图中展示了他人的作品，这些作品均允许分享，[作者与许可信息见此](Pictures/readme/CREDITS.md)。

## 许可证

与上游 Hoshi Reader 项目一样，Seiun 是基于 **GNU General Public License v3.0** 发布的自由软件。详情见 [LICENSE](LICENSE)。

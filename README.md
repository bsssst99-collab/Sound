# Sound

一款纯离线、深色极简风格的白噪音助眠 Android 应用。界面使用 WebView 承载单页 HTML，播放、通知媒体控制与桌面小部件由原生层实现。

> © 2026 MOSES · A white noise app that accompanies you to sleep.

<p align="center">
  <img src="docs/screenshots/main.jpg" width="230" alt="主界面">
  <img src="docs/screenshots/playing.jpg" width="230" alt="播放选中态">
  <img src="docs/screenshots/drag.jpg" width="230" alt="拖动换组">
</p>
<p align="center">
  <img src="docs/screenshots/flip.jpg" width="230" alt="双击编辑卡片">
  <img src="docs/screenshots/mine.jpg" width="230" alt="我的 / 导入音频">
</p>

## 功能

### 声音与分类
- 内置 9 段白噪音：风声、海浪、雨声、篝火、雷声、溪流、瀑布、布朗噪音、轻柔粉噪
- 六个分类：全部 / 自然 / 雨声 / 冥想 / 白噪 / 我的
- 每个分类都有 `+` 添加卡；在哪个分类添加，音频即归属该分类，同时始终出现在「我的」与「全部」中

### 播放
- 双 `MediaPlayer` 等功率交叉淡化，单曲无缝循环
- 单击卡片播放 / 暂停；切换卡片时平滑过渡；暂停后再播从原位置继续
- 左侧竖排音量条，逐卡记忆音量（20% – 100%）
- 定时关闭：15 / 30 / 45 / 60 分钟或关闭，默认 30 分钟，结束前 30 秒渐弱
- 暂停期间定时同步暂停，不会白白消耗时间
- 系统媒体集成：`MediaSession` + `MediaStyle` 前台通知，支持状态栏媒体卡片、锁屏、蓝牙耳机控制（暂停 / 继续 / 停止）并展示曲名与封面
- 音频焦点管理：被其他应用或来电打断时自动暂停，焦点恢复后自动续播
- 被系统回收（`START_STICKY`）后可按上次状态恢复播放

### 卡片交互
- 双击卡片翻转进入编辑：改名、更换封面（相册选图）、删除
- 删除带粒子散开动画，6 秒内可撤销
- 长按 520ms 浮起：原地松手打开编辑；按住拖动则排序
- 组内拖动排序，拖到顶部分类标签（松手或悬停约 0.65 秒）可移入其它分组，靠近上下边缘自动滚动
- 单击即时响应，双击 / 切换时的描边与播放条做了防闪烁处理；选中态为向外描边

### 导入与个性化
- 后台线程导入本机音频（≤ 60 MB），自动读取时长与内嵌封面，失败时给出明确原因（格式不支持 / 文件过大 / 空文件 / 读取失败）
- 无封面的音频按名称自动生成占位封面与配色
- 封面、自定义音频均落地为应用私有文件，旧版 SharedPreferences 数据自动迁移
- 桌面小部件：一键播放 篝火 / 雨声 / 溪流 / 海浪
- 长按桌面图标快捷方式：直接播放篝火 / 雨声 / 溪流
- 睡前呼吸引导：4-7-8 呼吸与箱式呼吸
- 检查更新：冷启动自动检测 GitHub 上的新版本并弹窗，设置里也可手动检查；音频播放仍全程离线

## 技术栈

| 层 | 说明 |
|---|---|
| 界面 | `app/src/main/assets/app.html`（原生 HTML / CSS / JS 单页） |
| 容器 | `MainActivity`：`WebView` 加载 `file:///android_asset/app.html` + `@JavascriptInterface` 桥（`Native`） |
| 播放 | `PlayService`：前台服务 + 双 `MediaPlayer` 交叉淡化 + 定时器 + `MediaSession` / 通知 + 音频焦点 |
| 组件 | `SoundWidget` 桌面小部件、`res/xml/shortcuts.xml` 静态快捷方式 |
| 更新 | `version.json`（GitHub raw + jsDelivr 双源）+ `FileProviderLite` 覆盖安装，规则与自律 OS 一致 |
| 构建 | 无 Gradle，`build.sh` 直接调用 `aapt`、`javac`、`d8`、`zipalign`、`apksigner` |

- 包名：`com.jingting.sound`
- 版本：`2.9`（versionCode 12）
- 最低系统：Android 7.0（API 24）；targetSdk 33
- 字体：MiSans Heavy（Xiaomi，SIL OFL 1.1），见 `app/src/main/assets/fonts/`

## 目录结构

```
.
├── app/src/main/
│   ├── AndroidManifest.xml
│   ├── java/com/jingting/sound/
│   │   ├── MainActivity.java   # WebView 容器、JS Bridge、音频导入、封面处理、更新包安装
│   │   ├── PlayService.java    # 播放服务：淡化循环、定时、MediaSession、音频焦点
│   │   ├── SoundWidget.java    # 桌面小部件
│   │   └── FileProviderLite.java # 向系统安装器提供更新包

│   ├── assets/
│   │   ├── app.html            # 全部界面与交互逻辑
│   │   ├── audio/              # 9 段内置白噪音（mp3）
│   │   ├── fonts/              # MiSans-Heavy.ttf
│   │   └── default_cover.jpg   # 默认封面
│   └── res/                    # 图标、通知剪影、小部件布局、字符串与主题
├── docs/screenshots/           # README 截图
├── dist/                       # 各版本 APK（供更新下载）
├── version.json                # 最新版本信息（发版时更新）
├── build.sh                    # 构建脚本
├── debug.keystore              # 调试签名（密码 android，仅用于可覆盖安装）
└── .gitignore
```

## 构建

需要 JDK（含 `javac` / `keytool`）与 Android SDK（`build-tools`、`platforms/android-34`）。

```bash
export ANDROID_HOME=/path/to/android-sdk   # 默认 /opt/android-sdk
bash build.sh
# 产物：build/Sound.apk
adb install -r build/Sound.apk
```

可选环境变量：

| 变量 | 作用 |
|---|---|
| `ANDROID_HOME` / `ANDROID_SDK_ROOT` | Android SDK 路径 |
| `BUILD_TOOLS` | 指定 build-tools 目录（默认取 SDK 下最新版） |
| `ANDROID_JAR` | 指定编译用 `android.jar`（默认取最新 platform） |
| `OUT_APK` | 指定 APK 输出路径（默认 `build/Sound.apk`） |
| `KEYSTORE` | 指定签名 keystore（默认仓库内 `debug.keystore`） |

> 仓库内附带 `debug.keystore` 只是为了让每次构建的 APK 签名一致、可直接覆盖升级；正式分发请通过 `KEYSTORE` 使用自己的发布签名。

## 发版与更新

规则与自律 OS 一致，发版只需在 GitHub 上推送新 APK 和 `version.json`：

1. `bash build.sh` 构建，把 APK 放到 `dist/Sound-v<版本>.apk` 并推送（需保持相同签名才能覆盖安装）。
2. 更新根目录 `version.json` 的 `version`、`versionCode`、`apkUrl`、`apkUrlRaw`、`notes` 并推送。
3. 客户端冷启动 1.5 秒后自动同时请求 `raw.githubusercontent.com` 与 `cdn.jsdelivr.net` 双源，取版本较新的；若高于内置 `APP_VERSION` 则弹窗，显示 `notes` 与下载进度，完成后交给原生校验并调起安装。设置里的「检查更新」可手动触发，无新版时提示已是最新版本。

## 权限与数据

| 权限 | 用途 |
|---|---|
| `FOREGROUND_SERVICE` / `FOREGROUND_SERVICE_MEDIA_PLAYBACK` | 后台播放与媒体通知 |
| `POST_NOTIFICATIONS` | Android 13+ 显示播放通知与媒体卡片 |
| `WAKE_LOCK` | 息屏持续播放 |
| `VIBRATE` | 长按、拖动等触觉反馈 |
| `INTERNET` | 仅用于检查更新与下载 APK；音频播放不联网 |
| `REQUEST_INSTALL_PACKAGES` | 覆盖安装新版本 APK |

应用数据全部保存在应用私有目录：

- `SharedPreferences`：`jingting_pref`（音量、定时、卡片元数据与排序、自定义音频列表）、`sound_ui`（临时选择状态）
- `files/custom/`：导入的自定义音频
- `files/covers/`：封面图片（jpg）

## 更新日志

### v2.9（versionCode 12）
- 单击卡片的缩放回弹改为更克制的 `1 → 0.98 → 1`（300ms，ease-in-out）
- 白色选中描边出现时机从点击后 320ms 提前到 280ms，双击判定窗口同步调整到 280ms，保证双击仍不打断当前播放

### v2.8（versionCode 11）
- 冷启动自动检查更新从 1.5s 提速到 0.5s
- 更新检测改为 raw / GitHub API / jsDelivr 三源并行取最高版本，并为单源加 8s 超时：避免 jsDelivr 对 main 分支 12h 缓存滞后或弱网挂起导致「没弹窗、点检查更新也没反应」
- 手动检查失败时明确提示「检查更新失败，请稍后再试」；无新版仍为 0.5s 幽灵弱通知，可读性适度提高
- 安装包下载改为 raw 优先、jsDelivr 兜底，避免取到 CDN 缓存里的旧 APK

### v2.7（versionCode 10）
- 检查更新无新版的 0.5s 幽灵弱通知移到屏幕下方（播放器上方），不再出现在上半屏
- 单击卡片立即触发 300ms 轻微缩放回弹反馈，320ms 双击窗口结束后再执行播放并出现选中描边；双击时取消回弹与待执行播放，直接翻转卡片，正在播放的音频不受打断

### v2.6（versionCode 9）
- 修复点击卡片播放时先闪出半透明灰色细描边、再逐渐变成 4px 近白色粗描边：移除卡片 `box-shadow` 淡入过渡，选中描边首帧即以完整 4px 呈现；长按浮起阴影过渡保留
- 修复多选导入音频时只有第一首进入点 `+` 所在分类、其余落入「我的」：按导入队列为每个文件保留目标分类
- 修复取消选封面后残留的待写入卡片 id 可能把下次选图写到旧卡片
- 修复音频焦点恢复后可能覆盖用户手动暂停状态的问题
- 修复删除卡片补位动画结束后内联 `transition` 残留，使后续长按浮起动画恢复为 0.16s
- 更新包 FileProvider 改为只读打开，避免以可写/自动创建模式暴露安装包

### v2.5（versionCode 8）
- 修复播放过程中双击任一卡片会打断当前播放：单击的播放/停止动作推迟到 320ms 双击判定窗口之后执行，双击只打开翻卡编辑，不触碰播放服务
- 手动「检查更新」无新版本时改为 0.5 秒幽灵弱通知（半透明轻提示），有新版仍弹更新弹窗

### v2.4（versionCode 7）
- 修复拖动卡片时其他卡片偶尔跳位/闪烁：FLIP 动画改为可取消的 Web Animations，重排前先结束旧动画并按当前视觉位置过渡；拖动期间按帧节流并避免因源卡片隐藏导致的反复插入
- 设置中「关于 Sound」改为「检查更新」，按自律 OS 规则实现冷启动自动检测 GitHub 新版本、弹窗展示更新说明、进度条下载与覆盖安装

### v2.3（versionCode 6）
- 所有分类都可添加音频，并归属到当前分类；新增「冥想」分组
- 长按拖动排序，支持跨分组拖动与悬停自动换组
- 修复第一排卡片上描边被裁切；选中态改为向外描边
- 消除双击编辑、切换卡片时的描边 / 播放条闪烁
- 新增 `MediaSession` + `MediaStyle` 通知与音频焦点管理
- 全面替换为修订后的灰白配色（`#D9D9D9` / `#BEBEBE`）与新应用图标 / 通知剪影
- 导入、封面写入改为后台异步；删除支持 6 秒撤销

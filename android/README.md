# CyberStream 原生版（Android）

Kotlin + Jetpack Compose 观影客户端，直连现有 CyberStream 后端。没有 WebView 和 Capacitor，也不包含挂载点接入、刮削和 MCP 管理。管理员可以新建专辑、绑定目录、触发扫描和加入影片。

```bash
./gradlew testDebugUnitTest   # 单元测试与 JVM 界面冒烟测试
./gradlew assembleDebug       # app/build/outputs/apk/debug/app-debug.apk
```

需要 JDK 21 和 Android SDK 36。测试包的包名是 `com.purewo.cyberstream.native`，请按项目的 Gradle Wrapper 构建。

| 目录（`app/src/main/java/com/purewo/cyberstream/`） | 职责 |
| --- | --- |
| `data/` | REST 客户端、Cookie 会话、播放票据、解析、分页和搜索 |
| `download/` | 多线程分片下载、任务调度、断点与前台服务 |
| `playback/` | 播放会话构造、播放协调、续播判断和进度上报 |
| `player/` | Media3 播放器，支持可选的 FFmpeg 音频解码扩展 |
| `ui/theme/` | 皮肤 Token。新增皮肤时在 `CyberSkins` 中添加一项 |
| `ui/screens/` | 各页面 |

- 播放器与页面之间只传递 version 2 会话 JSON，由 `PlaybackSessionFactory` 生成。
- 在线原文件由 `StreamPrefetcher` 分块并发预读，临时文件在 `cacheDir/stream_prefetch/`，换片源或退出时删除。滚动缓冲上限 Wi-Fi 为 1 GB，移动流量向前 128 MB，并始终为系统保留 512 MB 磁盘空间。播放正在等待的分块卡住时会断开重连。外挂字幕下载期间让出一个连接并暂停较远的预读。不支持分段的地址自动使用单连接。字幕、本地文件和云端画质不经过预读。
- 应用允许明文 HTTP，因为后端可能把播放重定向到只提供 HTTP 的直链。服务器地址仍必须是 HTTPS。
- 播放失败时只提示，不自动切换画质或片源。确认片源有可用的云端档位后才显示画质按钮。
- 下载文件在应用私有目录 `files/downloads/<资源 ID>/`，每个任务一个目录，删除目录即清除全部数据。下载客户端不带 Cookie，固定使用 HTTP/1.1。
- 网络层不安装日志拦截器。不要输出密码、Cookie、票据或带票据的地址。
- FFmpeg AAR 由需要该解码功能的使用者按构建配方生成。扩展的来源和构建方法见 [FFMPEG_BUILD.md](FFMPEG_BUILD.md)。

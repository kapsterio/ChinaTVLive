# 电视直播 (ChinaTVLive) — Android TV 免费直播 APP

基于 **Kotlin + Jetpack Compose + AndroidX Media3 (ExoPlayer)** 开发的 Android TV 电视直播应用，专为电视遥控器方向键（D-Pad）操作优化，打开即全屏播放。

## 核心功能

- **打开即播**：启动后自动加载内置免费直播源并全屏播放上次观看的频道（或 CCTV-1）。
- **遥控器便捷操作**：
  - **上 / 下键（或频道 +/-）**：直接切换上一频道 / 下一频道，底部弹出频道 OSD 信息条。
  - **确定键（OK）/ 左键**：打开左侧「分类 + 频道」双栏抽屉，支持按 **央视 / 卫视 / 地方台 / 港澳台 / 收藏** 分类选台。
  - **右键 / 菜单键**：打开右侧「直播源与设置」抽屉，支持一键切换多个免费公开源、刷新列表、切换当前频道备用线路或输入自定义 M3U/M3U8 链接。
  - **返回键**：关闭抽屉；无抽屉时双击返回键退出。
- **多线路自动容错**：同一频道若包含多条直播流，某条线路失效时会自动尝试下一条备用线路。
- **收藏与本地缓存**：支持收藏常用频道，并缓存最近一次成功拉取的播放列表。

## 内置公开直播源（开源社区维护）

1. **vbskycn IPv4 精选**：`https://live.zbds.top/tv/iptv4.m3u`（每 6 小时自动检测更新，含央视/卫视/地方台）
2. **vbskycn IPv4 加速镜像**：`https://gh-proxy.com/raw.githubusercontent.com/vbskycn/iptv/refs/heads/master/tv/iptv4.m3u`
3. **Chinese-IPTV 央视专线（R2 节点）**：`https://iptv.burningc4.com/TV-IPV4.m3u`
4. **Chinese-IPTV GitHub 源**：`https://raw.githubusercontent.com/BurningC4/Chinese-IPTV/master/TV-IPV4.m3u`
5. **Free-TV 国际高清源**：`https://raw.githubusercontent.com/Free-TV/IPTV/master/playlist.m3u8`
6. **vbskycn IPv6 源**：`https://live.zbds.top/tv/iptv6.m3u`（需家庭网络支持 IPv6）

## 编译与安装到安卓电视

1. **使用 Android Studio 编译（推荐）**：
   - 安装 [Android Studio](https://developer.android.com/studio)（内置 JDK 17 与 Android SDK）。
   - 打开本项目目录 `ChinaTVLive`，等待 Gradle 同步完成。
   - 点击菜单 `Build -> Build Bundle(s) / APK(s) -> Build APK(s)` 生成 `app-debug.apk`。
2. **安装到安卓电视 / 电视盒子**：
   - **方法 A（U 盘安装）**：将生成的 `app-debug.apk` 拷入 U 盘，插到电视上通过文件管理器安装（需在电视设置中开启“允许安装未知来源应用”）。
   - **方法 B（ADB 无线安装）**：在电视开发者选项中开启「ADB 调试」，在电脑终端运行：
     ```bash
     adb connect <电视局域网IP>:5555
     adb install -r app/build/outputs/apk/debug/app-debug.apk
     ```

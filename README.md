# 电视直播 (ChinaTVLive) — Android TV 免费直播 APP

基于 **Kotlin + Jetpack Compose + AndroidX Media3 (ExoPlayer)** 开发的 Android TV 电视直播应用，专为电视遥控器方向键（D-Pad）操作优化，打开即全屏播放。

## 核心功能

- **打开即播**：启动后默认使用局域网自动发现的直播源（失败时自动回退到本地缓存或内置备用源），并全屏播放上次观看的频道（或 CCTV-1）。
- **遥控器 / 触控便捷操作**：
  - **上 / 下键（或频道 +/-）**：直接切换上一频道 / 下一频道，底部弹出频道 OSD 信息条。
  - **确定键（OK）/ 左键 / 点击屏幕**：打开左侧「分类 + 频道」双栏抽屉，支持按 **全部 / 收藏 / 动态分组** 选台。
  - **右键 / 菜单键**：打开右侧「直播源设置」抽屉，支持刷新列表、切换当前频道备用线路、切换内置直播源，以及通过开关输入自定义直播源地址。
  - **返回键**：关闭抽屉；无抽屉时双击返回键退出。
- **多线路自动容错**：同一频道若包含多条直播流，某条线路失效或缓冲超时时会自动尝试下一条备用线路。
- **收藏与本地缓存**：支持收藏常用频道，并缓存最近一次成功拉取的播放列表。

## 直播源机制

设置页已精简为以下选项：

1. **自动发现直播源（默认）**：通过局域网 UDP 广播（端口 `8768`）自动发现本地聚合服务器（`server/`），默认拉取 `/channels.m3u`。
2. **内置直播源**：仅保留一个离线可用的内置备用源（`asset://verified_channels.m3u`）。
3. **自定义直播源（开关）**：开启后可手动输入自定义 M3U / 服务器地址并保存使用；关闭开关会自动切回自动发现。

## 服务端（`server/`）

服务端是一个零第三方依赖的 Python 3 服务（也可通过 Docker 部署），负责自动聚合、清洗、测活并向客户端提供 `/channels.m3u` 列表（更多细节见 [server/README.md](server/README.md)）。

### 1. 数据源采集与更新机制

- **上游数据源配置（`server/sources.json`）**：默认从 5 个开源 IPTV 源采集（`vbskycn_ipv4`、`suxuang_ipv4`、`zwc456baby_alive`、`kimentanm_aptv`、`iptv_org_cn`）。每个上游支持配置多个备用镜像地址并自动重试；上游临时不可用时，会回退到 `data/source_cache/` 下的本地快照缓存。
- **清洗与过滤**：自动做频道名归一化与别名合并（`channel_aliases`）、分组归类、黑名单过滤（`blocked_patterns`）、IPv6 过滤（默认关闭 `include_ipv6`），并去重剔除劫持/假源。
- **两阶段深度测活与排序**：
  - 并发解析 HLS Master/Media Playlist 并实测首分片下载速率（默认 `probe_workers=32`，单域名限流 `per_host_concurrency=3`），过滤 `#EXT-X-ENDLIST` 伪直播、HTML 劫持页和慢速源。
  - 使用 SQLite（`data/iptv_state.db`）记录各线路的历史成功率与带宽用于综合评分，每个频道最多保留 `max_streams_per_channel=4` 条优质线路。
  - **熔断保护**：若某次采集有效频道数低于阈值（`min_channels_to_publish=20` 或相对上次比例低于 `min_publish_ratio=0.5`），保留旧列表避免误覆盖。
- **自动与手动更新策略**：
  - **全量采集**：每 **6 小时**（`full_refresh_interval_hours`）执行一次，并在每天凌晨 **`REFRESH_HOUR`（默认 `04:00`）** 定点触发。
  - **轻量保活复检**：每 **90 分钟**（`recheck_interval_minutes`）对近期活跃线路快速复检，及时下线失效源。
  - **手动触发**：支持请求 `GET/POST /refresh` 触发全量更新，或 `/refresh?mode=recheck` 仅执行轻量复检。

### 2. 启动服务端

**方式一：Docker Compose（推荐，Linux / 树莓派 / NAS）**

```bash
cd server
docker compose up -d --build
```

> 默认映射端口 `8765/tcp`（HTTP）和 `8768/udp`（局域网自动发现）。如需在局域网稳定使用 UDP 广播自动发现，推荐在 `server/docker-compose.yml` 中改用 `network_mode: host`。

**方式二：直接用 Python 3 启动（零依赖，无需 `pip install`）**

```bash
cd server
python3 iptv_server.py
```

后台常驻运行（Linux / macOS）：

```bash
cd server
nohup python3 -u iptv_server.py > data/server.log 2>&1 &
```

常用环境变量：`PORT`（默认 `8765`）、`DISCOVER_PORT`（默认 `8768`）、`REFRESH_HOUR`（默认 `4`）、`DATA_DIR`（默认 `data`）、`CONFIG_PATH`（默认 `sources.json`）。

### 3. 常用接口

| 接口 | 说明 |
| --- | --- |
| `GET /channels.m3u` | 客户端默认订阅的 M3U 播放列表（`/chinese.m3u` 同步更新） |
| `GET /status` | 查看上次全量/复检时间、各上游状态与分类统计 |
| `GET/POST /refresh` | 手动触发全量刷新（加 `?mode=recheck` 仅复检活跃线路） |
| `GET /health` | 健康检查 |

## 编译与安装到安卓电视 / 手机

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

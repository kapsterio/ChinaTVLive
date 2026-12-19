# ChinaTVLive 服务端（自动采集 & 两阶段深度测活）

零第三方依赖（仅需 Python 3 或 Docker），部署在你的云服务器、树莓派、NAS 或 Mac 上后：
- **多镜像容错与缓存兜底**：支持每个上游配置多个备用镜像并自动重试；上游临时不可用时自动回退本地快照缓存；
- **全量采集 + 轻量保活复检**：每 6 小时（以及每天凌晨 `REFRESH_HOUR`）全量采集更新，每 90 分钟对活跃线路快速复检，及时下线失效源；
- **两阶段深度探测 + 单域名限流**：解析 HLS Master/Media Playlist 并实测首分片下载速率，过滤 `#EXT-X-ENDLIST` 伪直播、HTML 劫持和慢速卡顿源，同时限制单域名并发防止触发源站 429；
- **SQLite 历史评分与熔断保护**：持久化记录每条线路的成功率与带宽用于综合排序；若某次采集有效频道数骤降，自动触发熔断保留旧列表；
- **局域网 UDP 自动发现**：监听 `8768/udp`，电视 APP 启动时可自动发现服务端地址。

## 接口说明

| 接口 | 说明 |
| --- | --- |
| `GET /channels.m3u` | 电视 APP 订阅地址（返回最新干净的 M3U 列表；`/chinese.m3u` 同步更新） |
| `GET /status` | 查看上次全量/复检时间、各上游源状态、探测失败原因分布与分类统计 |
| `POST /refresh` 或 `GET /refresh` | 手动触发后台全量刷新（加 `?mode=recheck` 仅执行轻量保活复检） |
| `GET /health` | 健康检查接口 |

## 部署方式

### 方式一：Docker Compose 一键部署（推荐，Linux / 树莓派 / NAS 通用）

```bash
cd server
docker compose up -d --build
```

查看运行日志与状态：
```bash
docker logs -f chinatvlive-server
curl http://localhost:8765/status
```

### 方式二：直接用 Python 3 运行（零依赖，无需 pip install）

```bash
cd server
python3 iptv_server.py
```

如需后台常驻运行（Linux / macOS）：
```bash
nohup python3 -u iptv_server.py > data/server.log 2>&1 &
```

### 配合电视 APP 使用

在电视 APP 中按遥控器 **右键** 打开「直播源与设置」，开启自动发现或在 **「我的服务器地址」** 中填入：
```text
http://<你的服务器IP或域名>:8765/channels.m3u
```
保存后，以后每次打开电视 APP 都会自动从你的服务器拉取最新过滤好的频道列表；如果服务器临时离线，APP 会自动回退到上次本地缓存，不会白屏。

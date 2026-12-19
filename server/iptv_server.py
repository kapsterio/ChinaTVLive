#!/usr/bin/env python3
"""
ChinaTVLive 服务端：自动采集、清洗、两阶段深度实测 IPTV 直播源，并通过 HTTP 提供干净的 M3U 列表。
零第三方依赖（仅使用 Python 3 标准库），支持 Linux VPS / 树莓派 / NAS / macOS / Docker。

核心特性：
- 上游多镜像自动回退 + 失败重试 + 本地快照缓存兜底
- 频道名精准清洗与别名归一化、统一分组优先级、劫持假源自动识别
- HLS 两阶段深度探测（Master -> Media Playlist -> 实际媒体分片测速），过滤 #EXT-X-ENDLIST 伪直播
- 按域名/IP 并发限流 + Round-Robin 打散探测，防止打爆优质源站
- SQLite 持久化历史健康评分，结合成功率、实测带宽与延迟综合排序
- 全量更新熔断保护（防止上游抽风覆盖旧列表）+ 定时轻量保活复检
- 局域网 UDP 自动发现服务
"""

from __future__ import annotations

import collections
import concurrent.futures
import datetime
import http.server
import json
import logging
import math
import os
import re
import socket
import socketserver
import sqlite3
import ssl
import threading
import time
import urllib.error
import urllib.parse
import urllib.request
from pathlib import Path

logging.basicConfig(
    level=logging.INFO,
    format="%(asctime)s [%(levelname)s] %(message)s",
    datefmt="%Y-%m-%d %H:%M:%S",
)
logger = logging.getLogger("iptv-server")

BASE_DIR = Path(__file__).resolve().parent
DATA_DIR = Path(os.environ.get("DATA_DIR", str(BASE_DIR / "data")))
SOURCE_CACHE_DIR = DATA_DIR / "source_cache"
CONFIG_PATH = Path(os.environ.get("CONFIG_PATH", str(BASE_DIR / "sources.json")))
OUTPUT_M3U = DATA_DIR / "channels.m3u"
CHINESE_M3U = DATA_DIR / "chinese_iptv_org.m3u"
CHINESE_RAW_M3U = DATA_DIR / "chinese_iptv_org_raw.m3u"
STATUS_JSON = DATA_DIR / "status.json"
STATE_DB = DATA_DIR / "iptv_state.db"

PORT = int(os.environ.get("PORT", "8765"))
DISCOVER_PORT = int(os.environ.get("DISCOVER_PORT", "8768"))
HOST = os.environ.get("HOST", "0.0.0.0")
REFRESH_HOUR = int(os.environ.get("REFRESH_HOUR", "4"))

DEFAULT_BROWSER_UA = (
    "Mozilla/5.0 (Linux; Android 11; TV) AppleWebKit/537.36 "
    "(KHTML, like Gecko) Chrome/120.0.0.0 Safari/537.36"
)
FALLBACK_PLAYER_UA = "AptvPlayer-UA"

LOGO_RE = re.compile(r'tvg-logo="([^"]*)"')
GROUP_RE = re.compile(r'group-title="([^"]*)"')
UA_RE = re.compile(r'http-user-agent="([^"]*)"', re.IGNORECASE)
REF_RE = re.compile(r'http-referrer="([^"]*)"', re.IGNORECASE)
CCTV_NUM_RE = re.compile(r"CCTV[- ]?(\d+\+?)", re.IGNORECASE)

QUALITY_TAG_RE = re.compile(
    r"(?i)(?:\b(?:fhd|uhd|hd|sd|1080p|720p|540p|2160p|hevc|h265|h264|ipv4|ipv6)\b|超清|高清|标清|蓝光|流畅|测试|备用|主线|专线)"
)
CCTV_SUFFIX_RE = re.compile(
    r"(?:综合|财经|综艺|中文国际|体育赛事|体育|电影|国防军事|电视剧|纪录|记录|科教|戏曲|社会与法|新闻|少儿|音乐|农业农村|奥林匹克|欧洲|美洲|亚洲|频道)"
)

CCTV_PRETTY_NAMES = {
    "CCTV-1": "CCTV-1 综合",
    "CCTV-2": "CCTV-2 财经",
    "CCTV-3": "CCTV-3 综艺",
    "CCTV-4": "CCTV-4 中文国际",
    "CCTV-5": "CCTV-5 体育",
    "CCTV-5+": "CCTV-5+ 体育赛事",
    "CCTV-6": "CCTV-6 电影",
    "CCTV-7": "CCTV-7 国防军事",
    "CCTV-8": "CCTV-8 电视剧",
    "CCTV-9": "CCTV-9 纪录",
    "CCTV-10": "CCTV-10 科教",
    "CCTV-11": "CCTV-11 戏曲",
    "CCTV-12": "CCTV-12 社会与法",
    "CCTV-13": "CCTV-13 新闻",
    "CCTV-14": "CCTV-14 少儿",
    "CCTV-15": "CCTV-15 音乐",
    "CCTV-16": "CCTV-16 奥林匹克",
    "CCTV-17": "CCTV-17 农业农村",
    "CCTV-4K": "CCTV-4K 超高清",
    "CCTV-8K": "CCTV-8K 超高清",
}

DEFAULT_CHANNEL_ALIASES = {
    "BRTV北京卫视": "北京卫视",
    "北京冬奥纪实": "BRTV纪实科教",
    "CGTN记录": "CGTN纪录",
    "CGTNDocumentary": "CGTN纪录",
    "CGTN纪录片": "CGTN纪录",
    "CGTNEnglish": "CGTN英语",
    "CGTNArabic": "CGTN阿语",
    "CGTNFrench": "CGTN法语",
    "CGTNRussian": "CGTN俄语",
    "CGTNSpanish": "CGTN西语",
    "凤凰卫视台": "凤凰卫视中文台",
    "凤凰中文": "凤凰卫视中文台",
    "凤凰资讯": "凤凰卫视资讯台",
    "凤凰香港": "凤凰卫视香港台",
    "上海东方卫视": "东方卫视",
    "广东南方卫视": "大湾区卫视",
    "南方卫视": "大湾区卫视",
}

GROUP_ORDER = {"央视": 0, "卫视": 1, "4K频道": 2, "地方台": 3, "港澳台": 4}

refresh_lock = threading.Lock()
is_refreshing = False
last_manual_trigger_ts = 0.0
last_full_refresh_ts = 0.0
last_recheck_ts = 0.0


# ---------------------------------------------------------------------------
# HTTP Opener（共享 SSLContext，支持线程安全复用）
# ---------------------------------------------------------------------------

def _create_ssl_context() -> ssl.SSLContext:
    ctx = ssl.create_default_context()
    ctx.check_hostname = False
    ctx.verify_mode = ssl.CERT_NONE
    return ctx


_SHARED_SSL_CTX = _create_ssl_context()
_THREAD_LOCAL = threading.local()


def get_opener() -> urllib.request.OpenerDirector:
    opener = getattr(_THREAD_LOCAL, "opener", None)
    if opener is None:
        handlers = [urllib.request.HTTPSHandler(context=_SHARED_SSL_CTX)]
        if os.environ.get("DISABLE_PROXY", "1") == "1":
            handlers.append(urllib.request.ProxyHandler({}))
        opener = urllib.request.build_opener(*handlers)
        _THREAD_LOCAL.opener = opener
    return opener


# ---------------------------------------------------------------------------
# SQLite 状态持久化（记录历史健康度、连续失败次数与实测带宽）
# ---------------------------------------------------------------------------

class StateStore:
    def __init__(self, db_path: Path):
        self.db_path = db_path
        self._lock = threading.Lock()
        self._init_db()

    def _connect(self) -> sqlite3.Connection:
        conn = sqlite3.connect(str(self.db_path), timeout=10)
        conn.row_factory = sqlite3.Row
        return conn

    def _init_db(self):
        self.db_path.parent.mkdir(parents=True, exist_ok=True)
        with self._lock, self._connect() as conn:
            conn.execute(
                """
                CREATE TABLE IF NOT EXISTS stream_stats (
                    url TEXT PRIMARY KEY,
                    norm_name TEXT NOT NULL DEFAULT '',
                    group_name TEXT NOT NULL DEFAULT '',
                    logo TEXT NOT NULL DEFAULT '',
                    ua TEXT,
                    referer TEXT,
                    source TEXT NOT NULL DEFAULT '',
                    total_checks INTEGER NOT NULL DEFAULT 0,
                    success_checks INTEGER NOT NULL DEFAULT 0,
                    consecutive_failures INTEGER NOT NULL DEFAULT 0,
                    last_ok_ts REAL NOT NULL DEFAULT 0,
                    last_check_ts REAL NOT NULL DEFAULT 0,
                    ema_latency_ms REAL NOT NULL DEFAULT 0,
                    ema_speed_kbps REAL NOT NULL DEFAULT 0,
                    last_error TEXT NOT NULL DEFAULT ''
                )
                """
            )
            conn.commit()

    def load_all(self) -> dict:
        with self._lock, self._connect() as conn:
            rows = conn.execute("SELECT * FROM stream_stats").fetchall()
            return {row["url"]: dict(row) for row in rows}

    def record_results(self, results: list):
        now = time.time()
        with self._lock, self._connect() as conn:
            existing = {
                row["url"]: dict(row)
                for row in conn.execute("SELECT * FROM stream_stats").fetchall()
            }
            for item in results:
                url = item["url"]
                prev = existing.get(url)
                ok = bool(item.get("ok"))
                latency = float(item.get("latency_ms", 0) or 0)
                speed = float(item.get("speed_kbps", 0) or 0)
                err = "" if ok else str(item.get("error", "unknown"))

                if prev:
                    total = prev["total_checks"] + 1
                    succ = prev["success_checks"] + (1 if ok else 0)
                    consec_fail = 0 if ok else (prev["consecutive_failures"] + 1)
                    last_ok = now if ok else prev["last_ok_ts"]
                    if ok:
                        ema_lat = latency if prev["ema_latency_ms"] <= 0 else (0.4 * latency + 0.6 * prev["ema_latency_ms"])
                        ema_spd = speed if prev["ema_speed_kbps"] <= 0 else (0.4 * speed + 0.6 * prev["ema_speed_kbps"])
                    else:
                        ema_lat = prev["ema_latency_ms"]
                        ema_spd = prev["ema_speed_kbps"]
                else:
                    total = 1
                    succ = 1 if ok else 0
                    consec_fail = 0 if ok else 1
                    last_ok = now if ok else 0.0
                    ema_lat = latency if ok else 0.0
                    ema_spd = speed if ok else 0.0

                conn.execute(
                    """
                    INSERT INTO stream_stats (
                        url, norm_name, group_name, logo, ua, referer, source,
                        total_checks, success_checks, consecutive_failures,
                        last_ok_ts, last_check_ts, ema_latency_ms, ema_speed_kbps, last_error
                    ) VALUES (?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?)
                    ON CONFLICT(url) DO UPDATE SET
                        norm_name=excluded.norm_name,
                        group_name=excluded.group_name,
                        logo=CASE WHEN excluded.logo != '' THEN excluded.logo ELSE stream_stats.logo END,
                        ua=COALESCE(excluded.ua, stream_stats.ua),
                        referer=COALESCE(excluded.referer, stream_stats.referer),
                        source=excluded.source,
                        total_checks=excluded.total_checks,
                        success_checks=excluded.success_checks,
                        consecutive_failures=excluded.consecutive_failures,
                        last_ok_ts=excluded.last_ok_ts,
                        last_check_ts=excluded.last_check_ts,
                        ema_latency_ms=excluded.ema_latency_ms,
                        ema_speed_kbps=excluded.ema_speed_kbps,
                        last_error=excluded.last_error
                    """,
                    (
                        url,
                        item.get("norm_name", ""),
                        item.get("group", ""),
                        item.get("logo", "") or "",
                        item.get("ua"),
                        item.get("referer"),
                        item.get("source", ""),
                        total,
                        succ,
                        consec_fail,
                        last_ok,
                        now,
                        round(ema_lat, 1),
                        round(ema_spd, 1),
                        err,
                    ),
                )
            # 清理超过 14 天未成功且长期失败的陈旧记录
            cutoff = now - 14 * 86400
            conn.execute(
                "DELETE FROM stream_stats WHERE last_ok_ts < ? AND last_check_ts < ?",
                (cutoff, cutoff),
            )
            conn.commit()

    def get_active_candidates(self, max_age_hours: int = 48) -> list:
        cutoff = time.time() - max_age_hours * 3600
        with self._lock, self._connect() as conn:
            rows = conn.execute(
                """
                SELECT * FROM stream_stats
                WHERE last_ok_ts >= ? AND consecutive_failures <= 2 AND norm_name != '' AND group_name != ''
                ORDER BY last_ok_ts DESC
                """,
                (cutoff,),
            ).fetchall()
        out = []
        for r in rows:
            out.append(
                {
                    "raw_name": r["norm_name"],
                    "norm_name": r["norm_name"],
                    "group": r["group_name"],
                    "logo": r["logo"] or "",
                    "url": r["url"],
                    "ua": r["ua"],
                    "referer": r["referer"],
                    "source": r["source"] or "db_cache",
                }
            )
        return out

    def count_tracked(self) -> int:
        with self._lock, self._connect() as conn:
            row = conn.execute("SELECT COUNT(*) AS c FROM stream_stats").fetchone()
            return int(row["c"]) if row else 0


state_store: StateStore | None = None


def get_state_store() -> StateStore:
    global state_store
    if state_store is None:
        state_store = StateStore(STATE_DB)
    return state_store


# ---------------------------------------------------------------------------
# 配置加载与频道清洗、归一化、分组
# ---------------------------------------------------------------------------

def load_config() -> dict:
    with open(CONFIG_PATH, "r", encoding="utf-8") as f:
        return json.load(f)


def build_alias_map(cfg: dict) -> dict:
    merged = dict(DEFAULT_CHANNEL_ALIASES)
    merged.update(cfg.get("channel_aliases", {}))
    return {k.lower(): v for k, v in merged.items()}


def clean_stream_url(raw_url: str) -> str:
    url = raw_url.strip()
    if "$" in url:
        url = url.split("$", 1)[0].strip()
    # 剥离尾部残留的 '#' 片段或空锚点
    url = url.rstrip("#").strip()
    return url


def canonical_url_key(url: str) -> str:
    """用于合并高度等价的 URL（如 http/https 同路径或显式默认端口）。"""
    try:
        p = urllib.parse.urlsplit(url)
        host = (p.hostname or "").lower()
        port = p.port
        if (p.scheme == "http" and port == 80) or (p.scheme == "https" and port == 443):
            port = None
        netloc = f"{host}:{port}" if port else host
        return f"{netloc}{p.path}?{p.query}" if p.query else f"{netloc}{p.path}"
    except Exception:
        return url


def normalize_name(raw: str, aliases: dict | None = None) -> str:
    # 1. 移除方括号/圆括号内的附加信息，如 [Geo-blocked]、(1080p)
    s = re.sub(r"\[.*?\]|\(.*?\)|（.*?）|【.*?】", "", raw).strip()
    # 2. 移除清晰度与线路标签（保留 4K / 8K 以及新闻/体育/电影/纪录等频道核心词）
    s = QUALITY_TAG_RE.sub("", s).strip()
    s = re.sub(r"[-_]+$", "", s).strip()

    # 3. CCTV 专属规范化（仅对 CCTV 剥离“综合/财经/新闻...”等副标题）
    upper_s = s.upper()
    if "CCTV" in upper_s:
        if "4K" in upper_s:
            return "CCTV-4K"
        if "8K" in upper_s:
            return "CCTV-8K"
        m = CCTV_NUM_RE.search(s)
        if m:
            return f"CCTV-{m.group(1).upper()}"
        s_clean = CCTV_SUFFIX_RE.sub("", s)
        s_clean = re.sub(r"\s+", "", s_clean)
        result = s_clean if s_clean else raw.strip()
    else:
        result = re.sub(r"\s+", "", s)
        result = result if result else raw.strip()

    if aliases:
        mapped = aliases.get(result.lower())
        if mapped:
            return mapped
    return result


def classify_group(raw_group: str, raw_name: str, norm_name: str) -> str:
    """
    统一分组优先级（与 Android 客户端 M3uParser.kt 保持一致）：
    4K频道 > 央视 > 港澳台 > 卫视 > 地方台 > 其他
    """
    g = raw_group.lower()
    n = raw_name.lower()
    nn = norm_name.lower()

    if "4k" in g or "4k" in n or "4k" in nn or "8k" in nn:
        return "4K频道"
    if norm_name.upper().startswith("CCTV") or "cgtn" in n or "cgtn" in nn or "央视" in g:
        return "央视"
    if (
        "港澳" in g
        or "台湾" in g
        or "香港" in g
        or "澳门" in g
        or "凤凰" in raw_name
        or "凤凰" in norm_name
        or "tvb" in n
        or "翡翠" in raw_name
        or "明珠" in raw_name
        or "澳亚" in raw_name
        or "莲花" in raw_name
        or "星空" in raw_name
        or "viu" in n
        or "hoy" in n
    ):
        return "港澳台"
    if "卫视" in raw_name or "卫视" in norm_name or "卫视" in g:
        return "卫视"
    if any(
        k in g or k in raw_name
        for k in [
            "地方", "省", "市", "新闻", "都市", "公共", "经视", "生活", "珠江",
            "钱江", "齐鲁", "体育", "影视", "科教", "少儿", "交通", "民生", "综合",
        ]
    ):
        return "地方台"
    return "其他"


def cctv_sort_key(norm: str) -> int:
    m = re.match(r"CCTV-(\d+)(\+?)", norm, re.IGNORECASE)
    if m:
        return int(m.group(1)) * 10 + (5 if m.group(2) == "+" else 0)
    if norm.upper() == "CCTV-4K":
        return 500
    if norm.upper() == "CCTV-8K":
        return 510
    return 9999


def parse_m3u_entries(
    text: str,
    source_name: str,
    blocked_patterns: list,
    include_ipv6: bool,
    aliases: dict | None = None,
) -> list:
    entries = []
    pending_name = ""
    pending_group = ""
    pending_logo = ""
    pending_ua = None
    pending_ref = None
    has_extinf = False
    txt_group = ""

    def reset_pending():
        nonlocal pending_name, pending_group, pending_logo, pending_ua, pending_ref, has_extinf
        pending_name = ""
        pending_group = ""
        pending_logo = ""
        pending_ua = None
        pending_ref = None
        has_extinf = False

    def maybe_add(raw_name: str, raw_group: str, logo: str, url: str, ua, ref):
        cleaned_url = clean_stream_url(url)
        if not (cleaned_url.startswith("http://") or cleaned_url.startswith("https://")):
            return
        lower = cleaned_url.lower()
        is_meta = (
            "更新时间" in raw_group
            or "更新时间" in raw_name
            or bool(re.match(r"^\d{4}-\d{2}-\d{2}", raw_name))
        )
        is_ipv6 = "[" in cleaned_url
        is_blocked = (
            lower.endswith(".mp4")
            or (is_ipv6 and not include_ipv6)
            or any(p in lower for p in blocked_patterns)
        )
        if is_meta or is_blocked:
            return
        if source_name == "iptv_org_cn":
            low_name = raw_name.lower()
            if "cgtn" in low_name and any(
                lang in low_name
                for lang in ("english", "spanish", "french", "arabic", "russian", "esp", "fra", "ara", "rus")
            ):
                return
        norm = normalize_name(raw_name, aliases)
        grp = classify_group(raw_group, raw_name, norm)
        if source_name == "iptv_org_cn" and grp == "其他":
            grp = "卫视" if ("satellite tv" in raw_name.lower() or "dragon tv" in raw_name.lower()) else "地方台"
        if grp in GROUP_ORDER:
            entries.append(
                {
                    "raw_name": raw_name,
                    "norm_name": norm,
                    "group": grp,
                    "logo": logo,
                    "url": cleaned_url,
                    "ua": ua,  # 保持原始声明，未声明时为 None
                    "referer": ref,
                    "source": source_name,
                }
            )

    for raw_line in text.splitlines():
        line = raw_line.strip()
        if not line or line.startswith("#EXTM3U"):
            continue
        low_line = line.lower()
        if low_line.startswith("#extvlcopt:http-user-agent="):
            pending_ua = line.split("=", 1)[1].strip() or None
            continue
        if low_line.startswith("#extvlcopt:http-referrer="):
            pending_ref = line.split("=", 1)[1].strip() or None
            continue
        if line.startswith("#EXTINF"):
            has_extinf = True
            ml = LOGO_RE.search(line)
            mg = GROUP_RE.search(line)
            mu = UA_RE.search(line)
            mr = REF_RE.search(line)
            pending_logo = ml.group(1).strip() if ml else ""
            pending_group = mg.group(1).strip() if mg else ""
            # 若此前由 #EXTVLCOPT 设置过则保留，否则取 #EXTINF 属性
            if mu and mu.group(1).strip():
                pending_ua = mu.group(1).strip()
            if mr and mr.group(1).strip():
                pending_ref = mr.group(1).strip()
            comma_idx = line.rfind(",")
            pending_name = line[comma_idx + 1 :].strip() if comma_idx >= 0 else ""
        elif not line.startswith("#") and (
            low_line.startswith("http://")
            or low_line.startswith("https://")
            or low_line.startswith("rtmp://")
            or low_line.startswith("rtsp://")
        ):
            if has_extinf and pending_name:
                maybe_add(pending_name, pending_group, pending_logo, line, pending_ua, pending_ref)
            reset_pending()
        elif not line.startswith("#") and ",#genre#" in line:
            txt_group = line.split(",#genre#", 1)[0].strip()
            reset_pending()
        elif not line.startswith("#") and "," in line:
            parts = line.split(",", 1)
            ch_name = parts[0].strip()
            urls_part = parts[1].strip()
            if ch_name and ("http://" in urls_part or "https://" in urls_part):
                for single_url in urls_part.split("#"):
                    cleaned = clean_stream_url(single_url)
                    if cleaned.startswith("http://") or cleaned.startswith("https://"):
                        maybe_add(ch_name, txt_group, "", cleaned, None, None)
            reset_pending()
    return entries


def deduplicate_and_filter_hijacked(raw_candidates: list) -> tuple[list, int]:
    """
    1. 过滤劫持/占位假源：若同一个规范化 URL 对应 >= 3 个不同频道名，判定为占位/广告劫持源。
    2. 按 URL 去重，并合并来自多个上游源的元数据（补全缺失的 logo / ua / referer）。
    """
    url_to_names = collections.defaultdict(set)
    for item in raw_candidates:
        url_to_names[canonical_url_key(item["url"])].add(item["norm_name"])

    hijacked_keys = {k for k, names in url_to_names.items() if len(names) >= 3}

    by_url = {}
    hijacked_dropped = 0
    for item in raw_candidates:
        ckey = canonical_url_key(item["url"])
        if ckey in hijacked_keys:
            hijacked_dropped += 1
            continue
        existing = by_url.get(item["url"])
        if existing is None:
            by_url[item["url"]] = dict(item)
        else:
            if not existing.get("logo") and item.get("logo"):
                existing["logo"] = item["logo"]
            if not existing.get("ua") and item.get("ua"):
                existing["ua"] = item["ua"]
            if not existing.get("referer") and item.get("referer"):
                existing["referer"] = item["referer"]

    return list(by_url.values()), hijacked_dropped


# ---------------------------------------------------------------------------
# 上游源拉取（支持多镜像、重试、本地快照缓存兜底）
# ---------------------------------------------------------------------------

def fetch_source_text(src: dict, timeout: float = 15.0) -> tuple[str | None, dict]:
    name = src["name"]
    urls = list(src.get("urls") or [])
    if not urls and src.get("url"):
        urls = [src["url"]]

    SOURCE_CACHE_DIR.mkdir(parents=True, exist_ok=True)
    cache_file = SOURCE_CACHE_DIR / f"{re.sub(r'[^a-zA-Z0-9_.-]', '_', name)}.txt"
    opener = get_opener()
    t0 = time.monotonic()
    last_err = ""

    for url in urls:
        for attempt in range(2):
            try:
                req = urllib.request.Request(url, headers={"User-Agent": DEFAULT_BROWSER_UA})
                with opener.open(req, timeout=timeout) as resp:
                    body = resp.read().decode("utf-8", errors="ignore")
                if len(body.strip()) > 32:
                    tmp = cache_file.with_suffix(".tmp")
                    tmp.write_text(body, encoding="utf-8")
                    os.replace(tmp, cache_file)
                    return body, {
                        "ok": True,
                        "cached": False,
                        "used_url": url,
                        "elapsed_ms": int((time.monotonic() - t0) * 1000),
                    }
                last_err = "empty_response"
            except Exception as e:
                last_err = f"{type(e).__name__}: {e}"
                if attempt == 0:
                    time.sleep(0.8)

    # 所有线上镜像失败时，尝试使用本地快照缓存兜底
    if cache_file.exists():
        try:
            body = cache_file.read_text(encoding="utf-8", errors="ignore")
            if body.strip():
                age_hours = round((time.time() - cache_file.stat().st_mtime) / 3600, 1)
                logger.warning("上游源 %s 在线拉取失败(%s)，已回退本地缓存(%.1fh 前)", name, last_err, age_hours)
                return body, {
                    "ok": True,
                    "cached": True,
                    "cache_age_hours": age_hours,
                    "error": last_err,
                    "elapsed_ms": int((time.monotonic() - t0) * 1000),
                }
        except Exception as e:
            last_err = f"{last_err}; cache_read_failed: {e}"

    logger.warning("拉取上游源 %s 失败且无可用缓存: %s", name, last_err)
    return None, {
        "ok": False,
        "cached": False,
        "error": last_err,
        "elapsed_ms": int((time.monotonic() - t0) * 1000),
    }


# ---------------------------------------------------------------------------
# 两阶段深度探测 + 单域名并发限流
# ---------------------------------------------------------------------------

def _is_html_bytes(data: bytes) -> bool:
    head = data[:512].decode("latin1", errors="ignore").lower()
    return "<html" in head or "<!doctype" in head or "<head>" in head


def _is_media_bytes(data: bytes, content_type: str) -> bool:
    if not data or _is_html_bytes(data):
        return False
    ct = (content_type or "").lower()
    if data[0] == 0x47:  # MPEG-TS sync byte
        return True
    if data[:3] == b"FLV":
        return True
    if b"ftyp" in data[:32] or b"moof" in data[:32] or b"styp" in data[:32]:  # fMP4 / CMAF
        return True
    if data[:2] in (b"\xff\xf1", b"\xff\xf9") or data[:3] == b"ID3":  # AAC/ADTS
        return True
    if any(k in ct for k in ("video/", "audio/", "octet-stream", "mp2t")):
        return True
    return False


def _read_bounded_speed(resp, max_bytes: int, max_seconds: float) -> tuple[bytes, float]:
    """在限定时间和字节数内读取媒体流，返回 (读取的字节, 下载速率 KB/s)。"""
    t0 = time.monotonic()
    chunks = []
    total = 0
    chunk_size = 16384
    while total < max_bytes:
        if (time.monotonic() - t0) >= max_seconds and total > 0:
            break
        remaining = min(chunk_size, max_bytes - total)
        chunk = resp.read(remaining)
        if not chunk:
            break
        chunks.append(chunk)
        total += len(chunk)
    elapsed = max(time.monotonic() - t0, 0.005)
    speed_kbps = (total / 1024.0) / elapsed
    return b"".join(chunks), speed_kbps


def _extract_m3u8_first_uri(m3u_text: str, base_url: str, master_only: bool = False) -> str | None:
    """从 M3U8 文本中提取第一个子 playlist 或媒体分片 URL。"""
    lines = [ln.strip() for ln in m3u_text.splitlines() if ln.strip()]
    expect_variant = False
    for line in lines:
        if line.startswith("#EXT-X-STREAM-INF"):
            expect_variant = True
            continue
        if line.startswith("#"):
            continue
        if master_only and not expect_variant:
            continue
        return urllib.parse.urljoin(base_url, line)
    return None


def _probe_once(
    url: str,
    ua: str,
    referer: str | None,
    timeout: float,
    speed_bytes: int,
    speed_timeout: float,
) -> tuple[bool, int, float, str]:
    """
    执行一次单 UA 探测。
    返回: (ok, latency_ms, speed_kbps, error_code)
    """
    opener = get_opener()
    headers = {"User-Agent": ua}
    if referer:
        headers["Referer"] = referer

    t0 = time.monotonic()
    try:
        req = urllib.request.Request(url, headers=headers)
        with opener.open(req, timeout=timeout) as resp:
            code = getattr(resp, "status", 200)
            if not (200 <= code < 300):
                return False, 0, 0.0, f"http_{code}"
            final_url = resp.geturl() or url
            ct = (resp.headers.get("Content-Type") or "").lower()
            first_chunk = resp.read(4096)
            if len(first_chunk) < 12:
                return False, 0, 0.0, "empty_body"
            if _is_html_bytes(first_chunk):
                return False, 0, 0.0, "html_response"

            head_text = first_chunk.decode("utf-8", errors="ignore")
            is_m3u = "#extm3u" in head_text.lower() or "mpegurl" in ct

            if is_m3u:
                # 读完剩余 playlist（限制最大 256KB 防异常大文件）
                rest = resp.read(262144).decode("utf-8", errors="ignore")
                m3u_body = head_text + rest
                m3u_upper = m3u_body.upper()
                if "#EXTM3U" not in m3u_upper:
                    return False, 0, 0.0, "invalid_m3u"
                if "#EXT-X-ENDLIST" in m3u_upper:
                    return False, 0, 0.0, "vod_endlist"

                media_url = final_url
                media_body = m3u_body

                # 如果是 Master Playlist，再跟一层子 Playlist
                if "#EXT-X-STREAM-INF" in m3u_upper:
                    sub_url = _extract_m3u8_first_uri(m3u_body, final_url, master_only=True)
                    if not sub_url:
                        return False, 0, 0.0, "empty_master"
                    sub_req = urllib.request.Request(sub_url, headers=headers)
                    with opener.open(sub_req, timeout=timeout) as sub_resp:
                        sub_code = getattr(sub_resp, "status", 200)
                        if not (200 <= sub_code < 300):
                            return False, 0, 0.0, f"sub_http_{sub_code}"
                        media_url = sub_resp.geturl() or sub_url
                        media_body = sub_resp.read(262144).decode("utf-8", errors="ignore")
                    if "#EXT-X-ENDLIST" in media_body.upper():
                        return False, 0, 0.0, "vod_endlist"

                # 第二阶段：探测第一个实际媒体分片（.ts / .m4s 等）
                seg_url = _extract_m3u8_first_uri(media_body, media_url, master_only=False)
                if not seg_url:
                    return False, 0, 0.0, "no_segment"

                seg_req = urllib.request.Request(seg_url, headers=headers)
                with opener.open(seg_req, timeout=timeout) as seg_resp:
                    seg_code = getattr(seg_resp, "status", 200)
                    if not (200 <= seg_code < 300):
                        return False, 0, 0.0, f"seg_http_{seg_code}"
                    seg_ct = (seg_resp.headers.get("Content-Type") or "").lower()
                    seg_data, speed_kbps = _read_bounded_speed(seg_resp, speed_bytes, speed_timeout)
                    if len(seg_data) < 512 or not _is_media_bytes(seg_data, seg_ct):
                        return False, 0, 0.0, "seg_not_media"
                    latency_ms = int((time.monotonic() - t0) * 1000)
                    return True, latency_ms, round(speed_kbps, 1), ""

            # 直接视频流（TS / FLV 等）
            if _is_media_bytes(first_chunk, ct):
                more_bytes, more_speed = _read_bounded_speed(
                    resp, max(speed_bytes - len(first_chunk), 16384), speed_timeout
                )
                total_len = len(first_chunk) + len(more_bytes)
                elapsed = max(time.monotonic() - t0, 0.01)
                speed_kbps = (total_len / 1024.0) / elapsed
                latency_ms = int((time.monotonic() - t0) * 1000)
                return True, latency_ms, round(max(speed_kbps, more_speed), 1), ""

            return False, 0, 0.0, "unsupported_content"

    except urllib.error.HTTPError as e:
        return False, 0, 0.0, f"http_{e.code}"
    except (socket.timeout, TimeoutError):
        return False, 0, 0.0, "timeout"
    except urllib.error.URLError as e:
        reason = str(e.reason).lower()
        if "timed out" in reason:
            return False, 0, 0.0, "timeout"
        return False, 0, 0.0, "conn_error"
    except Exception:
        return False, 0, 0.0, "probe_error"


def probe_stream(
    entry: dict,
    timeout: float,
    speed_bytes: int,
    speed_timeout: float,
    host_semaphores: dict,
    host_sem_lock: threading.Lock,
    per_host_limit: int,
    retry_if_historically_good: bool = False,
) -> dict:
    host = (urllib.parse.urlsplit(entry["url"]).netloc or "unknown").lower()
    with host_sem_lock:
        sem = host_semaphores.get(host)
        if sem is None:
            sem = threading.Semaphore(per_host_limit)
            host_semaphores[host] = sem

    primary_ua = entry.get("ua") or DEFAULT_BROWSER_UA
    referer = entry.get("referer")

    with sem:
        ok, latency_ms, speed_kbps, err = _probe_once(
            entry["url"], primary_ua, referer, timeout, speed_bytes, speed_timeout
        )
        effective_ua = entry.get("ua")

        # 若未指定专用 UA 且遇到 401/403，尝试切换 AptvPlayer-UA 回退一次
        if not ok and err in ("http_401", "http_403", "seg_http_403") and primary_ua != FALLBACK_PLAYER_UA:
            ok2, lat2, spd2, err2 = _probe_once(
                entry["url"], FALLBACK_PLAYER_UA, referer, timeout, speed_bytes, speed_timeout
            )
            if ok2:
                ok, latency_ms, speed_kbps, err = ok2, lat2, spd2, ""
                effective_ua = FALLBACK_PLAYER_UA

        # 对历史稳定的老牌线路，偶发超时/连接抖动时自动重试一次
        if not ok and retry_if_historically_good and err in ("timeout", "conn_error"):
            time.sleep(0.3)
            ok, latency_ms, speed_kbps, err = _probe_once(
                entry["url"], effective_ua or primary_ua, referer, timeout, speed_bytes, speed_timeout
            )

    result = dict(entry)
    result["ok"] = ok
    result["ua"] = effective_ua
    if ok:
        result["latency_ms"] = latency_ms
        result["speed_kbps"] = speed_kbps
        result["error"] = ""
    else:
        result["latency_ms"] = 0
        result["speed_kbps"] = 0.0
        result["error"] = err
    return result


def interleave_by_host(candidates: list) -> list:
    """按域名/IP 轮询打散顺序，避免连续请求集中打向同一个上游服务器。"""
    buckets = collections.defaultdict(collections.deque)
    for item in candidates:
        host = (urllib.parse.urlsplit(item["url"]).netloc or "unknown").lower()
        buckets[host].append(item)

    ordered = []
    active_hosts = collections.deque(sorted(buckets.keys(), key=lambda h: len(buckets[h]), reverse=True))
    while active_hosts:
        h = active_hosts.popleft()
        ordered.append(buckets[h].popleft())
        if buckets[h]:
            active_hosts.append(h)
    return ordered


def compute_stream_score(item: dict, hist: dict | None) -> float:
    """
    综合排序分（越高越好）：
    - 历史可靠性（贝叶斯平滑成功率）：权重 45%
    - 实测吞吐带宽（对数缩放，封顶 2000 KB/s）：权重 35%
    - 响应延迟（越低越好）：权重 20%
    """
    if hist:
        succ = hist.get("success_checks", 0) + 1
        total = hist.get("total_checks", 0) + 1
        # 贝叶斯先验 (alpha=2, beta=1)，避免只测 1 次的野源轻易压过测过 10 次全成功的稳源
        reliability = (succ + 2.0) / (total + 3.0)
        speed = float(item.get("speed_kbps") or hist.get("ema_speed_kbps") or 0.0)
        latency = float(item.get("latency_ms") or hist.get("ema_latency_ms") or 2000.0)
    else:
        reliability = 3.0 / 4.0
        speed = float(item.get("speed_kbps") or 0.0)
        latency = float(item.get("latency_ms") or 2000.0)

    speed_score = min(math.log1p(max(speed, 0.0)) / math.log1p(2000.0), 1.0)
    latency_score = max(0.0, 1.0 - min(latency, 5000.0) / 5000.0)
    return reliability * 0.45 + speed_score * 0.35 + latency_score * 0.20


# ---------------------------------------------------------------------------
# 发布 M3U、熔断保护与全量/轻量复检主流程
# ---------------------------------------------------------------------------

def _load_previous_channel_count() -> int:
    if not STATUS_JSON.exists():
        return 0
    try:
        data = json.loads(STATUS_JSON.read_text(encoding="utf-8"))
        return int(data.get("total_channels", 0))
    except Exception:
        return 0


def _publish_playlists(
    working: list,
    history_map: dict,
    max_per_ch: int,
    min_channels: int,
    min_ratio: float,
    force_publish: bool = False,
) -> tuple[bool, dict, str]:
    """
    按频道分组、打分排序并原子写入 channels.m3u 和 chinese_iptv_org.m3u。
    若触发熔断保护则返回 (False, group_counts, reason)。
    """
    grouped = collections.defaultdict(list)
    for item in working:
        key = (item["group"], item["norm_name"])
        grouped[key].append(item)

    new_total_channels = len(grouped)
    prev_total = _load_previous_channel_count()

    if not force_publish and OUTPUT_M3U.exists():
        if new_total_channels < min_channels:
            return False, {}, f"频道数({new_total_channels})低于最小发布阈值({min_channels})，已触发熔断保留旧列表"
        if prev_total >= min_channels and new_total_channels < int(prev_total * min_ratio):
            return (
                False,
                {},
                f"频道数({new_total_channels})较上次({prev_total})骤降超过 {int((1 - min_ratio) * 100)}%，已触发熔断保留旧列表",
            )

    sorted_keys = sorted(
        grouped.keys(),
        key=lambda k: (
            GROUP_ORDER.get(k[0], 99),
            cctv_sort_key(k[1]) if k[0] == "央视" else 0,
            k[1],
        ),
    )

    lines = ["#EXTM3U"]
    group_counts = {}
    published_streams = 0

    for grp, norm in sorted_keys:
        # 同一频道内，若存在 http/https 重复路径只保留得分最高的一条
        best_by_canonical = {}
        for it in grouped[(grp, norm)]:
            score = compute_stream_score(it, history_map.get(it["url"]))
            it["score"] = round(score, 4)
            ckey = canonical_url_key(it["url"])
            prev = best_by_canonical.get(ckey)
            if prev is None or it["score"] > prev["score"]:
                best_by_canonical[ckey] = it

        items = sorted(best_by_canonical.values(), key=lambda x: x["score"], reverse=True)[:max_per_ch]
        display_name = CCTV_PRETTY_NAMES.get(norm, norm) if grp in ("央视", "4K频道") else norm
        group_counts[grp] = group_counts.get(grp, 0) + 1
        for it in items:
            attrs = [f'tvg-name="{display_name}"']
            if it.get("logo"):
                attrs.append(f'tvg-logo="{it["logo"]}"')
            if it.get("ua"):
                attrs.append(f'http-user-agent="{it["ua"]}"')
            if it.get("referer"):
                attrs.append(f'http-referrer="{it["referer"]}"')
            attrs.append(f'group-title="{grp}"')
            lines.append(f'#EXTINF:-1 {" ".join(attrs)},{display_name}')
            lines.append(it["url"])
            published_streams += 1

    content = "\n".join(lines) + "\n"
    for target in (OUTPUT_M3U, CHINESE_M3U):
        tmp = target.with_suffix(".m3u.tmp")
        tmp.write_text(content, encoding="utf-8")
        os.replace(tmp, target)

    return True, {"groups": group_counts, "total_channels": sum(group_counts.values()), "published_streams": published_streams}, ""


def _run_probes(candidates: list, cfg: dict, history_map: dict) -> tuple[list, list, dict]:
    timeout = float(cfg.get("probe_timeout_seconds", 5))
    workers = int(cfg.get("probe_workers", 32))
    per_host = int(cfg.get("per_host_concurrency", 3))
    speed_bytes = int(cfg.get("probe_speed_bytes", 131072))
    speed_timeout = float(cfg.get("probe_speed_timeout_seconds", 2.5))

    ordered = interleave_by_host(candidates)
    host_semaphores = {}
    host_sem_lock = threading.Lock()
    working = []
    all_results = []
    error_counts = collections.Counter()

    with concurrent.futures.ThreadPoolExecutor(max_workers=workers) as ex:
        futures = []
        for item in ordered:
            hist = history_map.get(item["url"])
            historically_good = bool(
                hist and hist.get("success_checks", 0) >= 2 and hist.get("consecutive_failures", 0) == 0
            )
            futures.append(
                ex.submit(
                    probe_stream,
                    item,
                    timeout,
                    speed_bytes,
                    speed_timeout,
                    host_semaphores,
                    host_sem_lock,
                    per_host,
                    historically_good,
                )
            )
        for fut in concurrent.futures.as_completed(futures):
            res = fut.result()
            all_results.append(res)
            if res.get("ok"):
                working.append(res)
            else:
                error_counts[res.get("error", "unknown")] += 1

    return working, all_results, dict(error_counts.most_common())


def refresh_channels(mode: str = "full") -> bool:
    """
    mode="full"    : 拉取所有上游源 + 去重过滤 + 深度测活 + 更新数据库与 M3U
    mode="recheck" : 仅对数据库近期活跃线路快速复检，及时剔除失效源并重排
    """
    global is_refreshing, last_full_refresh_ts, last_recheck_ts
    if not refresh_lock.acquire(blocking=False):
        logger.info("已有刷新任务正在执行，跳过重复触发 (mode=%s)", mode)
        return False

    is_refreshing = True
    started_at = time.monotonic()
    try:
        DATA_DIR.mkdir(parents=True, exist_ok=True)
        cfg = load_config()
        store = get_state_store()
        history_map = store.load_all()

        blocked = [p.lower() for p in cfg.get("blocked_patterns", [])]
        include_ipv6 = bool(cfg.get("include_ipv6", False))
        max_per_ch = int(cfg.get("max_streams_per_channel", 4))
        min_channels = int(cfg.get("min_channels_to_publish", 20))
        min_ratio = float(cfg.get("min_publish_ratio", 0.5))
        aliases = build_alias_map(cfg)

        source_statuses = {}
        hijacked_dropped = 0

        if mode == "recheck":
            candidates = store.get_active_candidates(max_age_hours=48)
            if len(candidates) < min_channels:
                logger.info("活跃缓存线路不足(%d)，自动转为 full 全量采集", len(candidates))
                mode = "full"

        if mode == "full":
            raw_candidates = []
            sources = cfg.get("sources", [])
            with concurrent.futures.ThreadPoolExecutor(max_workers=min(8, max(1, len(sources)))) as ex:
                fut_map = {ex.submit(fetch_source_text, src): src["name"] for src in sources}
                for fut in concurrent.futures.as_completed(fut_map):
                    name = fut_map[fut]
                    body, meta = fut.result()
                    if body:
                        parsed = parse_m3u_entries(body, name, blocked, include_ipv6, aliases)
                        meta["candidates"] = len(parsed)
                        logger.info(
                            "  -> %s 解析得到 %d 条候选线路 (cached=%s)",
                            name,
                            len(parsed),
                            meta.get("cached", False),
                        )
                        raw_candidates.extend(parsed)
                    else:
                        meta["candidates"] = 0
                    source_statuses[name] = meta

            candidates, hijacked_dropped = deduplicate_and_filter_hijacked(raw_candidates)
            logger.info(
                "全量采集去重后共 %d 条候选线路（剔除劫持假源 %d 条），开始深度实测...",
                len(candidates),
                hijacked_dropped,
            )
        else:
            logger.info("轻量保活复检：共 %d 条活跃线路，开始深度实测...", len(candidates))

        working, all_results, probe_errors = _run_probes(candidates, cfg, history_map)
        store.record_results(all_results)
        updated_history = store.load_all()

        logger.info("实测完成 (%s)：%d / %d 条线路可播", mode, len(working), len(candidates))

        published, pub_info, guard_reason = _publish_playlists(
            working=working,
            history_map=updated_history,
            max_per_ch=max_per_ch,
            min_channels=min_channels,
            min_ratio=min_ratio,
        )

        elapsed = round(time.monotonic() - started_at, 1)
        now_str = datetime.datetime.now().strftime("%Y-%m-%d %H:%M:%S")

        # 读取已有 status 以便保留上次成功发布的信息
        prev_status = {}
        if STATUS_JSON.exists():
            try:
                prev_status = json.loads(STATUS_JSON.read_text(encoding="utf-8"))
            except Exception:
                prev_status = {}

        status = dict(prev_status)
        status.update(
            {
                "last_run_at": now_str,
                "last_run_mode": mode,
                "elapsed_seconds": elapsed,
                "candidates_tested": len(candidates),
                "working_streams": len(working),
                "hijacked_dropped": hijacked_dropped,
                "probe_errors": probe_errors,
                "tracked_streams_db": store.count_tracked(),
                "publish_guarded": not published,
                "guard_reason": guard_reason,
            }
        )
        if mode == "full":
            status["sources"] = source_statuses
            last_full_refresh_ts = time.time()
        else:
            last_recheck_ts = time.time()

        if published:
            status["updated_at"] = now_str
            status["total_channels"] = pub_info["total_channels"]
            status["published_streams"] = pub_info["published_streams"]
            status["groups"] = pub_info["groups"]
            logger.info("已更新 %s：%s（耗时 %.1fs）", OUTPUT_M3U, pub_info["groups"], elapsed)
        else:
            logger.warning("熔断触发：%s（耗时 %.1fs）", guard_reason, elapsed)

        tmp_status = DATA_DIR / "status.json.tmp"
        tmp_status.write_text(json.dumps(status, ensure_ascii=False, indent=2), encoding="utf-8")
        os.replace(tmp_status, STATUS_JSON)
        return published
    finally:
        is_refreshing = False
        refresh_lock.release()


# ---------------------------------------------------------------------------
# 休眠安全的定时调度（全量采集 + 轻量保活复检）
# ---------------------------------------------------------------------------

def scheduler_loop():
    """
    每 30 秒唤醒检查一次墙钟时间，避免系统休眠/时钟校对导致长 sleep 漂移：
    - 到达每日 REFRESH_HOUR 或距离上次全量刷新超过 full_refresh_interval_hours -> 全量采集
    - 距离上次刷新超过 recheck_interval_minutes -> 轻量保活复检
    """
    last_daily_date = None
    while True:
        time.sleep(30)
        try:
            cfg = load_config()
            full_interval = float(cfg.get("full_refresh_interval_hours", 6)) * 3600
            recheck_interval = float(cfg.get("recheck_interval_minutes", 90)) * 60

            now = datetime.datetime.now()
            now_ts = time.time()

            # 每日定点全量采集
            if now.hour == REFRESH_HOUR and last_daily_date != now.date():
                last_daily_date = now.date()
                logger.info("到达每日定点时间 (%02d:00)，触发全量采集", REFRESH_HOUR)
                refresh_channels(mode="full")
                continue

            # 周期性全量采集
            if last_full_refresh_ts > 0 and (now_ts - last_full_refresh_ts) >= full_interval:
                logger.info("距离上次全量采集已超过 %.1f 小时，触发全量采集", full_interval / 3600)
                refresh_channels(mode="full")
                continue

            # 周期性轻量保活复检
            last_any = max(last_full_refresh_ts, last_recheck_ts)
            if last_any > 0 and (now_ts - last_any) >= recheck_interval:
                logger.info("距离上次检测已超过 %d 分钟，触发轻量保活复检", int(recheck_interval / 60))
                refresh_channels(mode="recheck")
        except Exception as e:
            logger.exception("定时调度异常: %s", e)


# ---------------------------------------------------------------------------
# 局域网 UDP 自动发现服务
# ---------------------------------------------------------------------------

def udp_discovery_loop():
    """局域网 UDP 自动发现服务：收到 CHINATV_DISCOVER 后回传当前 HTTP 端口与订阅路径。"""
    sock = socket.socket(socket.AF_INET, socket.SOCK_DGRAM)
    sock.setsockopt(socket.SOL_SOCKET, socket.SO_REUSEADDR, 1)
    sock.setsockopt(socket.SOL_SOCKET, socket.SO_BROADCAST, 1)
    try:
        sock.bind((HOST, DISCOVER_PORT))
        logger.info("UDP 自动发现已启动: 端口 %d", DISCOVER_PORT)
    except Exception as e:
        logger.warning("UDP 自动发现启动失败 (端口 %d): %s", DISCOVER_PORT, e)
        return

    payload = json.dumps(
        {
            "service": "ChinaTVLive",
            "port": PORT,
            "path": "/channels.m3u",
            "chinese_path": "/chinese.m3u",
        },
        ensure_ascii=False,
    ).encode("utf-8")

    while True:
        try:
            data, addr = sock.recvfrom(1024)
            msg = data.decode("utf-8", errors="ignore").strip()
            if msg.startswith("CHINATV_DISCOVER"):
                sock.sendto(payload, addr)
                logger.info("响应局域网服务发现请求: %s -> port=%d", addr[0], PORT)
        except Exception as e:
            logger.warning("UDP 自动发现异常: %s", e)


# ---------------------------------------------------------------------------
# HTTP 服务
# ---------------------------------------------------------------------------

class IptvHandler(http.server.BaseHTTPRequestHandler):
    def log_message(self, format, *args):
        logger.info("%s - %s", self.address_string(), format % args)

    def _send_json(self, code: int, obj: dict):
        data = json.dumps(obj, ensure_ascii=False, indent=2).encode("utf-8")
        self.send_response(code)
        self.send_header("Content-Type", "application/json; charset=utf-8")
        self.send_header("Content-Length", str(len(data)))
        self.send_header("Cache-Control", "no-cache")
        self.end_headers()
        self.wfile.write(data)

    def _handle_refresh(self, query: str):
        global last_manual_trigger_ts
        params = urllib.parse.parse_qs(query)
        mode = params.get("mode", ["full"])[0]
        if mode not in ("full", "recheck"):
            mode = "full"
        now_ts = time.time()
        if is_refreshing:
            self._send_json(202, {"ok": False, "message": "刷新任务正在进行中"})
            return
        if (now_ts - last_manual_trigger_ts) < 15.0:
            self._send_json(429, {"ok": False, "message": "触发过于频繁，请 15 秒后再试"})
            return
        last_manual_trigger_ts = now_ts
        threading.Thread(target=refresh_channels, args=(mode,), daemon=True).start()
        self._send_json(202, {"ok": True, "mode": mode, "message": f"已触发后台刷新 ({mode})，请稍后查看 /status"})

    def do_POST(self):
        parsed = urllib.parse.urlsplit(self.path)
        if parsed.path == "/refresh":
            self._handle_refresh(parsed.query)
        else:
            self.send_response(404)
            self.end_headers()

    def do_GET(self):
        parsed = urllib.parse.urlsplit(self.path)
        path = parsed.path
        if path in ("/", "/channels.m3u", "/live.m3u", "/chinese.m3u", "/iptv-org-cn.m3u", "/chinese-raw.m3u"):
            target = (
                CHINESE_RAW_M3U
                if path == "/chinese-raw.m3u" and CHINESE_RAW_M3U.exists()
                else CHINESE_M3U
                if path in ("/chinese.m3u", "/iptv-org-cn.m3u") and CHINESE_M3U.exists()
                else OUTPUT_M3U
            )
            if not target.exists():
                self.send_response(503)
                self.send_header("Content-Type", "text/plain; charset=utf-8")
                self.end_headers()
                self.wfile.write("直播源正在初始化测速，请稍候 30 秒后重试".encode("utf-8"))
                return
            data = target.read_bytes()
            self.send_response(200)
            self.send_header("Content-Type", "application/vnd.apple.mpegurl; charset=utf-8")
            self.send_header("Content-Length", str(len(data)))
            self.send_header("Cache-Control", "no-cache")
            self.end_headers()
            self.wfile.write(data)
        elif path == "/status":
            if STATUS_JSON.exists():
                try:
                    payload = json.loads(STATUS_JSON.read_text(encoding="utf-8"))
                except Exception:
                    payload = {"message": "状态文件解析失败"}
            else:
                payload = {"message": "尚未完成首次测速"}
            payload["is_refreshing"] = is_refreshing
            self._send_json(200, payload)
        elif path == "/refresh":
            self._handle_refresh(parsed.query)
        elif path == "/health":
            self._send_json(200, {"ok": True, "has_playlist": OUTPUT_M3U.exists(), "is_refreshing": is_refreshing})
        else:
            self.send_response(404)
            self.end_headers()


class ThreadingHTTPServer(socketserver.ThreadingMixIn, http.server.HTTPServer):
    daemon_threads = True
    allow_reuse_address = True


def main():
    global last_full_refresh_ts
    DATA_DIR.mkdir(parents=True, exist_ok=True)
    get_state_store()

    # 写入当前 PID，便于运维管理
    try:
        (DATA_DIR / "server.pid").write_text(str(os.getpid()), encoding="utf-8")
    except Exception:
        pass

    # 启动时如果还没有生成过 channels.m3u，或者数据库尚未初始化数据，立即后台执行首次全量采集
    if not OUTPUT_M3U.exists() or get_state_store().count_tracked() == 0:
        logger.info("启动首次全量采集与深度实测...")
        threading.Thread(target=refresh_channels, args=("full",), daemon=True).start()
    else:
        last_full_refresh_ts = OUTPUT_M3U.stat().st_mtime

    threading.Thread(target=scheduler_loop, daemon=True).start()
    threading.Thread(target=udp_discovery_loop, daemon=True).start()

    server = ThreadingHTTPServer((HOST, PORT), IptvHandler)
    logger.info("ChinaTVLive 服务端已启动: http://%s:%d/channels.m3u", HOST, PORT)
    logger.info("状态查看: http://%s:%d/status  |  手动刷新: http://%s:%d/refresh", HOST, PORT, HOST, PORT)
    try:
        server.serve_forever()
    except KeyboardInterrupt:
        logger.info("服务端已停止")


if __name__ == "__main__":
    main()

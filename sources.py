"""Источники транспорта. BuschebSource использует живой публичный источник buscheb.ru.

Важно: getVehiclesMarkers.php отдаёт пустой список anims до тех пор, пока клиент не
получил сессионную cookie PHPSESSID с обычной страницы сайта. Поэтому перед первым
запросом позиций открывается index.php (тело не читаем — страница отдаётся chunked
и может висеть десятки секунд, нужен только Set-Cookie).
"""
import http.cookiejar
import json
import time
import urllib.parse
import urllib.request
from dataclasses import dataclass
from datetime import datetime, timezone

SITE = "https://buscheb.ru/"
BASE = SITE + "php/"
CITY = "cheboksari"
UA = "Mozilla/5.0 (Windows NT 10.0; Win64; x64) AppleWebKit/537.36 (KHTML, like Gecko) Chrome/124.0 Safari/537.36"
TIMEOUT = 60

# Внутренние координаты buscheb -> WGS84
LAT_OFFSET, LAT_SCALE = 3193782.0, 1200000.0
LON_OFFSET, LON_SCALE = 3962591.0, 1800000.0
LAT_MIN, LAT_MAX = 55.0, 57.5
LON_MIN, LON_MAX = 46.0, 48.5


class SourceError(Exception):
    """Источник недоступен или вернул неподдерживаемый формат."""


@dataclass
class Route:
    route_id: str
    name: str


def raw_to_degrees(lat, lon):
    """Переводит внутренние координаты Buscheb в WGS84."""
    lat, lon = float(lat), float(lon)
    if abs(lat) > 1000 or abs(lon) > 1000:
        lat = (lat + LAT_OFFSET) / LAT_SCALE
        lon = (lon + LON_OFFSET) / LON_SCALE
    if not (LAT_MIN <= lat <= LAT_MAX and LON_MIN <= lon <= LON_MAX):
        raise ValueError(f"Координаты вне Чебоксар после преобразования: {lat}, {lon}")
    return lat, lon


class BuschebSource:
    is_demo = False
    name = "buscheb"

    def __init__(self):
        self._routes = []
        self._rids = []
        self._opener = None

    # ------------------------------------------------------------------ сессия

    def _open_session(self):
        jar = http.cookiejar.CookieJar()
        opener = urllib.request.build_opener(urllib.request.HTTPCookieProcessor(jar))
        opener.addheaders = [
            ("User-Agent", UA),
            ("Accept", "application/json, text/plain, */*"),
            ("Accept-Language", "ru-RU,ru;q=0.9"),
            ("Referer", SITE),
        ]
        try:
            # Тело не читаем: нужен только PHPSESSID.
            opener.open(SITE + "index.php", timeout=TIMEOUT).close()
        except Exception as exc:
            raise SourceError(f"Не удалось открыть сессию buscheb: {type(exc).__name__}: {exc}") from exc
        if not any(c.name == "PHPSESSID" for c in jar):
            raise SourceError("Сайт не выдал cookie PHPSESSID")
        self._opener = opener
        return opener

    def _get_json(self, url):
        opener = self._opener or self._open_session()
        try:
            with opener.open(url, timeout=TIMEOUT) as response:
                raw = response.read().decode("utf-8-sig", errors="replace")
            return json.loads(raw) if raw.strip() else None
        except Exception as exc:
            raise SourceError(f"Запрос Buscheb не выполнен: {type(exc).__name__}: {exc}") from exc

    # ------------------------------------------------------------------ данные

    def routes(self):
        data = self._get_json(
            BASE + "getRoutes.php?" + urllib.parse.urlencode(
                {"city": CITY, "info": "12345", "lang": "ru"}
            )
        )
        if not isinstance(data, list):
            raise SourceError("getRoutes.php вернул неожиданный формат (ожидался список)")
        self._routes = data
        self._rids = [str(r.get("id")) for r in data if isinstance(r, dict) and r.get("id") is not None]
        if not self._rids:
            raise SourceError("Buscheb не вернул ни одного маршрута")
        return [
            Route(str(r.get("id")), str(r.get("name") or r.get("num") or r.get("id")))
            for r in data
            if isinstance(r, dict) and r.get("id") is not None
        ]

    def fetch(self):
        if not self._rids:
            self.routes()
        items = self._fetch_once()
        if not items:
            # Пустой ответ при живом источнике почти всегда означает протухшую сессию.
            self._open_session()
            items = self._fetch_once()
        return items

    def _fetch_once(self):
        params = {
            "rids": ",".join(rid + "-0" for rid in self._rids),
            "lat0": str(int(LAT_MIN * LAT_SCALE - LAT_OFFSET)),
            "lng0": str(int(LON_MIN * LON_SCALE - LON_OFFSET)),
            "lat1": str(int(LAT_MAX * LAT_SCALE - LAT_OFFSET)),
            "lng1": str(int(LON_MAX * LON_SCALE - LON_OFFSET)),
            "curk": "0",  # 0 = полный снимок, а не только изменения
            "city": CITY,
            "info": "12345",
            "_": str(int(time.time() * 1000)),
        }
        data = self._get_json(BASE + "getVehiclesMarkers.php?" + urllib.parse.urlencode(params))
        if not isinstance(data, dict) or not isinstance(data.get("anims"), list):
            raise SourceError("getVehiclesMarkers.php вернул ответ без массива anims")
        now = time.time()
        out = []
        for v in data["anims"]:
            try:
                lat, lon = raw_to_degrees(v["lat"], v["lon"])
            except (KeyError, TypeError, ValueError):
                continue
            out.append({
                "vehicle_id": str(v.get("id", v.get("gos_num", "unknown"))),
                "route_id": str(v.get("rid", "")),
                "route_name": str(v.get("rnum", v.get("rid", ""))),
                "latitude": round(lat, 7),
                "longitude": round(lon, 7),
                # dir приходит с мусором за пределами круга (встречались 368 и 436).
                "direction": _normalize_angle(v.get("dir")),
                # speed у источника всегда 1 — показывать его как скорость нельзя.
                "speed": None,
                "registration": str(v.get("gos_num", "")),
                "vehicle_type": str(v.get("rtype", "")),
                "low_floor": str(v.get("low_floor", "0")) == "1",
                "wifi": str(v.get("wifi", "0")) == "1",
                "source_timestamp": _parse_utc_time(v.get("lasttime")) or now,
                "source": "buscheb.ru",
            })
        return out


def _normalize_angle(value):
    try:
        return round(float(value) % 360.0, 1)
    except (TypeError, ValueError):
        return None


def _parse_utc_time(value):
    """lasttime приходит в UTC в формате «ДД.ММ.ГГГГ ЧЧ:ММ:СС»."""
    try:
        return datetime.strptime(value, "%d.%m.%Y %H:%M:%S").replace(tzinfo=timezone.utc).timestamp()
    except (TypeError, ValueError):
        return None


class DemoSource:
    """Оставлен только для разработки интерфейса без сети."""
    is_demo = True
    name = "demo"

    def routes(self):
        return [Route("demo", "Демо (не реальные данные)")]

    def fetch(self):
        return []

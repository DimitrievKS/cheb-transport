package ru.cheb.transport

import org.json.JSONArray
import org.json.JSONObject
import java.net.HttpURLConnection
import java.net.URL
import java.text.SimpleDateFormat
import java.util.Locale
import java.util.TimeZone
import kotlin.math.abs

/** Источник ответил ошибкой или недоступен. */
class SourceException(message: String) : Exception(message)

data class Route(
    val id: String,
    val name: String,
    val type: String,
    val num: String,
    val from: String,
    val to: String,
)

data class Vehicle(
    val id: String,
    val lat: Double,
    val lon: Double,
    val dir: Double?,
    val route: String,
    val type: String,
    val gos: String,
    val ts: Long,
    val lowFloor: Boolean,
    val wifi: Boolean,
    val rid: String,
    val animKey: Long,
    val trail: List<DoubleArray>,
)

data class Station(
    val id: String,
    val name: String,
    val descr: String,
    val lat: Double,
    val lon: Double,
)

/**
 * Клиент buscheb.ru.
 *
 * Главное, что нужно знать про этот источник: `getVehiclesMarkers.php` отдаёт
 * `{"maxk":1,"anims":[]}` до тех пор, пока клиент не получил сессионную cookie
 * PHPSESSID с обычной страницы сайта. Придумать cookie нельзя — сервер проверяет,
 * что сессия настоящая. Поэтому первым делом открываем index.php и запоминаем
 * PHPSESSID, дальше все запросы идут с ней.
 *
 * Тело index.php намеренно не читаем: страница отдаётся chunked и может висеть
 * десятки секунд, а нужен только заголовок Set-Cookie.
 */
class BuschebClient {

    companion object {
        private const val BASE = "https://buscheb.ru/"
        private const val CITY = "cheboksari"
        private const val CONNECT_TIMEOUT_MS = 15_000
        private const val READ_TIMEOUT_MS = 45_000

        private const val UA =
            "Mozilla/5.0 (Linux; Android 13; Pixel 6) AppleWebKit/537.36 " +
                "(KHTML, like Gecko) Chrome/124.0.0.0 Mobile Safari/537.36"

        // Внутренние координаты buscheb -> WGS84.
        // lat = (raw + 3193782) / 1200000, lon = (raw + 3962591) / 1800000
        private const val LAT_OFFSET = 3193782.0
        private const val LAT_SCALE = 1200000.0
        private const val LON_OFFSET = 3962591.0
        private const val LON_SCALE = 1800000.0

        // Рамка Чебоксар: всё, что вне её, считаем битой координатой.
        private const val LAT_MIN = 55.0
        private const val LAT_MAX = 57.5
        private const val LON_MIN = 46.0
        private const val LON_MAX = 48.5

        /** Рамка в тех же внутренних единицах, что понимает сервер. */
        private val BBOX = longArrayOf(
            (LAT_MIN * LAT_SCALE - LAT_OFFSET).toLong(),
            (LON_MIN * LON_SCALE - LON_OFFSET).toLong(),
            (LAT_MAX * LAT_SCALE - LAT_OFFSET).toLong(),
            (LON_MAX * LON_SCALE - LON_OFFSET).toLong(),
        )
    }

    @Volatile
    private var cookie: String? = null

    private val timeFormat = SimpleDateFormat("dd.MM.yyyy HH:mm:ss", Locale.US).apply {
        timeZone = TimeZone.getTimeZone("UTC") // lasttime приходит в UTC, не в московском времени
        isLenient = false
    }

    val hasSession: Boolean get() = cookie != null

    /**
     * Открывает сессию, если её ещё нет (или если предыдущая протухла).
     * Возвращает строку cookie. Бросает SourceException, если сайт не дал сессию.
     */
    @Synchronized
    fun ensureSession(force: Boolean = false): String {
        if (!force && cookie != null) return cookie!!

        var lastProblem = "сайт не выдал PHPSESSID"
        repeat(3) { attempt ->
            try {
                val connection = newConnection(BASE + "index.php", "text/html,application/xhtml+xml")
                try {
                    connection.connect()
                    val session = extractSessionCookie(connection)
                    if (session != null) {
                        cookie = session
                        return session
                    }
                } finally {
                    connection.disconnect()
                }
            } catch (e: Exception) {
                lastProblem = e.message ?: e.javaClass.simpleName
            }
            if (attempt < 2) Thread.sleep(800L * (attempt + 1))
        }
        cookie = null
        throw SourceException("Не удалось открыть сессию на buscheb.ru: $lastProblem")
    }

    fun routes(): List<Route> {
        val body = get("${BASE}php/getRoutes.php?city=$CITY&info=12345&lang=ru")
        val array = try {
            JSONArray(body)
        } catch (e: Exception) {
            throw SourceException("Список маршрутов в неизвестном формате: ${body.take(120)}")
        }
        val out = ArrayList<Route>(array.length())
        for (i in 0 until array.length()) {
            val o = array.optJSONObject(i) ?: continue
            val id = o.optString("id")
            if (id.isEmpty()) continue
            out.add(
                Route(
                    id = id,
                    name = o.optString("name"),
                    type = o.optString("type"),
                    num = o.optString("num"),
                    from = o.optString("fromst"),
                    to = o.optString("tost"),
                )
            )
        }
        if (out.isEmpty()) throw SourceException("Источник вернул пустой список маршрутов")
        return out
    }

    /** Полный снимок позиций по всем маршрутам. */
    fun vehicles(routeIds: List<String>): List<Vehicle> {
        if (routeIds.isEmpty()) throw SourceException("Не переданы маршруты для опроса")
        val rids = routeIds.joinToString(",") { "$it-0" }
        val query = buildString {
            append(BASE).append("php/getVehiclesMarkers.php?")
            append("rids=").append(rids)
            append("&lat0=").append(BBOX[0])
            append("&lng0=").append(BBOX[1])
            append("&lat1=").append(BBOX[2])
            append("&lng1=").append(BBOX[3])
            append("&curk=0") // 0 = полный снимок, а не только изменения
            append("&city=").append(CITY)
            append("&info=12345")
            append("&_=").append(System.currentTimeMillis())
        }
        val body = get(query)
        val root = try {
            JSONObject(body)
        } catch (e: Exception) {
            throw SourceException("Ответ позиций не JSON: ${body.take(120)}")
        }
        val anims = root.optJSONArray("anims")
            ?: throw SourceException("В ответе нет массива anims")
        val out = ArrayList<Vehicle>(anims.length())
        for (i in 0 until anims.length()) {
            val o = anims.optJSONObject(i) ?: continue
            parseVehicle(o)?.let { out.add(it) }
        }
        return out
    }

    fun stations(): List<Station> {
        val body = get("${BASE}php/getStations.php?city=$CITY")
        val array = try {
            JSONArray(body)
        } catch (e: Exception) {
            throw SourceException("Список остановок в неизвестном формате")
        }
        val out = ArrayList<Station>(array.length())
        for (i in 0 until array.length()) {
            val o = array.optJSONObject(i) ?: continue
            val id = o.optString("id")
            if (id.isEmpty()) continue
            // Координаты остановок приходят как градусы * 1e6 (56086332 = 56.086332).
            val lat = o.optDouble("lat", Double.NaN) / 1_000_000.0
            val lon = o.optDouble("lng", Double.NaN) / 1_000_000.0
            if (lat.isNaN() || lon.isNaN()) continue
            if (lat !in LAT_MIN..LAT_MAX || lon !in LON_MIN..LON_MAX) continue
            out.add(
                Station(
                    id = id,
                    name = o.optString("name"),
                    descr = o.optString("descr"),
                    lat = lat,
                    lon = lon,
                )
            )
        }
        return out
    }

    /**
     * Нитка маршрута. Точки приходят как градусы × 1e6.
     *
     * Параметр `type` у источника — это НЕ вид транспорта, а индекс подмаршрута
     * (0 — основной, 1 — дополнительный, так сайт запрашивает трамваи). Если
     * сюда передать букву «Т», сервер молча вернёт пустой массив — на этом
     * первая версия и спотыкалась.
     */
    fun routeShape(routeId: String): List<DoubleArray> {
        for (subroute in intArrayOf(0, 1)) {
            val body = try {
                get("${BASE}php/getRouteNodes.php?city=$CITY&type=$subroute&rid=${encode(routeId)}&info=12345")
            } catch (e: SourceException) {
                ""
            }
            val points = parsePoints(body)
            if (points.isNotEmpty()) return points
        }
        return emptyList()
    }

    /** Прогноз по остановке. Формат ответа источником не документирован. */
    fun forecast(stationId: String): JSONObject {
        val body = get("${BASE}php/getStationForecasts.php?sid=${encode(stationId)}")
        val trimmed = body.trim()
        if (trimmed.isEmpty()) throw SourceException("Источник вернул пустой ответ на прогноз")
        val json = try {
            JSONObject(trimmed)
        } catch (e: Exception) {
            // Источник отвечает обычным текстом ошибки, например «Ошибка соединения:».
            throw SourceException(trimmed.take(200))
        }
        return json
    }

    // ---------------------------------------------------------------- разбор

    private fun parseVehicle(o: JSONObject): Vehicle? {
        val id = o.optString("id")
        if (id.isEmpty()) return null

        val latRaw = o.optDouble("lat", Double.NaN)
        val lonRaw = o.optDouble("lon", Double.NaN)
        if (latRaw.isNaN() || lonRaw.isNaN()) return null

        var lat = latRaw
        var lon = lonRaw
        if (abs(latRaw) > 1000 || abs(lonRaw) > 1000) {
            lat = (latRaw + LAT_OFFSET) / LAT_SCALE
            lon = (lonRaw + LON_OFFSET) / LON_SCALE
        }
        if (lat !in LAT_MIN..LAT_MAX || lon !in LON_MIN..LON_MAX) return null

        // dir приходит с мусором за пределами круга (встречались 368 и 436).
        val dirRaw = o.optDouble("dir", Double.NaN)
        val dir = if (dirRaw.isNaN()) null else ((dirRaw % 360.0) + 360.0) % 360.0

        return Vehicle(
            id = id,
            lat = lat,
            lon = lon,
            dir = dir,
            route = o.optString("rnum"),
            type = o.optString("rtype"),
            gos = o.optString("gos_num"),
            ts = parseSourceTime(o.optString("lasttime")),
            lowFloor = o.optString("low_floor") == "1",
            wifi = o.optString("wifi") == "1",
            rid = o.optString("rid"),
            animKey = o.optLong("anim_key", 0L),
            trail = parseTrail(o.optJSONArray("anim_points")),
        )
    }

    private fun parseTrail(points: JSONArray?): List<DoubleArray> {
        if (points == null || points.length() == 0) return emptyList()
        val parsed = ArrayList<Pair<Double, DoubleArray>>(points.length())
        for (i in 0 until points.length()) {
            val p = points.optJSONObject(i) ?: continue
            val latRaw = p.optDouble("lat", Double.NaN)
            val lonRaw = p.optDouble("lon", Double.NaN)
            if (latRaw.isNaN() || lonRaw.isNaN()) continue
            val lat = (latRaw + LAT_OFFSET) / LAT_SCALE
            val lon = (lonRaw + LON_OFFSET) / LON_SCALE
            if (lat !in LAT_MIN..LAT_MAX || lon !in LON_MIN..LON_MAX) continue
            parsed.add(p.optDouble("percent", 0.0) to doubleArrayOf(lat, lon))
        }
        return parsed.sortedBy { it.first }.map { it.second }
    }

    /** Точки из ответа getRouteNodes / getRouteStations (lat/lon или lng). */
    private fun parsePoints(body: String): List<DoubleArray> {
        val trimmed = body.trim()
        if (trimmed.isEmpty()) return emptyList()
        val array = try {
            JSONArray(trimmed)
        } catch (e: Exception) {
            return emptyList()
        }
        val out = ArrayList<DoubleArray>(array.length())
        for (i in 0 until array.length()) {
            val o = array.optJSONObject(i) ?: continue
            var lat = o.optDouble("lat", Double.NaN)
            var lon = o.optDouble("lon", Double.NaN)
            if (lon.isNaN()) lon = o.optDouble("lng", Double.NaN)
            if (lat.isNaN() || lon.isNaN()) continue
            // В разных ответах координаты то в градусах, то в градусах*1e6.
            if (abs(lat) > 1000) lat /= 1_000_000.0
            if (abs(lon) > 1000) lon /= 1_000_000.0
            if (lat !in LAT_MIN..LAT_MAX || lon !in LON_MIN..LON_MAX) continue
            out.add(doubleArrayOf(lat, lon))
        }
        return out
    }

    private fun parseSourceTime(value: String): Long {
        if (value.isEmpty()) return 0L
        return try {
            synchronized(timeFormat) { timeFormat.parse(value)?.time ?: 0L }
        } catch (e: Exception) {
            0L
        }
    }

    // ------------------------------------------------------------------ HTTP

    private fun get(url: String): String {
        ensureSession()
        var lastError: Exception? = null
        repeat(2) { attempt ->
            val connection = newConnection(url)
            try {
                val body = readBody(connection)
                if (body.isNotEmpty()) return body
                lastError = SourceException("Пустой ответ источника")
            } catch (e: Exception) {
                lastError = e
            } finally {
                connection.disconnect()
            }
            // Пустой ответ часто означает протухшую сессию — пробуем заново.
            if (attempt == 0) {
                ensureSession(force = true)
                Thread.sleep(500)
            }
        }
        throw SourceException(lastError?.message ?: "Источник не ответил")
    }

    private fun newConnection(url: String, accept: String = "application/json, text/plain, */*"): HttpURLConnection {
        val connection = URL(url).openConnection() as HttpURLConnection
        connection.connectTimeout = CONNECT_TIMEOUT_MS
        connection.readTimeout = READ_TIMEOUT_MS
        connection.instanceFollowRedirects = true
        connection.setRequestProperty("User-Agent", UA)
        connection.setRequestProperty("Accept", accept)
        connection.setRequestProperty("Accept-Language", "ru-RU,ru;q=0.9")
        connection.setRequestProperty("Referer", BASE)
        cookie?.let { connection.setRequestProperty("Cookie", it) }
        return connection
    }

    private fun readBody(connection: HttpURLConnection): String {
        val code = connection.responseCode
        val stream = if (code in 200..299) {
            connection.inputStream
        } else {
            connection.errorStream ?: throw SourceException("HTTP $code")
        }
        val text = stream.bufferedReader(Charsets.UTF_8).use { it.readText() }
        if (code !in 200..299) throw SourceException("HTTP $code: ${text.take(160)}")
        return text.trimStart('\uFEFF').trim()
    }

    private fun extractSessionCookie(connection: HttpURLConnection): String? {
        val values = ArrayList<String>()
        connection.headerFields.forEach { (name, list) ->
            if (name != null && name.equals("Set-Cookie", ignoreCase = true)) values.addAll(list)
        }
        for (value in values) {
            // В одном заголовке может быть несколько cookie через запятую.
            value.split(',').forEach { part ->
                val trimmed = part.trim()
                if (trimmed.startsWith("PHPSESSID=")) {
                    val raw = trimmed.substringAfter("PHPSESSID=").substringBefore(';')
                    if (raw.isNotEmpty()) return "PHPSESSID=$raw"
                }
            }
        }
        return null
    }

    private fun encode(value: String): String =
        java.net.URLEncoder.encode(value, "UTF-8")
}

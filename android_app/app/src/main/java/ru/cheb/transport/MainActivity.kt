package ru.cheb.transport

import android.annotation.SuppressLint
import android.app.Activity
import android.content.ClipData
import android.content.ClipboardManager
import android.content.Context
import android.content.pm.ApplicationInfo
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.view.WindowManager
import android.webkit.JavascriptInterface
import android.webkit.WebResourceRequest
import android.webkit.WebResourceResponse
import android.webkit.WebView
import android.widget.Toast
import androidx.webkit.WebViewAssetLoader
import androidx.webkit.WebViewClientCompat
import org.json.JSONArray
import org.json.JSONObject
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean

/**
 * Одно окно с картой. Данные тянет Kotlin напрямую по HTTP, страница только рисует.
 *
 * Раньше здесь было два WebView: скрытый с сайтом buscheb.ru (перехват ответов)
 * и наш поверх него. Скрытый не нужен: сайт отдаёт позиции только при живой
 * сессии PHPSESSID, а её достаточно получить одним запросом к index.php.
 */
class MainActivity : Activity() {

    companion object {
        private const val POLL_MS = 10_000L
        private const val PAGE_URL = "https://appassets.androidplatform.net/assets/index.html"
    }

    private lateinit var web: WebView
    private val ui = Handler(Looper.getMainLooper())
    private val client = BuschebClient()

    private val workers = Executors.newScheduledThreadPool(3)
    private val syncStarted = AtomicBoolean(false)
    private val speeds = SpeedTracker()

    @Volatile
    private var routes: List<Route> = emptyList()

    @Volatile
    private var stationsLoaded = false

    private val log = ArrayDeque<String>()

    @SuppressLint("SetJavaScriptEnabled")
    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        window.addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)

        val debuggable = (applicationInfo.flags and ApplicationInfo.FLAG_DEBUGGABLE) != 0
        WebView.setWebContentsDebuggingEnabled(debuggable)

        web = WebView(this)
        web.setBackgroundColor(0xFFF6F8F7.toInt())
        web.settings.javaScriptEnabled = true
        web.settings.domStorageEnabled = true
        web.settings.userAgentString =
            "Mozilla/5.0 (Linux; Android 13; Pixel 6) AppleWebKit/537.36 " +
                "(KHTML, like Gecko) Chrome/124.0.0.0 Mobile Safari/537.36"
        web.addJavascriptInterface(Bridge(), "Android")

        // Отдаём assets по https://appassets.androidplatform.net/, а не file:// —
        // иначе localStorage и относительные пути ведут себя непредсказуемо.
        val assetLoader = WebViewAssetLoader.Builder()
            .addPathHandler("/assets/", WebViewAssetLoader.AssetsPathHandler(this))
            .build()

        web.webViewClient = object : WebViewClientCompat() {
            override fun shouldInterceptRequest(
                view: WebView,
                request: WebResourceRequest,
            ): WebResourceResponse? = assetLoader.shouldInterceptRequest(request.url)

            override fun onPageFinished(view: WebView, url: String) {
                if (syncStarted.compareAndSet(false, true)) startSync()
            }
        }

        setContentView(web)
        web.loadUrl(PAGE_URL)
    }

    // ------------------------------------------------------------- синхронизация

    private fun startSync() {
        pushStatus(ok = true, error = null, count = 0, note = "Запуск…")

        workers.execute {
            ensureRoutes()
            ensureStations()
        }
        workers.scheduleWithFixedDelay(
            { pollVehicles() }, 0L, POLL_MS, TimeUnit.MILLISECONDS
        )
    }

    @Synchronized
    private fun ensureRoutes() {
        if (routes.isNotEmpty()) return
        try {
            routes = client.routes()
            log("маршрутов: ${routes.size}")
            val array = JSONArray()
            routes.forEach { r ->
                array.put(
                    JSONObject()
                        .put("id", r.id)
                        .put("name", r.name)
                        .put("type", r.type)
                        .put("num", r.num)
                        .put("from", r.from)
                        .put("to", r.to)
                )
            }
            evaluate("window.onRoutes($array)")
        } catch (e: Exception) {
            log("маршруты: ${e.message}")
            pushStatus(ok = false, error = e.message, count = 0, note = "Маршруты не загружены")
        }
    }

    @Synchronized
    private fun ensureStations() {
        if (stationsLoaded) return
        try {
            val list = client.stations()
            stationsLoaded = list.isNotEmpty()
            log("остановок: ${list.size}")
            val array = JSONArray()
            list.forEach { s ->
                array.put(
                    JSONObject()
                        .put("id", s.id)
                        .put("name", s.name)
                        .put("descr", s.descr)
                        .put("lat", s.lat)
                        .put("lon", s.lon)
                )
            }
            evaluate("window.onStations($array)")
        } catch (e: Exception) {
            log("остановки: ${e.message}")
        }
    }

    private fun pollVehicles() {
        if (routes.isEmpty()) ensureRoutes()
        val ids = routes.map { it.id }
        if (ids.isEmpty()) {
            pushStatus(ok = false, error = "Нет списка маршрутов", count = 0, note = "Опрос невозможен")
            return
        }

        val startedAt = System.currentTimeMillis()
        try {
            var vehicles = client.vehicles(ids)
            if (vehicles.isEmpty()) {
                // Пусто при живом источнике почти всегда = протухла сессия.
                client.ensureSession(force = true)
                vehicles = client.vehicles(ids)
            }
            val elapsed = System.currentTimeMillis() - startedAt
            val array = JSONArray()
            var speedSum = 0.0
            var speedCount = 0
            vehicles.forEach { v ->
                val trail = JSONArray()
                v.trail.forEach { p -> trail.put(JSONArray().put(p[0]).put(p[1])) }
                val speed = speeds.update(v.id, v.lat, v.lon, v.ts)
                speed.avgKmh?.let { speedSum += it; speedCount++ }
                array.put(
                    JSONObject()
                        .put("id", v.id)
                        .put("lat", v.lat)
                        .put("lon", v.lon)
                        .put("dir", v.dir ?: JSONObject.NULL)
                        .put("route", v.route)
                        .put("type", v.type)
                        .put("gos", v.gos)
                        .put("ts", v.ts)
                        .put("low", v.lowFloor)
                        .put("wifi", v.wifi)
                        .put("rid", v.rid)
                        .put("trail", trail)
                        .put("avg", speed.avgKmh ?: JSONObject.NULL)
                        .put("now", speed.lastKmh ?: JSONObject.NULL)
                        .put("avgSec", speed.windowSeconds)
                )
            }
            evaluate("window.onVehicles($array)")
            val cityAvg = if (speedCount > 0) speedSum / speedCount else null
            pushStatus(
                ok = true, error = null, count = vehicles.size,
                note = "опрос ${elapsed} мс", avgCity = cityAvg, avgCars = speedCount,
            )
            if (vehicles.isEmpty()) log("источник вернул 0 машин — проверьте сессию")
        } catch (e: Exception) {
            log("опрос: ${e.message}")
            pushStatus(ok = false, error = e.message, count = 0, note = "Ошибка опроса")
        }
    }

    private fun pushStatus(
        ok: Boolean,
        error: String?,
        count: Int,
        note: String,
        avgCity: Double? = null,
        avgCars: Int = 0,
    ) {
        val status = JSONObject()
            .put("ok", ok)
            .put("error", error ?: JSONObject.NULL)
            .put("count", count)
            .put("note", note)
            .put("avgCity", avgCity ?: JSONObject.NULL)
            .put("avgCars", avgCars)
            .put("session", client.hasSession)
            .put("pollMs", POLL_MS)
            .put("at", System.currentTimeMillis())
            .put("log", synchronized(log) { log.joinToString(" · ") })
        evaluate("window.onStatus($status)")
    }

    private fun evaluate(script: String) {
        ui.post { web.evaluateJavascript(script, null) }
    }

    private fun log(message: String) {
        synchronized(log) {
            log.addLast(message)
            while (log.size > 5) log.removeFirst()
        }
    }

    // ------------------------------------------------------------------ мост

    inner class Bridge {
        @JavascriptInterface
        fun copyDiagnostics(text: String) {
            ui.post {
                val clipboard = getSystemService(Context.CLIPBOARD_SERVICE) as ClipboardManager
                clipboard.setPrimaryClip(ClipData.newPlainText("Диагностика транспорта", text))
                Toast.makeText(this@MainActivity, "Диагностика скопирована", Toast.LENGTH_SHORT).show()
            }
        }

        @JavascriptInterface
        fun refreshNow() {
            workers.execute { pollVehicles() }
        }

        /** Нитка маршрута: точки приходят как градусы × 1e6. */
        @JavascriptInterface
        fun requestRouteShape(routeId: String) {
            workers.execute {
                try {
                    val points = client.routeShape(routeId)
                    val array = JSONArray()
                    points.forEach { p -> array.put(JSONArray().put(p[0]).put(p[1])) }
                    evaluate(
                        "window.onRouteShape(${JSONObject().put("id", routeId).put("points", array)})"
                    )
                } catch (e: Exception) {
                    val empty = JSONArray()
                    evaluate(
                        "window.onRouteShape(${JSONObject().put("id", routeId).put("points", empty).put("error", e.message ?: "ошибка")})"
                    )
                }
            }
        }

        @JavascriptInterface
        fun requestForecast(stationId: String) {
            workers.execute {
                try {
                    val payload = client.forecast(stationId)
                    evaluate(
                        "window.onForecast(${JSONObject().put("id", stationId).put("ok", true).put("data", payload)})"
                    )
                } catch (e: Exception) {
                    evaluate(
                        "window.onForecast(${JSONObject().put("id", stationId).put("ok", false).put("error", e.message ?: "нет ответа")})"
                    )
                }
            }
        }
    }

    override fun onDestroy() {
        workers.shutdownNow()
        ui.removeCallbacksAndMessages(null)
        if (::web.isInitialized) {
            web.removeJavascriptInterface("Android")
            web.destroy()
        }
        super.onDestroy()
    }
}

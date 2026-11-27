package ru.cheb.transport

import kotlin.math.asin
import kotlin.math.cos
import kotlin.math.min
import kotlin.math.sin
import kotlin.math.sqrt

/**
 * Средняя скорость по позициям.
 *
 * Поле `speed` у источника бесполезно: там всегда 1 (проверено на всех машинах
 * в срезе). Поэтому скорость считаем сами — по расстоянию между соседними
 * замерами одной и той же машины. Время берём из `lasttime` источника, а не из
 * часов телефона: один и тот же замер может прийти дважды, и тогда dt = 0.
 */
class SpeedTracker(
    private val windowMs: Long = 3 * 60_000L,
    private val minDtMs: Long = 5_000L,
    private val maxSpeedKmh: Double = 120.0,
) {
    private class Fix(val lat: Double, val lon: Double, val ts: Long)
    private class Segment(val meters: Double, val ms: Long, val ts: Long)

    private val lastFix = HashMap<String, Fix>()
    private val segments = HashMap<String, ArrayDeque<Segment>>()

    /** avgKmh — средняя за окно, lastKmh — по последнему участку, windowSeconds — сколько всего набрано. */
    data class Result(val avgKmh: Double?, val lastKmh: Double?, val windowSeconds: Int)

    fun update(id: String, lat: Double, lon: Double, ts: Long): Result {
        if (ts <= 0L) return snapshot(id)

        val previous = lastFix[id]
        lastFix[id] = Fix(lat, lon, ts)
        if (previous == null) return snapshot(id)

        val dt = ts - previous.ts
        if (dt < minDtMs) return snapshot(id)

        // Долгий разрыв (машина пропадала из выдачи) — старая история больше не актуальна.
        if (dt > 15 * 60_000L) {
            segments.remove(id)
            return snapshot(id)
        }

        val meters = distanceMeters(previous.lat, previous.lon, lat, lon)
        val kmh = meters / dt * 3600.0  // м/мс -> км/ч
        if (kmh > maxSpeedKmh) return snapshot(id) // скачок GPS, а не движение

        val queue = segments.getOrPut(id) { ArrayDeque() }
        queue.addLast(Segment(meters, dt, ts))
        while (queue.isNotEmpty() && ts - queue.first().ts > windowMs) queue.removeFirst()
        while (queue.size > 40) queue.removeFirst()
        return snapshot(id)
    }

    private fun snapshot(id: String): Result {
        val queue = segments[id] ?: return Result(null, null, 0)
        if (queue.isEmpty()) return Result(null, null, 0)

        // Медиана скоростей участков: один кривой замер не должен тянуть среднее.
        val speeds = queue.map { it.meters / it.ms * 3600.0 }.sorted()
        val median = speeds[speeds.size / 2]

        var meters = 0.0
        var ms = 0L
        var recentMeters = 0.0
        var recentMs = 0L
        var lastKmh: Double? = null
        val newest = queue.last().ts

        for (segment in queue) {
            val kmh = segment.meters / segment.ms * 3600.0
            // Выброс — заметно быстрее медианы окна. Стоящую машину (медиана ~0) не трогаем.
            if (median >= 5.0 && kmh > median * 3.0 + 10.0) continue
            meters += segment.meters
            ms += segment.ms
            lastKmh = kmh
            if (newest - segment.ts <= 60_000L) {
                recentMeters += segment.meters
                recentMs += segment.ms
            }
        }

        // Меньше 20 секунд наблюдений — это ещё не средняя, а случайность.
        val avg = if (ms >= 20_000L) meters / ms * 3600.0 else null
        // «Сейчас» — средняя за последнюю минуту, а не по одному короткому участку: устойчивее.
        val now = if (recentMs >= 15_000L) recentMeters / recentMs * 3600.0 else lastKmh
        return Result(avg, now, (ms / 1000).toInt())
    }

    companion object {
        fun distanceMeters(lat1: Double, lon1: Double, lat2: Double, lon2: Double): Double {
            val radius = 6_371_000.0
            val dLat = Math.toRadians(lat2 - lat1)
            val dLon = Math.toRadians(lon2 - lon1)
            val a = sin(dLat / 2) * sin(dLat / 2) +
                cos(Math.toRadians(lat1)) * cos(Math.toRadians(lat2)) * sin(dLon / 2) * sin(dLon / 2)
            return 2 * radius * asin(min(1.0, sqrt(a)))
        }
    }
}

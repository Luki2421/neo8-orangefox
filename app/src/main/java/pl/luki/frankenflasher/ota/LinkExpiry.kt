package pl.luki.frankenflasher.ota

import pl.luki.frankenflasher.tr
import java.time.Instant
import java.time.LocalDateTime
import java.time.ZoneId
import java.time.ZoneOffset
import java.time.format.DateTimeFormatter

/**
 * Waznosc podpisanego linku z jego parametrow (bez pytania serwera): S3/OSS/OBS/KS3 (Expires), SigV4
 * (X-Amz-Date + X-Amz-Expires), Google, OSS V4, Tencent COS (q-sign-time), CloudFront (Policy), Azure (se),
 * Qiniu i inne (e, expire, exp, deadline...).
 */
object LinkExpiry {
    private fun decode(s: String) = try { java.net.URLDecoder.decode(s, "UTF-8") } catch (_: Exception) { s }

    private fun params(url: String): Map<String, String> {
        val q = try { java.net.URI(url.replace(" ", "%20")).rawQuery } catch (_: Exception) { url.substringAfter('?', "") } ?: return emptyMap()
        val p = HashMap<String, String>()
        for (kv in q.split('&')) {
            val i = kv.indexOf('=')
            if (i <= 0) continue
            p.putIfAbsent(decode(kv.substring(0, i)).lowercase(), decode(kv.substring(i + 1)))
        }
        return p
    }

    /** Czas wygasniecia (ms od epoki) albo null, gdy link nie ma znanego parametru waznosci. */
    fun of(url: String, now: Long = System.currentTimeMillis()): Long? {
        val p = params(url)
        if (p.isEmpty()) return null
        fun plausible(ms: Long) = ms in (now - 400L * 86_400_000)..(now + 3650L * 86_400_000)
        fun epoch(v: String?): Long? = v?.trim()?.toLongOrNull()?.let { if (it > 100_000_000_000L) it else it * 1000 }?.takeIf(::plausible)
        fun stamp(date: String?, secs: String?): Long? {
            val d = date?.trim() ?: return null
            val s = secs?.trim()?.toLongOrNull() ?: return null
            return try {
                LocalDateTime.parse(d, DateTimeFormatter.ofPattern("yyyyMMdd'T'HHmmss'Z'")).toInstant(ZoneOffset.UTC).toEpochMilli() + s * 1000
            } catch (_: Exception) { null }?.takeIf(::plausible)
        }
        stamp(p["x-amz-date"], p["x-amz-expires"])?.let { return it }
        stamp(p["x-goog-date"], p["x-goog-expires"])?.let { return it }
        stamp(p["x-oss-date"], p["x-oss-expires"])?.let { return it }
        epoch(p["expires"])?.let { return it }
        (p["q-sign-time"] ?: p["q-key-time"])?.substringAfter(';', "")?.let(::epoch)?.let { return it }
        p["sign"]?.let { Regex("q-(?:sign|key)-time=\\d+;(\\d+)").find(decode(it))?.groupValues?.get(1) }?.let(::epoch)?.let { return it }
        p["policy"]?.let { pol ->
            try {
                val json = String(java.util.Base64.getDecoder().decode(pol.replace('-', '+').replace('_', '=').replace('~', '/')))
                Regex("\"AWS:EpochTime\"\\s*:\\s*(\\d+)").findAll(json).map { it.groupValues[1] }.lastOrNull()
            } catch (_: Exception) { null }
        }?.let(::epoch)?.let { return it }
        p["se"]?.let { try { Instant.parse(if (it.endsWith("Z")) it else it + "Z").toEpochMilli() } catch (_: Exception) { null } }?.takeIf(::plausible)?.let { return it }
        for (k in listOf("e", "expire", "expiry", "exp", "deadline", "expiration", "expire_time", "expiretime", "expires_at", "validto"))
            epoch(p[k])?.let { return it }
        return null
    }

    /** Godzina (z data, gdy to nie dzis) w strefie telefonu. */
    fun time(ms: Long, now: Long = System.currentTimeMillis()): String {
        val z = ZoneId.systemDefault()
        val t = Instant.ofEpochMilli(ms).atZone(z)
        return t.format(DateTimeFormatter.ofPattern(if (t.toLocalDate() == Instant.ofEpochMilli(now).atZone(z).toLocalDate()) "HH:mm" else "dd.MM HH:mm"))
    }

    private fun span(ms: Long): String {
        val m = ms / 60_000
        return when {
            m < 1 -> tr("<1 min", "<1 min", "<1 мин")
            m < 60 -> tr("$m min", "$m min", "$m мин")
            m < 48 * 60 -> tr("${m / 60} h ${m % 60} min", "${m / 60} h ${m % 60} min", "${m / 60} ч ${m % 60} мин")
            else -> tr("${m / 1440} dni", "${m / 1440} days", "${m / 1440} дн.")
        }
    }

    /** "wazny do 14:20 (jeszcze 41 min)" albo "wygasl o 12:05 (1 h 34 min temu)". */
    fun describe(ms: Long, now: Long = System.currentTimeMillis()): String =
        if (ms > now) tr("wazny do ${time(ms, now)} (jeszcze ${span(ms - now)})", "valid until ${time(ms, now)} (${span(ms - now)} left)", "действует до ${time(ms, now)} (ещё ${span(ms - now)})")
        else tr("wygasl o ${time(ms, now)} (${span(now - ms)} temu)", "expired at ${time(ms, now)} (${span(now - ms)} ago)", "истекла в ${time(ms, now)} (${span(now - ms)} назад)")
}

package com.tk.quicksearch

import android.content.Context
import com.tk.quicksearch.tools.aiTools.CurrencyConversionIntentParser
import com.tk.quicksearch.tools.aiTools.WeatherIntentParser
import org.json.JSONObject
import java.io.BufferedReader
import java.io.InputStreamReader
import java.math.BigDecimal
import java.math.RoundingMode
import java.net.HttpURLConnection
import java.net.URL
import java.net.URLEncoder
import java.text.SimpleDateFormat
import java.time.ZoneId
import java.time.ZonedDateTime
import java.time.format.DateTimeFormatter
import java.util.Date
import java.util.Locale

/**
 * v7.33: 上游 CurrencyConversionIntentParser / CurrencyConverterHandler / WeatherIntentParser /
 * WeatherHandler / ColorVisualizerParser 的轻量本地移植 + 世界时钟。
 * 汇率与天气走公开 HTTP（无 API key、零模型 token），均带本地缓存与短超时；不触碰任何缓存红线。
 */
object QuickSearchToolsExtra {

    private const val FX_URL = "https://cdn.jsdelivr.net/npm/@fawazahmed0/currency-api@latest/v1/currencies/eur.json"
    private const val FX_MIRROR = "https://latest.currency-api.pages.dev/v1/currencies/eur.json"
    private const val FX_PREF = "lumetro_qs_fx"
    private const val FX_CACHE_MS = 4 * 60 * 60 * 1000L
    private const val WEATHER_PREF = "lumetro_qs_weather"
    private const val WEATHER_CACHE_MS = 10 * 60 * 1000L
    private const val HTTP_TIMEOUT = 2500

    private val CN_CURRENCY = mapOf(
        "美元" to "USD", "人民币" to "CNY", "元" to "CNY", "欧元" to "EUR", "日元" to "JPY",
        "英镑" to "GBP", "港币" to "HKD", "港元" to "HKD", "韩元" to "KRW", "澳元" to "AUD",
        "加元" to "CAD", "新加坡元" to "SGD", "新元" to "SGD", "卢布" to "RUB", "泰铢" to "THB",
        "印度卢比" to "INR", "瑞士法郎" to "CHF", "新西兰元" to "NZD", "台币" to "TWD",
    )
    private val CN_CURRENCY_NAME = mapOf(
        "USD" to "美元", "CNY" to "人民币", "EUR" to "欧元", "JPY" to "日元", "GBP" to "英镑",
        "HKD" to "港币", "KRW" to "韩元", "AUD" to "澳元", "CAD" to "加元", "SGD" to "新加坡元",
        "RUB" to "卢布", "THB" to "泰铢", "INR" to "印度卢比", "CHF" to "瑞士法郎",
        "NZD" to "新西兰元", "TWD" to "新台币",
    )
    private val FALLBACK_EUR_RATES = mapOf(
        "eur" to 1.0, "usd" to 1.08, "cny" to 7.80, "jpy" to 165.0, "gbp" to 0.85,
        "hkd" to 8.42, "krw" to 1450.0, "aud" to 1.65, "cad" to 1.48, "sgd" to 1.45,
        "rub" to 98.0, "thb" to 38.0, "inr" to 90.0, "chf" to 0.94, "nzd" to 1.80, "twd" to 34.5,
    )

    private val CITY_ZONES = linkedMapOf(
        "北京" to "Asia/Shanghai", "上海" to "Asia/Shanghai", "深圳" to "Asia/Shanghai",
        "广州" to "Asia/Shanghai", "中国香港" to "Asia/Hong_Kong", "香港" to "Asia/Hong_Kong",
        "中国澳门" to "Asia/Macau", "澳门" to "Asia/Macau", "中国台北" to "Asia/Taipei",
        "台北" to "Asia/Taipei", "东京" to "Asia/Tokyo", "首尔" to "Asia/Seoul",
        "新加坡" to "Asia/Singapore", "曼谷" to "Asia/Bangkok", "迪拜" to "Asia/Dubai",
        "莫斯科" to "Europe/Moscow", "伦敦" to "Europe/London", "巴黎" to "Europe/Paris",
        "柏林" to "Europe/Berlin", "纽约" to "America/New_York", "洛杉矶" to "America/Los_Angeles",
        "旧金山" to "America/Los_Angeles", "芝加哥" to "America/Chicago", "悉尼" to "Australia/Sydney",
    )
    private val EN_ZONES = linkedMapOf(
        "tokyo" to "Asia/Tokyo", "seoul" to "Asia/Seoul", "london" to "Europe/London",
        "paris" to "Europe/Paris", "berlin" to "Europe/Berlin", "new york" to "America/New_York",
        "los angeles" to "America/Los_Angeles", "san francisco" to "America/Los_Angeles",
        "sydney" to "Australia/Sydney", "singapore" to "Asia/Singapore", "dubai" to "Asia/Dubai",
        "moscow" to "Europe/Moscow", "beijing" to "Asia/Shanghai", "shanghai" to "Asia/Shanghai",
    )
    private val WMO = mapOf(
        0 to "晴", 1 to "多云转晴", 2 to "局部多云", 3 to "阴", 45 to "雾", 48 to "冻雾",
        51 to "小毛毛雨", 53 to "毛毛雨", 55 to "大毛毛雨", 61 to "小雨", 63 to "中雨", 65 to "大雨",
        71 to "小雪", 73 to "中雪", 75 to "大雪", 80 to "阵雨", 81 to "强阵雨", 82 to "暴雨",
        85 to "阵雪", 86 to "强阵雪", 95 to "雷阵雨", 96 to "雷阵雨伴冰雹", 99 to "强雷暴冰雹",
    )

    private val hexPattern = Regex("^#?([0-9a-fA-F]{6})$")
    private val rgbPattern = Regex("""^rgb\s*\(\s*(\d{1,3})\s*,\s*(\d{1,3})\s*,\s*(\d{1,3})\s*\)$""", RegexOption.IGNORE_CASE)
    private val cnCurrencyPattern = Regex(
        """(\d+(?:[.,]\d+)?)\s*(美元|人民币|欧元|日元|英镑|港币|港元|韩元|澳元|加元|新加坡元|新元|卢布|泰铢|印度卢比|瑞士法郎|新西兰元|台币|元)\s*(?:兑|换|到|转|to|in|=)\s*(\d+(?:[.,]\d+)?)\s*(美元|人民币|欧元|日元|英镑|港币|港元|韩元|澳元|加元|新加坡元|新元|卢布|泰铢|印度卢比|瑞士法郎|新西兰元|台币|元)|""" +
            """(\d+(?:[.,]\d+)?)\s*(美元|人民币|欧元|日元|英镑|港币|港元|韩元|澳元|加元|新加坡元|新元|卢布|泰铢|印度卢比|瑞士法郎|新西兰元|台币|元)\s*(?:兑|换|成|为|是多少)""",
        RegexOption.IGNORE_CASE,
    )

    /** 返回即时工具扩展行（汇率 / 天气 / 世界时钟 / 颜色），全部走 copy: 动作。 */
    @JvmStatic
    fun query(context: Context, raw: String): List<QuickSearchBridge.Row> {
        val q = raw.trim()
        if (q.isEmpty()) return emptyList()
        val out = ArrayList<QuickSearchBridge.Row>(4)
        runCatching { currency(context, q)?.let(out::add) }
        runCatching { weather(context, q)?.let(out::add) }
        runCatching { worldClock(q)?.let(out::add) }
        runCatching { color(q)?.let(out::add) }
        return out
    }

    // ---------- 汇率 ----------

    private fun currency(context: Context, q: String): QuickSearchBridge.Row? {
        val confirmed = runCatching {
            val cn = cnCurrencyPattern.matchEntire(q)
            if (cn != null) {
                val amount = (cn.groupValues[1].ifBlank { cn.groupValues[6] }).replace(',', '.')
                val from = CN_CURRENCY[cn.groupValues[2].ifBlank { cn.groupValues[7] }] ?: return null
                val to = (if (cn.groupValues[3].isNotBlank()) CN_CURRENCY[cn.groupValues[4]] else "CNY")
                    ?: return null
                if (from == to) return null
                com.tk.quicksearch.tools.aiTools.ConfirmedCurrencyQuery(amount, from, to, q)
            } else if (CurrencyConversionIntentParser.isCandidate(q)) {
                CurrencyConversionIntentParser.parseConfirmed(q)
            } else null
        }.getOrNull() ?: return null

        val rates = loadRates(context)
        val fromRate = rates[confirmed.fromCurrency.lowercase()] ?: return null
        val toRate = rates[confirmed.toCurrency.lowercase()] ?: return null
        val amount = confirmed.amount.toBigDecimalOrNull() ?: return null
        val value = amount.multiply(toRate.toBigDecimal(), java.math.MathContext(16, RoundingMode.HALF_UP))
            .divide(fromRate.toBigDecimal(), java.math.MathContext(16, RoundingMode.HALF_UP))
            .setScale(4, RoundingMode.HALF_UP).stripTrailingZeros().toPlainString()
        val fromName = CN_CURRENCY_NAME[confirmed.fromCurrency] ?: confirmed.fromCurrency
        val toName = CN_CURRENCY_NAME[confirmed.toCurrency] ?: confirmed.toCurrency
        val result = "$value $toName"
        return QuickSearchBridge.Row(
            "TOOL", "≈ $result",
            "汇率换算：$amount $fromName → $toName · 缓存参考汇率",
            "copy:$result", 9988,
        )
    }

    private fun loadRates(context: Context): Map<String, Double> {
        val sp = context.getSharedPreferences(FX_PREF, Context.MODE_PRIVATE)
        val fetched = sp.getLong("fetched", 0L)
        val cached = sp.getString("rates", null)
        if (cached != null && System.currentTimeMillis() - fetched < FX_CACHE_MS) {
            val parsed = runCatching { JSONObject(cached).getJSONObject("eur") }.getOrNull()
            if (parsed != null) return parsed.keys().asSequence().associate { it to parsed.optDouble(it, 0.0) }
        }
        for (url in listOf(FX_URL, FX_MIRROR)) {
            val body = httpGet(url) ?: continue
            val eur = runCatching { JSONObject(body).getJSONObject("eur") }.getOrNull() ?: continue
            val map = eur.keys().asSequence().associate { it to eur.optDouble(it, 0.0) }
            if (map.size > 20) {
                sp.edit().putString("rates", eur.toString()).putLong("fetched", System.currentTimeMillis()).apply()
                return map
            }
        }
        // 断网时回退最近一次快照，再回退内置基准汇率
        if (cached != null) {
            val parsed = runCatching { JSONObject(cached).getJSONObject("eur") }.getOrNull()
            if (parsed != null) return parsed.keys().asSequence().associate { it to parsed.optDouble(it, 0.0) }
        }
        return FALLBACK_EUR_RATES
    }

    // ---------- 天气 ----------

    private fun weather(context: Context, q: String): QuickSearchBridge.Row? {
        val cn = Regex("""^(.+?)(?:的)?天气(?:怎么样|如何|预报)?$""").matchEntire(q)
        val en = if (cn == null && WeatherIntentParser.isCandidate(q)) WeatherIntentParser.parseConfirmed(q) else null
        val location = cn?.groupValues?.get(1)?.trim()?.ifBlank { null }
            ?: en?.requestedLocation?.trim()?.ifBlank { null } ?: return null
        val sp = context.getSharedPreferences(WEATHER_PREF, Context.MODE_PRIVATE)
        val cacheKey = location.lowercase(Locale.ROOT)
        val cached = sp.getString(cacheKey, null)
        val ts = sp.getLong(cacheKey + "_t", 0L)
        val data = if (cached != null && System.currentTimeMillis() - ts < WEATHER_CACHE_MS) {
            runCatching { JSONObject(cached) }.getOrNull()
        } else fetchWeather(location)?.also { obj ->
            sp.edit().putString(cacheKey, obj.toString()).putLong(cacheKey + "_t", System.currentTimeMillis()).apply()
        }
        val cur = data?.optJSONObject("current") ?: return null
        val temp = cur.optDouble("temperature_2m", Double.NaN)
        if (temp.isNaN()) return null
        val code = cur.optInt("weather_code", -1)
        val cond = WMO[code] ?: "未知天气"
        val apparent = cur.optDouble("apparent_temperature", Double.NaN)
        val wind = cur.optDouble("wind_speed_10m", Double.NaN)
        val place = data.optString("place", location)
        val title = "$place · ${temp.toInt()}°C $cond"
        val parts = ArrayList<String>()
        if (!apparent.isNaN()) parts.add("体感 ${apparent.toInt()}°C")
        if (!wind.isNaN()) parts.add("风速 ${wind.toInt()} km/h")
        parts.add("Open-Meteo")
        return QuickSearchBridge.Row("TOOL", title, parts.joinToString(" · "), "copy:$title", 9985)
    }

    private fun fetchWeather(location: String): JSONObject? {
        val geoUrl = "https://geocoding-api.open-meteo.com/v1/search?name=" +
            URLEncoder.encode(location, "UTF-8") + "&count=1&language=zh&format=json"
        val geo = httpGet(geoUrl) ?: return null
        val first = runCatching { JSONObject(geo).getJSONArray("results").getJSONObject(0) }.getOrNull() ?: return null
        val lat = first.optDouble("latitude", Double.NaN)
        val lon = first.optDouble("longitude", Double.NaN)
        if (lat.isNaN() || lon.isNaN()) return null
        val place = first.optString("name", location)
        val forecastUrl = "https://api.open-meteo.com/v1/forecast?latitude=$lat&longitude=$lon" +
            "&current=temperature_2m,apparent_temperature,weather_code,wind_speed_10m&timezone=auto"
        val body = httpGet(forecastUrl) ?: return null
        val obj = runCatching { JSONObject(body) }.getOrNull() ?: return null
        obj.put("place", place)
        return obj
    }

    private fun httpGet(url: String): String? = runCatching {
        val conn = URL(url).openConnection() as HttpURLConnection
        conn.connectTimeout = HTTP_TIMEOUT
        conn.readTimeout = HTTP_TIMEOUT
        conn.requestMethod = "GET"
        conn.setRequestProperty("User-Agent", "LumetroQuickSearch/1.0")
        conn.inputStream.use { stream ->
            BufferedReader(InputStreamReader(stream, Charsets.UTF_8)).use { it.readText() }
        }
    }.getOrNull()

    // ---------- 世界时钟 ----------

    private fun worldClock(q: String): QuickSearchBridge.Row? {
        val lower = q.lowercase(Locale.ROOT)
        val zone: String
        val city: String
        val clockPattern = Regex("""^(.+?)(?:的)?(?:时间|几点|现在几点)$""")
        val cnMatch = clockPattern.matchEntire(q)
        val enMatch = Regex("""^time(?:\s+in)?\s+(.+)$""", RegexOption.IGNORE_CASE).matchEntire(q)
        when {
            q == "世界时钟" || q == "world clock" -> {
                val now = ZonedDateTime.now(ZoneId.of("Asia/Shanghai"))
                val sb = StringBuilder("北京 ${now.format(DateTimeFormatter.ofPattern("HH:mm"))}")
                for (name in listOf("东京", "伦敦", "纽约", "悉尼")) {
                    val z = ZonedDateTime.now(ZoneId.of(CITY_ZONES[name]!!))
                    sb.append(" · $name ${z.format(DateTimeFormatter.ofPattern("HH:mm"))}")
                }
                return QuickSearchBridge.Row("TOOL", "世界时钟", sb.toString(), "copy:$sb", 9970)
            }
            cnMatch != null -> {
                val key = cnMatch.groupValues[1].trim()
                city = key
                zone = CITY_ZONES[key] ?: return null
            }
            enMatch != null -> {
                val key = enMatch.groupValues[1].trim().lowercase(Locale.ROOT)
                city = key
                zone = EN_ZONES[key] ?: return null
            }
            else -> return null
        }
        val now = ZonedDateTime.now(ZoneId.of(zone))
        val fmt = DateTimeFormatter.ofPattern("HH:mm EEEE", Locale.CHINA)
        val time = now.format(fmt)
        val result = "$city · $time"
        return QuickSearchBridge.Row("TOOL", result, "世界时钟 · 本地时区计算", "copy:$result", 9975)
    }

    // ---------- 颜色可视化 ----------

    private fun color(q: String): QuickSearchBridge.Row? {
        val query = q.removePrefix("颜色 ").removePrefix("color ").trim()
        val rgb = if (query.firstOrNull() == '#') {
            val hex = hexPattern.matchEntire(query)?.groupValues?.get(1) ?: return null
            intArrayOf(
                hex.substring(0, 2).toInt(16),
                hex.substring(2, 4).toInt(16),
                hex.substring(4, 6).toInt(16),
            )
        } else if (query.startsWith("rgb", ignoreCase = true)) {
            val m = rgbPattern.matchEntire(query) ?: return null
            val c = (1..3).map { m.groupValues[it].toIntOrNull() ?: return null }
            if (c.any { it !in 0..255 }) return null
            intArrayOf(c[0], c[1], c[2])
        } else return null
        val hex = "#%02X%02X%02X".format(rgb[0], rgb[1], rgb[2])
        val hsl = rgbToHsl(rgb[0], rgb[1], rgb[2])
        val title = "$hex · RGB(${rgb[0]}, ${rgb[1]}, ${rgb[2]})"
        val sub = "颜色可视化 · HSL(${hsl[0]}°, ${hsl[1]}%, ${hsl[2]}%)"
        return QuickSearchBridge.Row("TOOL", title, sub, "copy:$hex", 9978)
    }

    private fun rgbToHsl(r: Int, g: Int, b: Int): IntArray {
        val rf = r / 255.0; val gf = g / 255.0; val bf = b / 255.0
        val max = maxOf(rf, gf, bf); val min = minOf(rf, gf, bf)
        val l = (max + min) / 2.0
        val d = max - min
        if (d == 0.0) return intArrayOf(0, 0, (l * 100).toInt())
        val s = if (l > 0.5) d / (2 - max - min) else d / (max + min)
        val h = when (max) {
            rf -> ((gf - bf) / d + if (gf < bf) 6 else 0) / 6.0
            gf -> ((bf - rf) / d + 2) / 6.0
            else -> ((rf - gf) / d + 4) / 6.0
        }
        return intArrayOf((h * 360).toInt(), (s * 100).toInt(), (l * 100).toInt())
    }
}

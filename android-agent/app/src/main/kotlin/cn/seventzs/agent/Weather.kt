package cn.seventzs.agent

import android.content.Context
import androidx.core.net.toUri
import android.os.CancellationSignal
import kotlinx.coroutines.*
import okhttp3.*
import okhttp3.HttpUrl.Companion.toHttpUrl
import org.json.JSONObject
import java.io.IOException
import java.time.*
import kotlin.coroutines.resume
import kotlin.coroutines.resumeWithException

enum class Rain { YES, NO, UNKNOWN }
data class Forecast(val provider: String, val summary: String, val rain: Rain)

internal fun classify(provider: String, text: String): Forecast {
    val value = text.trim()
    val dry = Regex("(?:晴|多云|阴|雾|霾|雪|小雪|大雪|中雪|阵雪|浮尘|扬沙|无雨|没有雨|不下雨|无降雨)")
    val wet = Regex("(?:雷阵雨伴有冰雹|雷阵雨|阵雨|雨夹雪|冻雨|降雨|有雨|小雨|中雨|大雨|暴雨|大暴雨|特大暴雨|毛毛雨|雨)")
    val parts = value.split(Regex("转|间|到|至|[、，,]"))
    val status = when {
        parts.any { wet.matches(it) } -> Rain.YES
        parts.all { dry.matches(it) } -> Rain.NO
        else -> Rain.UNKNOWN
    }
    return Forecast(provider,value.ifBlank { "预报未知" },status)
}

internal suspend fun fetchJson(endpoint: String, params: Map<String,String>): JSONObject {
    val url = endpoint.toHttpUrl().newBuilder().apply {
        params.forEach { (k,v) -> addQueryParameter(k, v) }
    }.build()
    val call = network.newCall(Request.Builder().url(url).build())
    val raw = suspendCancellableCoroutine<String> { cont ->
        cont.invokeOnCancellation { call.cancel() }
        call.enqueue(object: Callback {
            override fun onFailure(call: Call, e: IOException) { cont.resumeWithException(e) }
            override fun onResponse(call: Call, response: Response) {
                try {
                    response.use {
                        if (!it.isSuccessful) throw Problem("天气服务返回 HTTP ${it.code}，请检查配置或更换来源。")
                        cont.resume(it.body?.string().orEmpty())
                    }
                } catch (e: Exception) { cont.resumeWithException(e) }
            }
        })
    }
    return JSONObject(raw)
}

private fun String.cityName() = trim().removeSuffix("市")
private suspend fun localWeather(context: Context, city: String, date: LocalDate): Forecast =
    withTimeoutOrNull(2500L) {
        suspendCancellableCoroutine<Forecast> { cont ->
            val signal = CancellationSignal()
            cont.invokeOnCancellation { signal.cancel() }
            Dispatchers.IO.dispatch(cont.context, Runnable {
                fun missing(reason: String) = Forecast("小米天气",reason,Rain.UNKNOWN)
                val found = try {
                    val uri = "content://weather/actualWeatherData/1/1".toUri()
                    val fields = arrayOf("city_name","day","timestamp","weathernamesfrom")
                    context.contentResolver.query(uri, fields, null, null, null, signal)?.use { c ->
                        fun col(name: String) = c.getColumnIndexOrThrow(name)
                        var why = "没有匹配的城市或日期"
                        while (c.moveToNext()) {
                            if (c.getString(col("city_name"))?.cityName() != city.cityName()) continue
                            if (c.getInt(col("day")) != 2) continue
                            val published = Instant.ofEpochMilli(c.getLong(col("timestamp"))).atZone(ZoneId.systemDefault())
                            if (published.toLocalDate().plusDays(1) != date || published.toInstant() > Instant.now()) {
                                why = "预报已过期或时间异常"
                                continue
                            }
                            val text = c.getString(col("weathernamesfrom")) ?: continue
                            if (!text.matches(Regex("[一-龥]{1,16}"))) continue
                            return@use classify("小米天气", text)
                        }
                        missing(why)
                    } ?: missing("系统未提供可读的天气数据")
                } catch (_: SecurityException) {
                    missing("系统未授权读取")
                } catch (_: Exception) {
                    missing("系统接口不兼容或不可用")
                }
                cont.resume(found)
            })
        }
    } ?: Forecast("小米天气","读取超时",Rain.UNKNOWN)

internal typealias Fetch = suspend (String, Map<String,String>) -> JSONObject

internal suspend fun amap(city: String, date: LocalDate, key: String, fetch: Fetch = ::fetchJson): Forecast {
    if (key.isBlank()) throw Problem("请先填写高德 Web 服务密钥，或在设置中选择 Open-Meteo。")
    val area = fetch("https://restapi.amap.com/v3/config/district",
        mapOf("key" to key, "keywords" to city, "subdistrict" to "0", "extensions" to "base"))
    if (area.optString("status") != "1") throw Problem("高德城市查询失败，请检查 Web 服务密钥及额度。")
    val unknown = Forecast("高德天气", "没有找到匹配的城市或日期", Rain.UNKNOWN)
    val districts = area.optJSONArray("districts") ?: return unknown
    val matches = (0 until districts.length()).mapNotNull { districts.optJSONObject(it) }
        .filter { it.optString("name").cityName() == city.cityName() }
        .map { it.optString("adcode") }.filter { it.matches(Regex("[0-9]{6}")) }.distinct()
    if (matches.size > 1 || area.optInt("count",districts.length()) > districts.length())
        throw Problem("找到多个同名地区，请指定更明确的城市或区县。")
    val adcode = matches.singleOrNull() ?: return unknown
    val response = fetch("https://restapi.amap.com/v3/weather/weatherInfo",
        mapOf("key" to key, "city" to adcode, "extensions" to "all"))
    if (response.optString("status") != "1") throw Problem("高德查询失败，请检查 Web 服务密钥及额度。")
    val forecast = response.optJSONArray("forecasts")?.optJSONObject(0) ?: return unknown
    if (forecast.optString("adcode") != adcode || forecast.optString("city").cityName() != city.cityName()) return unknown
    val days = forecast.optJSONArray("casts") ?: return unknown
    for (i in 0 until days.length()) {
        val day = days.getJSONObject(i)
        if (day.optString("date") == date.toString()) return classify("高德天气", day.optString("dayweather"))
    }
    return unknown
}

internal suspend fun openMeteo(city: String, date: LocalDate, fetch: Fetch = ::fetchJson): Forecast {
    val source = "Open-Meteo"
    val unknown = Forecast(source, "白天预报不完整", Rain.UNKNOWN)
    // Keep the PRD city available even if the name service has no Chinese match.
    val point = when (city.cityName()) {
        "杭州" -> 30.2741 to 120.1551
        "北京" -> 39.9042 to 116.4074
        "上海" -> 31.2304 to 121.4737
        "广州" -> 23.1291 to 113.2644
        "深圳" -> 22.5431 to 114.0579
        else -> {
            val places = fetch("https://geocoding-api.open-meteo.com/v1/search",mapOf(
                "name" to city.cityName(), "language" to "zh", "count" to "10")).optJSONArray("results")
            val place = places?.let { p ->
                (0 until p.length()).map { p.getJSONObject(it) }
                    .filter { it.optString("name").cityName() == city.cityName() }
                    .also { if (it.size > 1) throw Problem("找到多个同名地点，请指定更明确的城市或区县。") }
                    .singleOrNull()
            } ?: return Forecast(source,"未找到对应城市",Rain.UNKNOWN)
            place.getDouble("latitude") to place.getDouble("longitude")
        }
    }
    val day = fetch("https://api.open-meteo.com/v1/forecast",mapOf(
        "latitude" to point.first.toString(), "longitude" to point.second.toString(),
        "hourly" to "weather_code,is_day", "timezone" to "auto",
        "start_date" to date.toString(), "end_date" to date.toString())).optJSONObject("hourly") ?: return unknown
    val hours = day.optJSONArray("time") ?: return unknown
    val flags = day.optJSONArray("is_day") ?: return unknown
    val codes = day.optJSONArray("weather_code") ?: return unknown
    if (hours.length() !in 23..25) return unknown
    val daytime = mutableListOf<Int>()
    for (i in 0 until hours.length()) {
        if (!hours.optString(i).startsWith("${date}T")) return unknown
        when (flags.optInt(i,-1)) {
            0 -> continue
            1 -> daytime.add(codes.optInt(i,-1))
            else -> return unknown
        }
    }
    if (daytime.isEmpty()) return unknown
    val names = daytime.map { code -> when (code) {
        0,1 -> "晴"
        2 -> "多云"
        3 -> "阴"
        45,48 -> "雾"
        51,53,55 -> "毛毛雨"
        56,57,66,67 -> "冻雨"
        61 -> "小雨"
        63 -> "中雨"
        65 -> "大雨"
        71,73,75,77,85,86 -> "雪"
        80,81,82 -> "阵雨"
        95,96,99 -> "雷暴"
        else -> return unknown
    } }.distinct()
    val text = names.joinToString("、")
    return Forecast(source, text, when {
        "雨" in text -> Rain.YES
        "雷暴" in text -> Rain.UNKNOWN
        else -> Rain.NO
    })
}

suspend fun forecast(context: Context, s: Settings, city: String, date: LocalDate,
                     status: (String) -> Unit): Forecast {
    when (s.source) {
        Source.AMAP -> return amap(city,date,s.amapKey)
        Source.AUTO, Source.LOCAL -> {
            status("正在读取小米天气")
            val local = localWeather(context,city,date)
            if (s.source == Source.LOCAL || local.rain != Rain.UNKNOWN) return local
            status("小米天气 · ${local.summary}，改查 Open-Meteo")
        }
        Source.OPEN -> status("正在查询 Open-Meteo")
    }
    return openMeteo(city,date)
}

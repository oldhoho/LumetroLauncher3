package ru.queuejw.lumetro.components.weather

import android.content.Context
import android.util.Log
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import java.net.HttpURLConnection
import java.net.URL
import java.net.URLEncoder

/**
 * v8.42 P0-4: 移除硬编码在公开仓库/APK 中的第三方天气 API Key。
 * 改为仅从用户私有配置读取；未配置时优雅降级返回 null（主搜索天气走 Open-Meteo 免费无 Key）。
 */
object WeatherFetcher {
    private const val PREFS = "weather_settings"
    private const val KEY_API = "qweather_key"

    fun setApiKey(context: Context, key: String) {
        context.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
            .edit().putString(KEY_API, key.trim()).apply()
    }

    private fun apiKey(context: Context): String? {
        val v = context.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
            .getString(KEY_API, "")?.trim().orEmpty()
        return v.ifEmpty { null }
    }

    data class WeatherData(
        val temp: String = "",
        val text: String = "",
        val icon: String = "",
        val feelsLike: String = "",
        val windDir: String = "",
        val windScale: String = "",
        val humidity: String = "",
        val city: String = "",
        val forecast: List<ForecastDay> = emptyList()
    )

    data class ForecastDay(
        val date: String = "",
        val tempMax: String = "",
        val tempMin: String = "",
        val icon: String = "",
        val text: String = ""
    )

    private fun readStream(conn: HttpURLConnection): String {
        return if (conn.responseCode == 200) conn.inputStream.bufferedReader().use { it.readText() }
        else conn.errorStream?.bufferedReader()?.use { it.readText() } ?: ""
    }

    /**
     * 根据城市名称获取 location ID
     */
    private suspend fun getLocationId(context: Context, city: String, apiKey: String): String? {
        return withContext(Dispatchers.IO) {
            try {
                val encodedCity = URLEncoder.encode(city, "UTF-8")
                val url = "https://geoapi.qweather.com/v2/city/lookup?location=$encodedCity&key=$apiKey"
                val conn = URL(url).openConnection() as HttpURLConnection
                conn.connectTimeout = 5000
                conn.readTimeout = 5000
                val json = readStream(conn)
                val obj = org.json.JSONObject(json)
                val location = obj.optJSONArray("location")
                if (location != null && location.length() > 0) {
                    val first = location.optJSONObject(0)
                    first?.optString("id") ?: null
                } else {
                    null
                }
            } catch (e: Exception) {
                Log.e("Weather", "getLocationId error", e)
                null
            }
        }
    }

    suspend fun fetchWeather(context: Context, city: String = "北京"): WeatherData? {
        val apiKey = apiKey(context)
        if (apiKey == null) {
            Log.w("Weather", "未配置和风天气 API Key，已跳过（主搜索天气使用 Open-Meteo）")
            return null
        }
        return withContext(Dispatchers.IO) {
            try {
                val locationId = getLocationId(context, city, apiKey)
                if (locationId == null) {
                    Log.e("Weather", "Failed to get location ID for city: $city")
                    return@withContext null
                }

                val nowLink = "https://devapi.qweather.com/v7/weather/now?location=$locationId&key=$apiKey"
                val nowConn = URL(nowLink).openConnection() as HttpURLConnection
                nowConn.connectTimeout = 5000; nowConn.readTimeout = 5000
                val nowJson = readStream(nowConn)
                val nowObj = org.json.JSONObject(nowJson).optJSONObject("now")

                val forecastLink = "https://devapi.qweather.com/v7/weather/3d?location=$locationId&key=$apiKey"
                val fcConn = URL(forecastLink).openConnection() as HttpURLConnection
                fcConn.connectTimeout = 5000; fcConn.readTimeout = 5000
                val fcJson = readStream(fcConn)
                val fcArr = org.json.JSONObject(fcJson).optJSONArray("daily")
                val forecast = mutableListOf<ForecastDay>()
                if (fcArr != null) {
                    for (i in 0 until fcArr.length()) {
                        val d = fcArr.optJSONObject(i)
                        forecast.add(ForecastDay(
                            date = d?.optString("fxDate") ?: "",
                            tempMax = d?.optString("tempMax") ?: "",
                            tempMin = d?.optString("tempMin") ?: "",
                            icon = d?.optString("iconDay") ?: "",
                            text = d?.optString("textDay") ?: ""
                        ))
                    }
                }

                WeatherData(
                    temp = nowObj?.optString("temp") ?: "",
                    text = nowObj?.optString("text") ?: "",
                    icon = nowObj?.optString("icon") ?: "",
                    feelsLike = nowObj?.optString("feelsLike") ?: "",
                    windDir = nowObj?.optString("windDir") ?: "",
                    windScale = nowObj?.optString("windScale") ?: "",
                    humidity = nowObj?.optString("humidity") ?: "",
                    city = city,
                    forecast = forecast
                )
            } catch (e: Exception) {
                Log.e("Weather", "fetch error", e)
                null
            }
        }
    }
}
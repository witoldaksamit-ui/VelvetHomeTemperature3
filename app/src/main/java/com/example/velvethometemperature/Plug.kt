package com.example.velvethometemperature

import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import retrofit2.Retrofit
import retrofit2.converter.scalars.ScalarsConverterFactory
import java.time.ZonedDateTime
import java.time.format.DateTimeFormatter

// ---------- Kontakty Tuya (pliki kontakt_<nazwa>.txt zapisywane przez Termometr co 5 min) ----------

// Format linii: "<czas>,<włączony 1/0>,<online 1/0>,<urządzenie w sieci 1/0/puste>"
// hostUp: czy urządzenie zasilane z kontaktu (np. drukarka) odpowiada w sieci domowej; null = nie sprawdzane
data class PlugEntry(val timestamp: ZonedDateTime, val on: Boolean, val online: Boolean, val hostUp: Boolean? = null)

fun parsePlugData(rawText: String): List<PlugEntry> = rawText.lines().mapNotNull { line ->
    val t = line.trim()
    if (t.isEmpty() || t.startsWith("#")) return@mapNotNull null
    try {
        val p = t.split(",").map { it.trim() }
        PlugEntry(
            ZonedDateTime.parse(p[0], DateTimeFormatter.ISO_DATE_TIME), p.getOrNull(1) == "1", p.getOrNull(2) != "0",
            when (p.getOrNull(3)) { "1" -> true; "0" -> false; else -> null }
        )
    } catch (e: Exception) {
        null
    }
}.sortedBy { it.timestamp }

suspend fun loadPlug(name: String): List<PlugEntry>? = try {
    withContext(Dispatchers.IO) {
        val api = Retrofit.Builder()
            .baseUrl("https://raw.githubusercontent.com/")
            .addConverterFactory(ScalarsConverterFactory.create())
            .build()
            .create(TemperatureApi::class.java)
        parsePlugData(api.getRoomFile("kontakt_$name.txt", System.currentTimeMillis()))
    }
} catch (e: Exception) {
    null
}

package com.example.velvethometemperature

import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import retrofit2.Retrofit
import retrofit2.converter.scalars.ScalarsConverterFactory
import java.time.ZonedDateTime
import java.time.format.DateTimeFormatter

// ---------- Głowice termostatyczne Tuya (pliki glowica_<pokój>.txt zapisywane przez Termometr co 5 min) ----------

// Format linii: "<czas>,<temp.>,<nastawa>,<grzeje 1/0>,<otwarcie %>,<słaba bateria 1/0>,<włączona 1/0>,<harmonogram 1/0>"
data class TrvEntry(
    val timestamp: ZonedDateTime,
    val temperature: Float,  // temperatura zmierzona przy głowicy
    val target: Float,       // nastawa
    val heating: Boolean,    // głowica chce grzać
    val opening: Int?,       // otwarcie zaworu w % (nie każdy model aktualizuje)
    val batteryLow: Boolean,
    val on: Boolean,
    val schedule: Boolean    // praca według harmonogramu
)

// Głowice: plik i nazwa pomieszczenia z ROOMS (do dorysowania nastawy na wykresie pokoju)
data class TrvConfig(val roomName: String, val file: String)

val TRVS = listOf(TrvConfig("Sypialnia", "glowica_sypialnia.txt"))

fun parseTrvData(rawText: String): List<TrvEntry> = rawText.lines().mapNotNull { line ->
    val t = line.trim()
    if (t.isEmpty() || t.startsWith("#")) return@mapNotNull null
    try {
        val p = t.split(",").map { it.trim() }
        TrvEntry(
            timestamp = ZonedDateTime.parse(p[0], DateTimeFormatter.ISO_DATE_TIME),
            temperature = p[1].toFloat(),
            target = p[2].toFloat(),
            heating = p.getOrNull(3) == "1",
            opening = p.getOrNull(4)?.toIntOrNull(),
            batteryLow = p.getOrNull(5) == "1",
            on = p.getOrNull(6) != "0",
            schedule = p.getOrNull(7) == "1"
        )
    } catch (e: Exception) {
        null
    }
}.sortedBy { it.timestamp }

// Wszystkie głowice: nazwa pomieszczenia -> odczyty (głowice, których nie udało się pobrać, są pomijane)
suspend fun loadTrvs(): Map<String, List<TrvEntry>> = withContext(Dispatchers.IO) {
    val api = Retrofit.Builder()
        .baseUrl("https://raw.githubusercontent.com/")
        .addConverterFactory(ScalarsConverterFactory.create())
        .build()
        .create(TemperatureApi::class.java)
    TRVS.mapNotNull { cfg ->
        try {
            cfg.roomName to parseTrvData(api.getRoomFile(cfg.file, System.currentTimeMillis()))
        } catch (e: Exception) {
            null
        }
    }.toMap()
}

package com.example.velvethometemperature

import android.Manifest
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.os.Build
import androidx.core.app.NotificationCompat
import androidx.core.app.NotificationManagerCompat
import androidx.core.content.ContextCompat
import androidx.work.Constraints
import androidx.work.CoroutineWorker
import androidx.work.ExistingPeriodicWorkPolicy
import androidx.work.NetworkType
import androidx.work.PeriodicWorkRequestBuilder
import androidx.work.WorkManager
import androidx.work.WorkerParameters
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import retrofit2.Retrofit
import retrofit2.converter.scalars.ScalarsConverterFactory
import java.time.ZoneId
import java.time.ZonedDateTime
import java.time.format.DateTimeFormatter
import java.util.concurrent.TimeUnit

// ---------- Pranie: pralka Candy i suszarka hOn (pliki pralka.txt / suszarka.txt zapisywane przez Termometr) ----------

// Format linii: "<czas>,<odpowiada 1/0>,<stan>,<faza>,<program>,<temp.>,<obroty>,<min do końca>,<błąd>,<zdalne 1/0>"
// suszarka.txt: "<czas>,<łączność 1/0>,<stan>,<faza>,<program>,<poziom suszenia>,<min do końca>,<błąd>,<zdalne 1/0>"
// stan (oba): 1 gotowa, 2 pracuje, 3 pauza, 4 wybór opóźnienia, 5 opóźniony start, 6 błąd, 7/8 koniec
data class WasherEntry(
    val timestamp: ZonedDateTime,
    val online: Boolean,   // false = pralka wyłączona / poza siecią
    val state: Int,
    val phase: Int,
    val program: Int,
    val temp: Int,         // pralka: °C
    val spin: Int,         // pralka: obr/min
    val remaining: Int,    // minuty do końca
    val error: Int,
    val remote: Boolean,
    val level: Int = 0,    // suszarka: stopień wysuszenia
    val power: Float? = null,   // suszarka: moc z gniazdka (W)
    val energy: Float? = null   // suszarka: licznik energii gniazdka (Wh, rośnie bez końca)
) {
    val running get() = online && state in WASHER_RUNNING
    val finished get() = online && state in WASHER_DONE
}

val WASHER_RUNNING = setOf(2, 3, 5)
val WASHER_DONE = setOf(7, 8)
val WASHER_PHASES = mapOf(
    0 to "stop", 1 to "pranie wstępne", 2 to "pranie", 3 to "płukanie", 4 to "ostatnie płukanie", 5 to "koniec",
    6 to "suszenie", 7 to "błąd", 8 to "para", 9 to "wirowanie nocne", 10 to "wirowanie"
)

// znaczenia kodów suszarki hOn wg integracji Home Assistant (Andre0512/hon)
val DRY_LEVELS = mapOf(
    1 to "do prasowania", 2 to "bez prasowania", 3 to "do szafy", 4 to "bardzo suche",
    12 to "do prasowania", 13 to "do szafy", 14 to "do noszenia", 15 to "bardzo suche"
)
val DRY_PHASES = mapOf(
    0 to "gotowa", 1 to "nagrzewanie", 2 to "suszenie", 3 to "schładzanie", 11 to "gotowa", 13 to "schładzanie",
    14 to "nagrzewanie", 15 to "nagrzewanie", 16 to "schładzanie", 18 to "przewietrzanie", 19 to "suszenie", 20 to "suszenie"
)

fun parseWasherData(rawText: String, dryer: Boolean = false): List<WasherEntry> = rawText.lines().mapNotNull { line ->
    val t = line.trim()
    if (t.isEmpty() || t.startsWith("#")) return@mapNotNull null
    try {
        val p = t.split(",").map { it.trim() }
        fun num(i: Int) = p.getOrNull(i)?.toIntOrNull() ?: 0
        val ts = ZonedDateTime.parse(p[0], DateTimeFormatter.ISO_DATE_TIME)
        if (dryer) WasherEntry(
            timestamp = ts, online = p.getOrNull(1) == "1",
            state = num(2), phase = num(3), program = num(4), temp = 0, spin = 0,
            remaining = num(6), error = num(7), remote = p.getOrNull(8) == "1", level = num(5),
            power = p.getOrNull(9)?.toFloatOrNull(), energy = p.getOrNull(10)?.toFloatOrNull()
        ) else WasherEntry(
            timestamp = ts, online = p.getOrNull(1) == "1",
            state = num(2), phase = num(3), program = num(4), temp = num(5), spin = num(6),
            remaining = num(7), error = num(8), remote = p.getOrNull(9) == "1"
        )
    } catch (e: Exception) {
        null
    }
}.sortedBy { it.timestamp }

private suspend fun loadLaundry(file: String, dryer: Boolean): List<WasherEntry>? = try {
    withContext(Dispatchers.IO) {
        val api = Retrofit.Builder()
            .baseUrl("https://raw.githubusercontent.com/")
            .addConverterFactory(ScalarsConverterFactory.create())
            .build()
            .create(TemperatureApi::class.java)
        parseWasherData(api.getRoomFile(file, System.currentTimeMillis()), dryer)
    }
} catch (e: Exception) {
    null
}

suspend fun loadWasher(): List<WasherEntry>? = loadLaundry("pralka.txt", dryer = false)
suspend fun loadDryer(): List<WasherEntry>? = loadLaundry("suszarka.txt", dryer = true)

// Jedno pranie/suszenie: od pierwszego odczytu "pracuje" do "koniec" (end). Krótkie zniknięcia z sieci
// (do 15 min) nie przerywają cyklu; dłuższa przerwa kończy go na ostatnim odczycie "pracuje" (aborted).
// end == null – trwa
data class WashCycle(
    val start: ZonedDateTime, val end: ZonedDateTime?, val program: Int, val temp: Int, val aborted: Boolean, val level: Int = 0,
    val energyStart: Float? = null, val energyEnd: Float? = null   // licznik gniazdka (Wh) na początku i końcu cyklu
) {
    // zużycie energii w cyklu w Wh (różnica licznika gniazdka); null, gdy brak pomiaru
    val energyWh: Float? get() = if (energyStart != null && energyEnd != null && energyEnd > energyStart) energyEnd - energyStart else null
}

fun formatKwh(wh: Float): String = String.format("%.2f kWh", wh / 1000).replace('.', ',')

private const val CYCLE_GAP_MIN = 15L

private fun WashCycle.withEnergy(e: WasherEntry): WashCycle =
    if (e.energy == null) this else copy(energyStart = energyStart ?: e.energy, energyEnd = e.energy)

fun washCycles(entries: List<WasherEntry>): List<WashCycle> {
    val out = mutableListOf<WashCycle>()
    var cur: WashCycle? = null
    var lastRun: ZonedDateTime? = null
    for (e in entries) {
        val c = cur
        if (c != null && !e.running && lastRun != null && e.timestamp.isAfter(lastRun.plusMinutes(CYCLE_GAP_MIN))) {
            out.add(c.copy(end = lastRun, aborted = true)); cur = null
        }
        if (e.running) {
            if (cur == null && e.state == 2) cur = WashCycle(e.timestamp, null, e.program, e.temp, false, e.level)
            if (cur != null) lastRun = e.timestamp
        } else if (e.finished) {
            cur?.let { out.add(it.withEnergy(e).copy(end = e.timestamp)) }
            cur = null
        }
        cur = cur?.withEnergy(e)
    }
    cur?.let { c ->
        val lr = lastRun
        out.add(if (lr != null && ZonedDateTime.now().isAfter(lr.plusMinutes(CYCLE_GAP_MIN))) c.copy(end = lr, aborted = true) else c)
    }
    return out
}

// ---------- Powiadomienie o końcu prania / suszenia ----------

object WasherNotifier {
    private const val CHANNEL = "pranie"
    private const val PREFS = "pranie"
    private const val MAX_AGE_MIN = 180L   // starszych zakończeń nie zgłaszamy (np. po długim wyłączeniu telefonu)

    // Wysyła powiadomienie, jeśli w danych jest zakończenie, o którym jeszcze nie powiadomiliśmy
    fun check(context: Context, entries: List<WasherEntry>, dryer: Boolean = false) {
        val finish = washCycles(entries).lastOrNull { it.end != null && !it.aborted } ?: return
        val end = finish.end ?: return
        val prefs = context.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
        val key = if (dryer) "last_finish_dryer" else "last_finish"
        val endS = end.toEpochSecond()
        if (endS <= prefs.getLong(key, 0L)) return
        prefs.edit().putLong(key, endS).apply()
        if (end.isBefore(ZonedDateTime.now().minusMinutes(MAX_AGE_MIN))) return
        notify(context, end, finish, dryer)
    }

    private fun notify(context: Context, end: ZonedDateTime, cycle: WashCycle, dryer: Boolean) {
        if (Build.VERSION.SDK_INT >= 33 &&
            ContextCompat.checkSelfPermission(context, Manifest.permission.POST_NOTIFICATIONS) != PackageManager.PERMISSION_GRANTED
        ) return
        val nm = context.getSystemService(NotificationManager::class.java)
        nm.createNotificationChannel(
            NotificationChannel(CHANNEL, "Pranie", NotificationManager.IMPORTANCE_DEFAULT)
                .apply { description = "Powiadomienie o zakończeniu prania i suszenia" }
        )
        val open = PendingIntent.getActivity(
            context, 0,
            Intent(context, MainActivity::class.java).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_CLEAR_TOP),
            PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT
        )
        val time = end.withZoneSameInstant(ZoneId.systemDefault()).format(DateTimeFormatter.ofPattern("HH:mm"))
        val minutes = java.time.Duration.between(cycle.start, end).toMinutes()
        val n = NotificationCompat.Builder(context, CHANNEL)
            .setSmallIcon(R.drawable.ic_washer)
            .setContentTitle(if (dryer) "Suszenie zakończone" else "Pranie zakończone")
            .setContentText(
                (if (dryer) "Suszarka" else "Pralka") +
                    " skończyła o $time (program ${cycle.program}, $minutes min" +
                    (cycle.energyWh?.let { ", " + formatKwh(it) } ?: "") + "). Można wyjmować."
            )
            .setContentIntent(open)
            .setAutoCancel(true)
            .build()
        runCatching { NotificationManagerCompat.from(context).notify(if (dryer) 1002 else 1001, n) }
    }
}

// ---------- Powiadomienie o pełnym zbiorniku osuszacza ----------

object TankNotifier {
    private const val CHANNEL = "osuszacz"
    private const val PREFS = "osuszacz"
    private const val KEY_LAST = "last_full"
    private const val TANK_FULL = 64          // bit 6 w polu błędów osuszacza
    private const val MAX_AGE_H = 12L         // starszych zdarzeń nie zgłaszamy

    // Powiadamia raz na każde zapełnienie zbiornika: od pierwszego odczytu "pełny" w bieżącej serii
    fun check(context: Context, entries: List<DehumEntry>) {
        if (entries.isEmpty() || (entries.last().fault and TANK_FULL) == 0) return
        val since = entries.asReversed().takeWhile { (it.fault and TANK_FULL) != 0 }.last().timestamp
        val prefs = context.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
        val sinceS = since.toEpochSecond()
        if (sinceS <= prefs.getLong(KEY_LAST, 0L)) return
        prefs.edit().putLong(KEY_LAST, sinceS).apply()
        if (since.isBefore(ZonedDateTime.now().minusHours(MAX_AGE_H))) return
        if (Build.VERSION.SDK_INT >= 33 &&
            ContextCompat.checkSelfPermission(context, Manifest.permission.POST_NOTIFICATIONS) != PackageManager.PERMISSION_GRANTED
        ) return
        val nm = context.getSystemService(NotificationManager::class.java)
        nm.createNotificationChannel(
            NotificationChannel(CHANNEL, "Osuszacz", NotificationManager.IMPORTANCE_DEFAULT)
                .apply { description = "Powiadomienie o pełnym zbiorniku na wodę" }
        )
        val open = PendingIntent.getActivity(
            context, 1,
            Intent(context, MainActivity::class.java).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_CLEAR_TOP),
            PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT
        )
        val time = since.withZoneSameInstant(ZoneId.systemDefault()).format(DateTimeFormatter.ofPattern("HH:mm"))
        val n = NotificationCompat.Builder(context, CHANNEL)
            .setSmallIcon(R.drawable.ic_washer)
            .setContentTitle("Pełny zbiornik osuszacza")
            .setContentText("Zbiornik na wodę jest pełny od $time – osuszacz przestał osuszać. Opróżnij zbiornik.")
            .setContentIntent(open)
            .setAutoCancel(true)
            .build()
        runCatching { NotificationManagerCompat.from(context).notify(1003, n) }
    }
}

// Sprawdzanie końca prania i suszenia w tle co 15 minut (najczęściej, na ile pozwala Android)
class WasherCheckWorker(context: Context, params: WorkerParameters) : CoroutineWorker(context, params) {
    override suspend fun doWork(): Result {
        loadWasher()?.let { WasherNotifier.check(applicationContext, it) }
        loadDryer()?.let { WasherNotifier.check(applicationContext, it, dryer = true) }
        loadDehum()?.let { TankNotifier.check(applicationContext, it) }
        return Result.success()
    }

    companion object {
        private const val NAME = "velvet_washer_check"

        fun schedule(context: Context) {
            val request = PeriodicWorkRequestBuilder<WasherCheckWorker>(15, TimeUnit.MINUTES)
                .setConstraints(Constraints.Builder().setRequiredNetworkType(NetworkType.CONNECTED).build())
                .build()
            WorkManager.getInstance(context)
                .enqueueUniquePeriodicWork(NAME, ExistingPeriodicWorkPolicy.KEEP, request)
        }
    }
}

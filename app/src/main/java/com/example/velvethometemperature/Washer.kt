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

// ---------- Pranie: pralka Candy (plik pralka.txt zapisywany przez Termometr) ----------

// Format linii: "<czas>,<odpowiada 1/0>,<stan>,<faza>,<program>,<temp.>,<obroty>,<min do końca>,<błąd>,<zdalne 1/0>"
// stan: 1 gotowa, 2 pierze, 3 pauza, 4 wybór opóźnienia, 5 opóźniony start, 6 błąd, 7/8 koniec
data class WasherEntry(
    val timestamp: ZonedDateTime,
    val online: Boolean,   // false = pralka wyłączona / poza siecią
    val state: Int,
    val phase: Int,
    val program: Int,
    val temp: Int,
    val spin: Int,
    val remaining: Int,    // minuty do końca
    val error: Int,
    val remote: Boolean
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

fun parseWasherData(rawText: String): List<WasherEntry> = rawText.lines().mapNotNull { line ->
    val t = line.trim()
    if (t.isEmpty() || t.startsWith("#")) return@mapNotNull null
    try {
        val p = t.split(",").map { it.trim() }
        fun num(i: Int) = p.getOrNull(i)?.toIntOrNull() ?: 0
        WasherEntry(
            timestamp = ZonedDateTime.parse(p[0], DateTimeFormatter.ISO_DATE_TIME),
            online = p.getOrNull(1) == "1",
            state = num(2), phase = num(3), program = num(4), temp = num(5), spin = num(6),
            remaining = num(7), error = num(8), remote = p.getOrNull(9) == "1"
        )
    } catch (e: Exception) {
        null
    }
}.sortedBy { it.timestamp }

suspend fun loadWasher(): List<WasherEntry>? = try {
    withContext(Dispatchers.IO) {
        val api = Retrofit.Builder()
            .baseUrl("https://raw.githubusercontent.com/")
            .addConverterFactory(ScalarsConverterFactory.create())
            .build()
            .create(TemperatureApi::class.java)
        parseWasherData(api.getRoomFile("pralka.txt", System.currentTimeMillis()))
    }
} catch (e: Exception) {
    null
}

// Jedno pranie: od pierwszego odczytu "pierze" do "koniec" (end) albo przerwania (aborted); end == null – trwa
data class WashCycle(val start: ZonedDateTime, val end: ZonedDateTime?, val program: Int, val temp: Int, val aborted: Boolean)

fun washCycles(entries: List<WasherEntry>): List<WashCycle> {
    val out = mutableListOf<WashCycle>()
    var cur: WashCycle? = null
    for (e in entries) {
        if (e.online && e.state == 2 && cur == null) cur = WashCycle(e.timestamp, null, e.program, e.temp, false)
        val c = cur ?: continue
        if (e.finished) { out.add(c.copy(end = e.timestamp)); cur = null }
        else if (!e.online || e.state == 1) { out.add(c.copy(end = e.timestamp, aborted = true)); cur = null }
    }
    cur?.let { out.add(it) }
    return out
}

// ---------- Powiadomienie o końcu prania ----------

object WasherNotifier {
    private const val CHANNEL = "pranie"
    private const val PREFS = "pranie"
    private const val KEY_LAST = "last_finish"
    private const val MAX_AGE_MIN = 180L   // starszych zakończeń nie zgłaszamy (np. po długim wyłączeniu telefonu)

    // Wysyła powiadomienie, jeśli w danych jest zakończenie prania, o którym jeszcze nie powiadomiliśmy
    fun check(context: Context, entries: List<WasherEntry>) {
        val finish = washCycles(entries).lastOrNull { it.end != null && !it.aborted } ?: return
        val end = finish.end ?: return
        val prefs = context.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
        val endS = end.toEpochSecond()
        if (endS <= prefs.getLong(KEY_LAST, 0L)) return
        prefs.edit().putLong(KEY_LAST, endS).apply()
        if (end.isBefore(ZonedDateTime.now().minusMinutes(MAX_AGE_MIN))) return
        notify(context, end, finish)
    }

    private fun notify(context: Context, end: ZonedDateTime, cycle: WashCycle) {
        if (Build.VERSION.SDK_INT >= 33 &&
            ContextCompat.checkSelfPermission(context, Manifest.permission.POST_NOTIFICATIONS) != PackageManager.PERMISSION_GRANTED
        ) return
        val nm = context.getSystemService(NotificationManager::class.java)
        nm.createNotificationChannel(
            NotificationChannel(CHANNEL, "Pranie", NotificationManager.IMPORTANCE_DEFAULT)
                .apply { description = "Powiadomienie o zakończeniu prania" }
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
            .setContentTitle("Pranie zakończone")
            .setContentText("Pralka skończyła o $time (program ${cycle.program}, $minutes min). Można wyjmować.")
            .setContentIntent(open)
            .setAutoCancel(true)
            .build()
        runCatching { NotificationManagerCompat.from(context).notify(1001, n) }
    }
}

// Sprawdzanie końca prania w tle co 15 minut (najczęściej, na ile pozwala Android)
class WasherCheckWorker(context: Context, params: WorkerParameters) : CoroutineWorker(context, params) {
    override suspend fun doWork(): Result {
        loadWasher()?.let { WasherNotifier.check(applicationContext, it) }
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

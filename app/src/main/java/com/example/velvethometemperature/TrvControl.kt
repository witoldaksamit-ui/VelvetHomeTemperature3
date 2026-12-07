package com.example.velvethometemperature

import android.content.Context
import android.util.Base64
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import org.json.JSONObject
import java.net.HttpURLConnection
import java.net.URL

// ---------- Sterowanie głowicami: polecenie zapisywane do pliku na GitHubie ----------
//
// Aplikacja zapisuje sterowanie/glowica_<pokój>.json w repozytorium z danymi, a Termometr na Pi
// sprawdza ten plik co 30 s i przekazuje polecenie do głowicy przez chmurę Tuya (klucze Tuya
// zostają na Pi). Do zapisu potrzebny jest token GitHub z prawem zapisu (Contents: Read and write)
// tylko do repozytorium velvethome.github.io – użytkownik wkleja go w aplikacji, nie ma go w kodzie.

object TrvControl {
    private const val REPO = "witoldaksamit-ui/velvethome.github.io"
    private const val BRANCH = "main"
    private const val PREFS = "sterowanie"
    private const val KEY_TOKEN = "github_token"

    fun token(context: Context): String? =
        context.getSharedPreferences(PREFS, Context.MODE_PRIVATE).getString(KEY_TOKEN, null)?.takeIf { it.isNotBlank() }

    fun saveToken(context: Context, token: String) {
        context.getSharedPreferences(PREFS, Context.MODE_PRIVATE).edit().putString(KEY_TOKEN, token.trim()).apply()
    }

    fun clearToken(context: Context) {
        context.getSharedPreferences(PREFS, Context.MODE_PRIVATE).edit().remove(KEY_TOKEN).apply()
    }

    // Plik polecenia dla pokoju, np. "Sypialnia" -> sterowanie/glowica_sypialnia.json
    private fun path(roomName: String): String {
        val slug = roomName.lowercase()
            .replace("ó", "o").replace("ł", "l").replace("ś", "s").replace("ą", "a")
            .replace("ę", "e").replace("ż", "z").replace("ź", "z").replace("ć", "c").replace("ń", "n")
        return "sterowanie/glowica_$slug.json"
    }

    sealed class Result {
        object Ok : Result()
        object NoToken : Result()
        object BadToken : Result()                 // 401/403 – zły albo wygasły token
        data class Error(val message: String) : Result()
    }

    // Wysyła polecenie dla głowicy, np. mapOf("target" to 21.0) / mapOf("on" to false) / mapOf("schedule" to true)
    suspend fun send(context: Context, roomName: String, fields: Map<String, Any>): Result =
        sendFile(context, path(roomName), roomName, fields)

    // Włącza / wyłącza kontakt Tuya, np. "drukarka" -> sterowanie/kontakt_drukarka.json
    suspend fun sendPlug(context: Context, name: String, on: Boolean): Result =
        sendFile(context, "sterowanie/kontakt_$name.json", name, mapOf("on" to on))

    private suspend fun sendFile(context: Context, filePath: String, label: String, fields: Map<String, Any>): Result = withContext(Dispatchers.IO) {
        val token = token(context) ?: return@withContext Result.NoToken
        val cmd = JSONObject().put("seq", System.currentTimeMillis())
        fields.forEach { (k, v) -> cmd.put(k, v) }
        val url = "https://api.github.com/repos/$REPO/contents/$filePath"
        try {
            // sha istniejącego pliku (GitHub wymaga go przy nadpisywaniu)
            val sha = request(url + "?ref=$BRANCH", "GET", token, null).let { (code, body) ->
                when (code) {
                    200 -> JSONObject(body).optString("sha").takeIf { it.isNotEmpty() }
                    404 -> null
                    401, 403 -> return@withContext Result.BadToken
                    else -> return@withContext Result.Error("GitHub: $code")
                }
            }
            val payload = JSONObject()
                .put("message", "Sterowanie: $label $fields")
                .put("content", Base64.encodeToString(cmd.toString().toByteArray(), Base64.NO_WRAP))
                .put("branch", BRANCH)
            if (sha != null) payload.put("sha", sha)
            val (code, _) = request(url, "PUT", token, payload.toString())
            when (code) {
                200, 201 -> Result.Ok
                401, 403 -> Result.BadToken
                else -> Result.Error("GitHub: $code")
            }
        } catch (e: Exception) {
            Result.Error(e.message ?: "brak połączenia")
        }
    }

    private fun request(url: String, method: String, token: String, body: String?): Pair<Int, String> {
        val conn = URL(url).openConnection() as HttpURLConnection
        try {
            conn.requestMethod = method
            conn.connectTimeout = 15_000
            conn.readTimeout = 15_000
            conn.setRequestProperty("Authorization", "Bearer $token")
            conn.setRequestProperty("Accept", "application/vnd.github+json")
            if (body != null) {
                conn.doOutput = true
                conn.setRequestProperty("Content-Type", "application/json")
                conn.outputStream.use { it.write(body.toByteArray()) }
            }
            val code = conn.responseCode
            val text = (if (code in 200..299) conn.inputStream else conn.errorStream)
                ?.bufferedReader()?.use { it.readText() } ?: ""
            return code to text
        } finally {
            conn.disconnect()
        }
    }
}

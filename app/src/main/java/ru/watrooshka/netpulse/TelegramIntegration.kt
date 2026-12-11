package ru.watrooshka.netpulse

import android.content.Context
import android.security.keystore.KeyGenParameterSpec
import android.security.keystore.KeyProperties
import android.util.Base64
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Modifier
import androidx.compose.ui.text.input.PasswordVisualTransformation
import androidx.compose.ui.unit.dp
import kotlinx.coroutines.*
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import org.json.JSONObject
import java.net.HttpURLConnection
import java.net.URL
import java.security.KeyStore
import javax.crypto.Cipher
import javax.crypto.KeyGenerator
import javax.crypto.SecretKey
import javax.crypto.spec.GCMParameterSpec

private object TelegramSecrets {
    private const val ALIAS = "netpulse_telegram_key"
    private const val PREFS = "telegram_secure"
    private fun key(): SecretKey {
        val ks = KeyStore.getInstance("AndroidKeyStore").apply { load(null) }
        (ks.getKey(ALIAS, null) as? SecretKey)?.let { return it }
        return KeyGenerator.getInstance(KeyProperties.KEY_ALGORITHM_AES, "AndroidKeyStore").run {
            init(KeyGenParameterSpec.Builder(ALIAS, KeyProperties.PURPOSE_ENCRYPT or KeyProperties.PURPOSE_DECRYPT)
                .setBlockModes(KeyProperties.BLOCK_MODE_GCM)
                .setEncryptionPaddings(KeyProperties.ENCRYPTION_PADDING_NONE)
                .setRandomizedEncryptionRequired(true).build())
            generateKey()
        }
    }
    fun save(ctx: Context, token: String) {
        val p = ctx.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
        if (token.isBlank()) { p.edit().remove("token").remove("iv").apply(); return }
        val c = Cipher.getInstance("AES/GCM/NoPadding")
        c.init(Cipher.ENCRYPT_MODE, key())
        val bytes = c.doFinal(token.trim().toByteArray(Charsets.UTF_8))
        p.edit().putString("iv", Base64.encodeToString(c.iv, Base64.NO_WRAP))
            .putString("token", Base64.encodeToString(bytes, Base64.NO_WRAP)).apply()
    }
    fun read(ctx: Context): String? = try {
        val p = ctx.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
        val iv = Base64.decode(p.getString("iv", null), Base64.NO_WRAP)
        val data = Base64.decode(p.getString("token", null), Base64.NO_WRAP)
        Cipher.getInstance("AES/GCM/NoPadding").run {
            init(Cipher.DECRYPT_MODE, key(), GCMParameterSpec(128, iv))
            String(doFinal(data), Charsets.UTF_8)
        }
    } catch (_: Exception) { null }
}

private object TelegramApi {
    private fun call(token: String, method: String, payload: JSONObject? = null): JSONObject {
        val c = URL("https://api.telegram.org/bot$token/$method").openConnection() as HttpURLConnection
        try {
            c.requestMethod = if (payload == null) "GET" else "POST"
            c.connectTimeout = 12000; c.readTimeout = 12000
            if (payload != null) {
                c.doOutput = true
                c.setRequestProperty("Content-Type", "application/json; charset=utf-8")
                c.outputStream.use { it.write(payload.toString().toByteArray(Charsets.UTF_8)) }
            }
            val stream = if (c.responseCode in 200..299) c.inputStream else c.errorStream
            val result = JSONObject(stream.bufferedReader().use { it.readText() })
            check(result.optBoolean("ok")) { result.optString("description", "Telegram API error") }
            return result
        } finally { c.disconnect() }
    }
    fun detect(token: String): String {
        val webhook = call(token, "getWebhookInfo").optJSONObject("result")
        val webhookUrl = webhook?.optString("url").orEmpty()
        if (webhookUrl.isNotBlank()) {
            error("У бота включён webhook. Для получения Chat ID через приложение нужен режим polling. Отключи webhook у этого бота и повтори.")
        }
        val allowed = org.json.JSONArray()
            .put("message").put("edited_message")
            .put("channel_post").put("edited_channel_post")
        val updates = call(token, "getUpdates",
            JSONObject().put("timeout", 0).put("allowed_updates", allowed)
        ).optJSONArray("result") ?: error("Telegram не вернул список обновлений.")
        for (i in updates.length() - 1 downTo 0) {
            val update = updates.optJSONObject(i) ?: continue
            val message = update.optJSONObject("message")
                ?: update.optJSONObject("edited_message")
                ?: update.optJSONObject("channel_post")
                ?: update.optJSONObject("edited_channel_post")
            val chat = message?.optJSONObject("chat")
                ?: update.optJSONObject("my_chat_member")?.optJSONObject("chat")
            val id = chat?.opt("id")?.toString()
            if (!id.isNullOrBlank()) return id
        }
        error("Telegram пока не передал сообщение боту. Открой личный чат именно с этим ботом, нажми Start или отправь /start, дождись ответа бота и снова нажми «Получить Chat ID».")
    }
    fun send(token: String, chat: String, text: String) {
        call(token, "sendMessage", JSONObject().put("chat_id", chat).put("text", text))
    }
}

object TelegramStatusNotifier {
    private val mutex = Mutex()
    suspend fun onResult(ctx: Context, verdict: Verdict, network: String, source: CheckSource) {
        mutex.withLock {
            val p = ctx.getSharedPreferences("telegram_secure", Context.MODE_PRIVATE)
            val old = p.getString("last_status", null)
            if (old == null) { p.edit().putString("last_status", verdict.name).apply(); return }
            if (old == verdict.name) return
            val token = TelegramSecrets.read(ctx)
            val chat = p.getString("chat_id", null)
            if (!p.getBoolean("enabled", false) || token.isNullOrBlank()) {
                p.edit().putString("last_status", verdict.name).apply(); return
            }
            if (chat.isNullOrBlank()) return
            val oldName = label(runCatching { Verdict.valueOf(old) }.getOrNull())
            val newName = label(verdict)
            val time = java.text.SimpleDateFormat("dd.MM.yyyy HH:mm:ss", java.util.Locale.getDefault()).format(java.util.Date())
            val text = "🔔 Изменение состояния сети\n\n$oldName → $newName\nСеть: $network\nПроверка: ${source.label}\nВремя: $time"
            try {
                withContext(Dispatchers.IO) { TelegramApi.send(token, chat, text) }
                p.edit().putString("last_status", verdict.name).apply()
            } catch (_: Exception) { /* повтор при следующей проверке */ }
        }
    }
    private fun label(v: Verdict?): String = when (v) {
        Verdict.NO_INTERNET -> "Нет интернета"
        Verdict.WHITELIST -> "Белый список"
        Verdict.NORMAL -> "Обычный интернет"
        Verdict.VPN_OR_ABROAD -> "VPN / вне РФ"
        Verdict.THROTTLED -> "Скорость ограничена"
        else -> "Неизвестный статус"
    }
}

@Composable
fun TelegramSettingsCard() {
    val ctx = androidx.compose.ui.platform.LocalContext.current
    val p = remember { ctx.getSharedPreferences("telegram_secure", Context.MODE_PRIVATE) }
    val scope = rememberCoroutineScope()
    var token by remember { mutableStateOf(TelegramSecrets.read(ctx).orEmpty()) }
    var chat by remember { mutableStateOf(p.getString("chat_id", "").orEmpty()) }
    var enabled by remember { mutableStateOf(p.getBoolean("enabled", false)) }
    var busy by remember { mutableStateOf(false) }
    var status by remember { mutableStateOf("Токен хранится на устройстве в зашифрованном виде.") }
    Card(Modifier.fillMaxWidth().padding(vertical = 8.dp), shape = RoundedCornerShape(16.dp),
        colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.surfaceVariant)) {
        Column(Modifier.padding(16.dp)) {
            Text("Telegram-уведомления", style = MaterialTheme.typography.titleMedium)
            Text("Сообщение отправляется только при изменении результата ручной, фоновой проверки или виджета.",
                style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
            Spacer(Modifier.height(8.dp))
            OutlinedTextField(token, { token = it }, Modifier.fillMaxWidth(), label = { Text("Bot Token") },
                singleLine = true, visualTransformation = PasswordVisualTransformation())
            Button(onClick = { TelegramSecrets.save(ctx, token); status = "Токен сохранён." },
                modifier = Modifier.fillMaxWidth()) { Text("Сохранить токен") }
            Text("Chat ID: ${chat.ifBlank { "не определён" }}", style = MaterialTheme.typography.bodySmall)
            OutlinedButton(enabled = !busy && token.isNotBlank(), onClick = {
                busy = true
                scope.launch {
                    status = try {
                        val id = withContext(Dispatchers.IO) { TelegramApi.detect(token.trim()) }
                        chat = id; p.edit().putString("chat_id", id).apply(); "Chat ID найден и сохранён."
                    } catch (e: Exception) { e.message ?: "Не удалось получить Chat ID" }
                    busy = false
                }
            }, modifier = Modifier.fillMaxWidth()) { Text(if (busy) "Получаю…" else "Получить Chat ID") }
            OutlinedButton(enabled = !busy && token.isNotBlank() && chat.isNotBlank(), onClick = {
                busy = true
                scope.launch {
                    status = try {
                        withContext(Dispatchers.IO) { TelegramApi.send(token.trim(), chat, "✅ Тестовое сообщение от NetPulse") }
                        "Тестовое сообщение отправлено."
                    } catch (e: Exception) { e.message ?: "Ошибка отправки" }
                    busy = false
                }
            }, modifier = Modifier.fillMaxWidth()) { Text("Отправить тест") }
            Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.SpaceBetween) {
                Text("Уведомлять об изменении статуса", Modifier.weight(1f))
                Switch(enabled, { enabled = it; p.edit().putBoolean("enabled", it).apply() })
            }
            Text(status, style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
        }
    }
}

package dev.yveskalume.yvedge.server.live

import dev.yveskalume.yvedge.server.db.Database
import dev.yveskalume.yvedge.server.db.query
import dev.yveskalume.yvedge.server.db.update
import kotlinx.serialization.Serializable
import java.net.ProxySelector
import java.net.URI
import java.net.URLEncoder
import java.net.http.HttpClient
import java.net.http.HttpRequest
import java.net.http.HttpResponse
import java.time.Duration

@Serializable
enum class NotificationKind { SETUP_CONFIRMED, SETUP_EXPIRED, SETUP_INVALIDATED, CONNECTION, INFO, PAPER }

@Serializable
data class AppNotification(
    val id: Long,
    val time: Long,
    val kind: NotificationKind,
    val title: String,
    val body: String,
    val setupId: String? = null,
    /** Telegram delivery result: null = not sent, "sent", or an error. */
    val telegram: String? = null,
)

/** Sends a Telegram message; returns null on success or an error description. Tests use a fake. */
fun interface TelegramSender {
    fun send(botToken: String, chatId: String, text: String): String?
}

class HttpTelegramSender : TelegramSender {
    private val client = HttpClient.newBuilder().proxy(ProxySelector.getDefault()).connectTimeout(Duration.ofSeconds(10)).build()

    override fun send(botToken: String, chatId: String, text: String): String? = try {
        val body = "chat_id=" + URLEncoder.encode(chatId, Charsets.UTF_8) + "&text=" + URLEncoder.encode(text, Charsets.UTF_8)
        val req = HttpRequest.newBuilder(URI.create("https://api.telegram.org/bot$botToken/sendMessage"))
            .timeout(Duration.ofSeconds(15)).header("Content-Type", "application/x-www-form-urlencoded")
            .POST(HttpRequest.BodyPublishers.ofString(body)).build()
        val res = client.send(req, HttpResponse.BodyHandlers.ofString())
        // Never echo the URL (it contains the bot token).
        if (res.statusCode() == 200) null else "Telegram returned HTTP ${res.statusCode()}"
    } catch (e: Exception) {
        "Telegram request failed (${e::class.simpleName})"
    }
}

/**
 * In-app notification log (persisted) with optional Telegram delivery. The browser shows new
 * entries as toasts and, when allowed, as desktop notifications. Duplicates are suppressed by
 * (kind, setup) so the same signal is never announced twice.
 */
class NotificationCenter(
    private val db: Database,
    private val credentials: CredentialStore,
    private val telegram: TelegramSender,
    private val telegramChat: () -> String?,
) {
    fun list(after: Long = 0, limit: Int = 100): List<AppNotification> = db.read { c ->
        c.query("SELECT * FROM notifications WHERE id > ? ORDER BY id DESC LIMIT ?", after, limit) { rs ->
            AppNotification(rs.getLong("id"), rs.getLong("time"), NotificationKind.valueOf(rs.getString("kind")), rs.getString("title"),
                rs.getString("body"), rs.getString("setup_id"), rs.getString("telegram"))
        }
    }

    @Synchronized
    fun post(time: Long, kind: NotificationKind, title: String, body: String, setupId: String? = null, toTelegram: Boolean = false): AppNotification? {
        if (setupId != null) {
            val dup = db.read { c -> c.query("SELECT 1 FROM notifications WHERE kind = ? AND setup_id = ?", kind.name, setupId) { 1 }.isNotEmpty() }
            if (dup) return null
        }
        var tg: String? = null
        if (toTelegram) {
            val token = credentials.get(TELEGRAM_TOKEN)
            val chat = telegramChat()
            tg = if (token.isNullOrBlank() || chat.isNullOrBlank()) "not configured" else (telegram.send(token, chat, "$title\n$body") ?: "sent")
        }
        val id = db.transaction { c ->
            c.update("INSERT INTO notifications(time, kind, title, body, setup_id, telegram) VALUES (?,?,?,?,?,?)", time, kind.name, title, body, setupId, tg)
            c.query("SELECT last_insert_rowid()") { it.getLong(1) }.first()
        }
        return AppNotification(id, time, kind, title, body, setupId, tg)
    }

    fun testTelegram(): String {
        val token = credentials.get(TELEGRAM_TOKEN) ?: return "No Telegram bot token saved"
        val chat = telegramChat()?.takeIf { it.isNotBlank() } ?: return "No Telegram chat id set"
        return telegram.send(token, chat, "YvEdge test message: notifications are working.") ?: "sent"
    }

    companion object {
        const val TELEGRAM_TOKEN = "telegram.botToken"
    }
}

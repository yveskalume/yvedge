package dev.yveskalume.yvedge.server.live

import dev.yveskalume.yvedge.server.AppJson
import dev.yveskalume.yvedge.server.db.BarStore
import dev.yveskalume.yvedge.server.db.InstrumentStore
import dev.yveskalume.yvedge.server.db.KeyValueStore
import kotlinx.coroutines.CoroutineScope
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.jsonPrimitive
import java.net.ProxySelector
import java.net.URI
import java.net.URLEncoder
import java.net.http.HttpClient
import java.net.http.HttpRequest
import java.net.http.HttpResponse
import java.time.Duration

@Serializable
data class LiveSettings(
    val provider: String = "ctrader",
    /** "demo" or "live" cTrader environment. Live accounts are still read-only here. */
    val environment: String = "demo",
    val accountId: Long? = null,
)

/** Which secrets are stored, never their values. */
@Serializable
data class CredentialStatus(
    val store: String,
    val secure: Boolean,
    val clientId: Boolean,
    val clientSecret: Boolean,
    val accessToken: Boolean,
    val refreshToken: Boolean,
    val telegramBotToken: Boolean,
)

@Serializable
data class CredentialUpdate(
    val clientId: String? = null,
    val clientSecret: String? = null,
    val accessToken: String? = null,
    val refreshToken: String? = null,
    val telegramBotToken: String? = null,
    /** Keys to delete: clientId, clientSecret, accessToken, refreshToken, telegramBotToken. */
    val clear: List<String> = emptyList(),
)

/** Exchanges an OAuth code at cTrader's token endpoint. Tests use a fake. */
fun interface TokenExchanger {
    fun exchange(url: String): String
}

class HttpTokenExchanger : TokenExchanger {
    private val client = HttpClient.newBuilder().proxy(ProxySelector.getDefault()).connectTimeout(Duration.ofSeconds(15)).build()
    override fun exchange(url: String): String =
        client.send(HttpRequest.newBuilder(URI.create(url)).timeout(Duration.ofSeconds(30)).GET().build(), HttpResponse.BodyHandlers.ofString()).body()
}

/** Connects providers to [LiveMarketService] using stored settings and credentials. */
class LiveController(
    private val settingsStore: KeyValueStore,
    private val credentials: CredentialStore,
    private val instruments: InstrumentStore,
    private val bars: BarStore,
    private val live: LiveMarketService,
    private val scope: CoroutineScope,
    private val tokens: TokenExchanger = HttpTokenExchanger(),
) {
    fun settings(): LiveSettings = settingsStore.get(KEY)?.let { AppJson.decodeFromJsonElement(LiveSettings.serializer(), it) } ?: LiveSettings()

    fun saveSettings(s: LiveSettings): LiveSettings {
        require(s.provider == "ctrader") { "Unknown provider ${s.provider}" }
        require(s.environment in setOf("demo", "live")) { "Environment must be demo or live" }
        settingsStore.put(KEY, AppJson.encodeToJsonElement(LiveSettings.serializer(), s))
        return s
    }

    fun credentialStatus() = CredentialStatus(
        store = credentials.description, secure = credentials.secure,
        clientId = has(CLIENT_ID), clientSecret = has(CLIENT_SECRET), accessToken = has(ACCESS), refreshToken = has(REFRESH),
        telegramBotToken = has(NotificationCenter.TELEGRAM_TOKEN),
    )

    private fun has(k: String) = !credentials.get(k).isNullOrBlank()

    fun updateCredentials(u: CredentialUpdate): CredentialStatus {
        val map = mapOf("clientId" to CLIENT_ID, "clientSecret" to CLIENT_SECRET, "accessToken" to ACCESS, "refreshToken" to REFRESH, "telegramBotToken" to NotificationCenter.TELEGRAM_TOKEN)
        u.clear.forEach { k -> map[k]?.let { credentials.set(it, null) } ?: throw IllegalArgumentException("Unknown credential $k") }
        u.clientId?.trim()?.takeIf { it.isNotEmpty() }?.let { credentials.set(CLIENT_ID, it) }
        u.clientSecret?.trim()?.takeIf { it.isNotEmpty() }?.let { credentials.set(CLIENT_SECRET, it) }
        u.accessToken?.trim()?.takeIf { it.isNotEmpty() }?.let { credentials.set(ACCESS, it) }
        u.refreshToken?.trim()?.takeIf { it.isNotEmpty() }?.let { credentials.set(REFRESH, it) }
        u.telegramBotToken?.trim()?.takeIf { it.isNotEmpty() }?.let { credentials.set(NotificationCenter.TELEGRAM_TOKEN, it) }
        return credentialStatus()
    }

    /** cTrader authorization URL. Scope "accounts" grants read-only access (no trading). */
    fun authUrl(redirectUri: String): String {
        val id = credentials.get(CLIENT_ID) ?: throw IllegalArgumentException("Save your cTrader Open API client ID first")
        return "${CTraderProvider.AUTH_URI}?client_id=${enc(id)}&redirect_uri=${enc(redirectUri)}&scope=accounts"
    }

    /** Exchanges the code returned to the redirect URI for tokens and stores them. */
    fun completeOAuth(code: String, redirectUri: String) {
        val id = credentials.get(CLIENT_ID) ?: throw IllegalArgumentException("Client ID missing")
        val secret = credentials.get(CLIENT_SECRET) ?: throw IllegalArgumentException("Client secret missing")
        val body = tokens.exchange("${CTraderProvider.TOKEN_URI}?grant_type=authorization_code&code=${enc(code)}&redirect_uri=${enc(redirectUri)}&client_id=${enc(id)}&client_secret=${enc(secret)}")
        val json = runCatching { AppJson.parseToJsonElement(body) as JsonObject }.getOrNull() ?: throw IllegalStateException("Unexpected token response from cTrader")
        fun field(vararg names: String) = names.firstNotNullOfOrNull { n -> json[n]?.jsonPrimitive?.content?.takeIf { it.isNotBlank() && it != "null" } }
        val access = field("accessToken", "access_token")
            ?: throw IllegalStateException("cTrader did not return an access token: ${field("description", "error_description", "errorCode", "error") ?: "no reason given"}")
        credentials.set(ACCESS, access)
        field("refreshToken", "refresh_token")?.let { credentials.set(REFRESH, it) }
    }

    fun connect() {
        val s = settings()
        for (k in listOf(CLIENT_ID, CLIENT_SECRET, ACCESS)) require(has(k)) { "cTrader credentials are incomplete: client ID, client secret and access token are required" }
        val provider = CTraderProvider(
            settings = {
                CTraderSettings(
                    host = if (s.environment == "live") CTraderProvider.LIVE_HOST else CTraderProvider.DEMO_HOST,
                    demo = s.environment != "live",
                    clientId = credentials.get(CLIENT_ID)!!, clientSecret = credentials.get(CLIENT_SECRET)!!,
                    accessToken = credentials.get(ACCESS)!!, refreshToken = credentials.get(REFRESH), accountId = s.accountId,
                )
            },
            onTokensRefreshed = { a, r -> credentials.set(ACCESS, a); credentials.set(REFRESH, r) },
        )
        live.start(provider, instruments.all())
    }

    fun simulate(from: Long, speed: Double) {
        require(instruments.all().any { bars.timeAfter(it.symbol, from) != null }) { "No stored data after the chosen start; import history first" }
        live.start(SimulatedLiveProvider(bars, from, speed, scope), instruments.all())
    }

    fun disconnect() = live.stop()

    private fun enc(s: String) = URLEncoder.encode(s, Charsets.UTF_8)

    companion object {
        const val KEY = "live"
        const val CLIENT_ID = "ctrader.clientId"
        const val CLIENT_SECRET = "ctrader.clientSecret"
        const val ACCESS = "ctrader.accessToken"
        const val REFRESH = "ctrader.refreshToken"
    }
}

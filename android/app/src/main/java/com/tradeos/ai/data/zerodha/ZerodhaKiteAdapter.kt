package com.tradeos.ai.data.zerodha

import com.google.gson.JsonParser
import com.tradeos.ai.core.model.Candle
import com.tradeos.ai.core.model.ConnectionHealth
import com.tradeos.ai.core.model.DataSourceTag
import com.tradeos.ai.core.model.InstrumentInfo
import com.tradeos.ai.core.model.MarketTick
import com.tradeos.ai.core.model.Timeframe
import com.tradeos.ai.core.network.LiteHttpClient
import com.tradeos.ai.core.network.LiteWebSocketClient
import com.tradeos.ai.core.time.NseSessionCalendar
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharedFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asSharedFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import java.io.BufferedReader
import java.io.StringReader
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.security.MessageDigest
import java.text.SimpleDateFormat
import java.util.Locale
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger

/**
 * Authorised Zerodha Kite Connect v3 Market Data Adapter (API 21+ Ultra-Lite Edition).
 * Uses zero-bloat native HTTPS & RFC-6455 WebSocket transport; contains ZERO live-order endpoints.
 */
class ZerodhaKiteAdapter(
    private val baseUrl: String = "https://api.kite.trade",
    private val wsBaseUrl: String = "wss://ws.kite.trade",
    private val scope: CoroutineScope = CoroutineScope(Dispatchers.IO)
) {
    companion object {
        private const val KITE_VERSION = "3"
        private const val MIN_HISTORICAL_INTERVAL_MS = 350L
        private const val MIN_QUOTE_INTERVAL_MS = 110L

        fun computeSessionChecksum(apiKey: String, requestToken: String, apiSecret: String): String {
            val digest = MessageDigest.getInstance("SHA-256")
            val bytes = digest.digest((apiKey + requestToken + apiSecret).toByteArray(Charsets.UTF_8))
            return bytes.joinToString("") { "%02x".format(it) }
        }

        fun parseBinaryTickPacket(
            bytes: ByteArray,
            symbolResolver: (Long) -> String = { "NIFTYBEES" },
            receivedAtMs: Long = System.currentTimeMillis()
        ): List<MarketTick> {
            if (bytes.size <= 2) return emptyList()
            val buf = ByteBuffer.wrap(bytes).order(ByteOrder.BIG_ENDIAN)
            val numPackets = (buf.short.toInt() and 0xFFFF)
            val ticks = ArrayList<MarketTick>(numPackets)

            for (i in 0 until numPackets) {
                if (buf.remaining() < 2) break
                val packetLen = (buf.short.toInt() and 0xFFFF)
                if (packetLen < 8 || buf.remaining() < packetLen) break

                val sliceStart = buf.position()
                val instrumentToken = (buf.int.toLong() and 0xFFFFFFFFL)
                val lastPriceInr = buf.int.toDouble() / 100.0

                var ltq = 0L
                var avgPrice = lastPriceInr
                var cumVolume = 0L
                var exchangeTsMs = receivedAtMs

                if (packetLen >= 44) {
                    ltq = (buf.int.toLong() and 0xFFFFFFFFL)
                    avgPrice = buf.int.toDouble() / 100.0
                    cumVolume = (buf.int.toLong() and 0xFFFFFFFFL)
                    repeat(6) { buf.int }
                }
                if (packetLen >= 64) {
                    repeat(4) { buf.int }
                    val exchEpochSec = (buf.int.toLong() and 0xFFFFFFFFL)
                    if (exchEpochSec > 1_000_000_000L) {
                        exchangeTsMs = exchEpochSec * 1000L
                    }
                }
                if (lastPriceInr > 0.0) {
                    ticks.add(
                        MarketTick(
                            instrumentToken = instrumentToken,
                            symbol = symbolResolver(instrumentToken),
                            lastPrice = lastPriceInr,
                            lastTradedQuantity = ltq,
                            cumulativeVolume = cumVolume,
                            averageTradePrice = avgPrice,
                            exchangeTimestampMs = exchangeTsMs,
                            receivedAtMs = receivedAtMs,
                            source = DataSourceTag.ZERODHA_LIVE
                        )
                    )
                }
                buf.position(sliceStart + packetLen)
            }
            return ticks
        }
    }

    sealed class AdapterResult<out T> {
        data class Success<T>(val value: T) : AdapterResult<T>()
        data class SessionExpired(val message: String) : AdapterResult<Nothing>()
        data class RateLimited(val retryAfterMs: Long, val message: String) : AdapterResult<Nothing>()
        data class CredentialsMissing(val message: String) : AdapterResult<Nothing>()
        data class Failure(val code: Int?, val message: String) : AdapterResult<Nothing>()
    }

    data class QuoteSnapshot(
        val instrumentToken: Long,
        val symbol: String,
        val lastPrice: Double,
        val volume: Long,
        val averagePrice: Double,
        val timestampMs: Long
    )

    private val _connectionHealth = MutableStateFlow(ConnectionHealth.OFFLINE_REPLAY)
    val connectionHealth: StateFlow<ConnectionHealth> = _connectionHealth.asStateFlow()

    private val _tickStream = MutableSharedFlow<MarketTick>(extraBufferCapacity = 256)
    val tickStream: SharedFlow<MarketTick> = _tickStream.asSharedFlow()

    private val rateMutex = Mutex()
    private var lastHistoricalCallMs = 0L
    private var lastQuoteCallMs = 0L

    @Volatile private var apiKey: String = ""
    @Volatile private var accessToken: String = ""
    @Volatile private var resolvedNiftyBees: InstrumentInfo? = null

    private var webSocket: LiteWebSocketClient? = null
    private var reconnectJob: Job? = null
    private val shouldStayConnected = AtomicBoolean(false)
    private val reconnectAttempts = AtomicInteger(0)
    private val subscribedTokens = LinkedHashSet<Long>()

    fun configureCredentials(newApiKey: String, newAccessToken: String) {
        this.apiKey = newApiKey.trim()
        this.accessToken = newAccessToken.trim()
        if (hasCredentials()) {
            if (_connectionHealth.value == ConnectionHealth.OFFLINE_REPLAY) {
                _connectionHealth.value = ConnectionHealth.DISCONNECTED
            }
        } else {
            disconnectWebSocket()
            _connectionHealth.value = ConnectionHealth.OFFLINE_REPLAY
        }
    }

    fun hasCredentials(): Boolean = apiKey.isNotBlank() && accessToken.isNotBlank()

    fun buildOfficialLoginUrl(customApiKey: String = apiKey): String {
        require(customApiKey.isNotBlank()) { "Zerodha API key is required to construct official Kite Connect login URL." }
        return "https://kite.zerodha.com/connect/login?v=3&api_key=${customApiKey.trim()}"
    }

    suspend fun exchangeRequestToken(
        kiteApiKey: String,
        requestToken: String,
        kiteApiSecret: String
    ): AdapterResult<String> = withContext(Dispatchers.IO) {
        if (kiteApiKey.isBlank() || requestToken.isBlank() || kiteApiSecret.isBlank()) {
            return@withContext AdapterResult.CredentialsMissing("API key, request_token, and API secret are required.")
        }
        val checksum = computeSessionChecksum(kiteApiKey.trim(), requestToken.trim(), kiteApiSecret.trim())
        try {
            val resp = LiteHttpClient.postForm(
                url = "$baseUrl/session/token",
                formFields = mapOf(
                    "api_key" to kiteApiKey.trim(),
                    "request_token" to requestToken.trim(),
                    "checksum" to checksum
                ),
                headers = mapOf("X-Kite-Version" to KITE_VERSION)
            )
            if (!resp.isSuccessful) return@withContext mapHttpError(resp.code, resp.body)
            val root = JsonParser.parseString(resp.body).asJsonObject
            val token = root.getAsJsonObject("data")?.get("access_token")?.asString
                ?: return@withContext AdapterResult.Failure(resp.code, "Missing access_token in Kite response.")
            configureCredentials(kiteApiKey, token)
            AdapterResult.Success(token)
        } catch (e: Exception) {
            AdapterResult.Failure(null, "Network error during session exchange: ${e.message}")
        }
    }

    suspend fun resolveNiftyBeesInstrument(
        exchange: String = "NSE",
        symbol: String = "NIFTYBEES"
    ): AdapterResult<InstrumentInfo> = withContext(Dispatchers.IO) {
        resolvedNiftyBees?.let { cached ->
            if (cached.tradingSymbol == symbol && cached.exchange == exchange) {
                return@withContext AdapterResult.Success(cached)
            }
        }
        if (!hasCredentials()) {
            return@withContext AdapterResult.CredentialsMissing("Zerodha Kite credentials unavailable; operating in offline replay mode.")
        }
        throttleQuoteRateLimit()
        try {
            val resp = LiteHttpClient.get("$baseUrl/instruments/$exchange", authHeaders())
            if (!resp.isSuccessful) return@withContext mapHttpError(resp.code, resp.body)
            val parsed = parseInstrumentCsv(resp.body, exchange, symbol)
                ?: return@withContext AdapterResult.Failure(resp.code, "Instrument $exchange:$symbol not found in Kite dump.")
            resolvedNiftyBees = parsed
            _connectionHealth.value = ConnectionHealth.CONNECTED
            AdapterResult.Success(parsed)
        } catch (e: Exception) {
            AdapterResult.Failure(null, "Instrument discovery failed: ${e.message}")
        }
    }

    fun parseInstrumentCsv(csvText: String, targetExchange: String, targetSymbol: String): InstrumentInfo? {
        val reader = BufferedReader(StringReader(csvText))
        val header = reader.readLine()?.split(",")?.map { it.trim().lowercase() } ?: return null
        val tokenIdx = header.indexOf("instrument_token")
        val exchTokenIdx = header.indexOf("exchange_token")
        val symIdx = header.indexOf("tradingsymbol")
        val nameIdx = header.indexOf("name")
        val tickIdx = header.indexOf("tick_size")
        val lotIdx = header.indexOf("lot_size")
        val typeIdx = header.indexOf("instrument_type")
        val exchIdx = header.indexOf("exchange")
        if (tokenIdx < 0 || symIdx < 0) return null

        var line: String?
        while (reader.readLine().also { line = it } != null) {
            val cols = splitCsvLine(line!!)
            if (cols.size <= maxOf(tokenIdx, symIdx)) continue
            val sym = cols[symIdx].trim().removeSurrounding("\"")
            val exch = if (exchIdx in cols.indices) cols[exchIdx].trim().removeSurrounding("\"") else targetExchange
            if (sym.equals(targetSymbol, ignoreCase = true) && exch.equals(targetExchange, ignoreCase = true)) {
                val instToken = cols[tokenIdx].trim().toLongOrNull() ?: continue
                val exchToken = if (exchTokenIdx in cols.indices) cols[exchTokenIdx].trim().toLongOrNull() ?: 0L else 0L
                val name = if (nameIdx in cols.indices) cols[nameIdx].trim().removeSurrounding("\"") else targetSymbol
                val tick = if (tickIdx in cols.indices) cols[tickIdx].trim().toDoubleOrNull() ?: 0.01 else 0.01
                val lot = if (lotIdx in cols.indices) cols[lotIdx].trim().toIntOrNull() ?: 1 else 1
                val instType = if (typeIdx in cols.indices) cols[typeIdx].trim().removeSurrounding("\"") else "EQ"
                return InstrumentInfo(
                    instrumentToken = instToken,
                    exchangeToken = exchToken,
                    tradingSymbol = sym.uppercase(),
                    exchange = exch.uppercase(),
                    name = name,
                    tickSize = tick,
                    lotSize = lot,
                    instrumentType = instType,
                    resolvedAtMs = System.currentTimeMillis(),
                    source = "ZERODHA_LIVE"
                )
            }
        }
        return null
    }

    suspend fun fetchHistoricalCandles(
        instrumentToken: Long,
        symbol: String = "NIFTYBEES",
        exchange: String = "NSE",
        timeframe: Timeframe,
        fromEpochMs: Long,
        toEpochMs: Long
    ): AdapterResult<List<Candle>> = withContext(Dispatchers.IO) {
        if (!hasCredentials()) {
            return@withContext AdapterResult.CredentialsMissing("Zerodha credentials not configured.")
        }
        throttleHistoricalRateLimit()
        val kiteInterval = when (timeframe) {
            Timeframe.M5 -> "5minute"
            Timeframe.M15 -> "15minute"
            Timeframe.M30 -> "30minute"
            Timeframe.H1 -> "60minute"
            Timeframe.D1 -> "day"
        }
        val fromStr = LiteHttpClient.encodeQueryParam(NseSessionCalendar.formatKiteQueryParam(fromEpochMs))
        val toStr = LiteHttpClient.encodeQueryParam(NseSessionCalendar.formatKiteQueryParam(toEpochMs))
        val url = "$baseUrl/instruments/historical/$instrumentToken/$kiteInterval?from=$fromStr&to=$toStr"
        try {
            val resp = LiteHttpClient.get(url, authHeaders())
            if (!resp.isSuccessful) return@withContext mapHttpError(resp.code, resp.body)
            val candles = parseHistoricalCandlesJson(
                jsonText = resp.body,
                instrumentToken = instrumentToken,
                symbol = symbol,
                exchange = exchange,
                timeframe = timeframe,
                nowMs = System.currentTimeMillis()
            )
            _connectionHealth.value = ConnectionHealth.CONNECTED
            AdapterResult.Success(candles)
        } catch (e: Exception) {
            AdapterResult.Failure(null, "Historical fetch error: ${e.message}")
        }
    }

    fun parseHistoricalCandlesJson(
        jsonText: String,
        instrumentToken: Long,
        symbol: String,
        exchange: String,
        timeframe: Timeframe,
        nowMs: Long
    ): List<Candle> {
        val root = JsonParser.parseString(jsonText).asJsonObject
        val rows = root.getAsJsonObject("data")?.getAsJsonArray("candles") ?: return emptyList()
        val result = ArrayList<Candle>(rows.size())
        for (elem in rows) {
            val arr = elem.asJsonArray
            if (arr.size() < 6) continue
            val tsStr = arr[0].asString
            val openMs = parseKiteTimestampMs(tsStr) ?: continue
            val closeMs = openMs + timeframe.durationMs
            val candle = Candle(
                instrumentToken = instrumentToken,
                symbol = symbol,
                exchange = exchange,
                timeframe = timeframe,
                openTimeMs = openMs,
                closeTimeMs = closeMs,
                open = arr[1].asDouble,
                high = arr[2].asDouble,
                low = arr[3].asDouble,
                close = arr[4].asDouble,
                volume = arr[5].asLong,
                dataSource = DataSourceTag.ZERODHA_HISTORICAL,
                isComplete = closeMs <= nowMs
            )
            if (candle.isValid()) result.add(candle)
        }
        return result
    }

    suspend fun fetchQuote(exchange: String = "NSE", symbol: String = "NIFTYBEES"): AdapterResult<QuoteSnapshot> =
        withContext(Dispatchers.IO) {
            if (!hasCredentials()) {
                return@withContext AdapterResult.CredentialsMissing("Zerodha credentials not configured.")
            }
            throttleQuoteRateLimit()
            val key = "$exchange:$symbol"
            val url = "$baseUrl/quote?i=${LiteHttpClient.encodeQueryParam(key)}"
            try {
                val resp = LiteHttpClient.get(url, authHeaders())
                if (!resp.isSuccessful) return@withContext mapHttpError(resp.code, resp.body)
                val dataObj = JsonParser.parseString(resp.body).asJsonObject
                    .getAsJsonObject("data")
                    ?.getAsJsonObject(key)
                    ?: return@withContext AdapterResult.Failure(resp.code, "Missing quote payload for $key")

                val token = dataObj.get("instrument_token")?.asLong ?: 0L
                val ltp = dataObj.get("last_price")?.asDouble ?: 0.0
                val vol = dataObj.get("volume")?.asLong ?: 0L
                val avg = dataObj.get("average_price")?.asDouble ?: ltp
                if (ltp <= 0.0) return@withContext AdapterResult.Failure(resp.code, "Invalid zero LTP for $key")
                _connectionHealth.value = ConnectionHealth.CONNECTED
                AdapterResult.Success(QuoteSnapshot(token, symbol, ltp, vol, avg, System.currentTimeMillis()))
            } catch (e: Exception) {
                AdapterResult.Failure(null, "Quote fetch failed: ${e.message}")
            }
        }

    fun connectWebSocket(tokens: List<Long>) {
        if (!hasCredentials() || tokens.isEmpty()) {
            _connectionHealth.value = ConnectionHealth.OFFLINE_REPLAY
            return
        }
        synchronized(subscribedTokens) {
            subscribedTokens.clear()
            subscribedTokens.addAll(tokens)
        }
        shouldStayConnected.set(true)
        openSocketInternal()
    }

    fun disconnectWebSocket() {
        shouldStayConnected.set(false)
        reconnectJob?.cancel()
        webSocket?.close()
        webSocket = null
        _connectionHealth.value = if (hasCredentials()) ConnectionHealth.DISCONNECTED else ConnectionHealth.OFFLINE_REPLAY
    }

    private fun openSocketInternal() {
        val wsUrl = "$wsBaseUrl?api_key=$apiKey&access_token=$accessToken"
        webSocket?.close()
        val client = LiteWebSocketClient(
            wsUrl = wsUrl,
            onOpen = { ws ->
                reconnectAttempts.set(0)
                _connectionHealth.value = ConnectionHealth.CONNECTED
                val tokenList = synchronized(subscribedTokens) { subscribedTokens.toList() }
                if (tokenList.isNotEmpty()) {
                    val tokenArrayJson = tokenList.joinToString(",")
                    ws.sendText("""{"a":"subscribe","v":[$tokenArrayJson]}""")
                    ws.sendText("""{"a":"mode","v":["full",[$tokenArrayJson]]}""")
                }
            },
            onBinaryMessage = { bytes ->
                val parsed = parseBinaryTickPacket(
                    bytes = bytes,
                    symbolResolver = { tok ->
                        resolvedNiftyBees?.takeIf { it.instrumentToken == tok }?.tradingSymbol ?: "NIFTYBEES"
                    }
                )
                for (tick in parsed) _tickStream.tryEmit(tick)
            },
            onTextMessage = { text ->
                if (text.contains("TokenException", ignoreCase = true)) {
                    shouldStayConnected.set(false)
                    _connectionHealth.value = ConnectionHealth.SESSION_EXPIRED
                }
            },
            onFailureOrClose = { code, _ ->
                if (code == 403) {
                    shouldStayConnected.set(false)
                    _connectionHealth.value = ConnectionHealth.SESSION_EXPIRED
                } else if (shouldStayConnected.get()) {
                    _connectionHealth.value = ConnectionHealth.DEGRADED_RECONNECTING
                    scheduleReconnect()
                }
            }
        )
        webSocket = client
        client.connect()
    }

    private fun scheduleReconnect() {
        reconnectJob?.cancel()
        reconnectJob = scope.launch {
            val attempt = reconnectAttempts.incrementAndGet()
            val backoffMs = (1_000L * (1L shl attempt.coerceAtMost(5))).coerceAtMost(30_000L)
            delay(backoffMs)
            if (shouldStayConnected.get() && hasCredentials()) {
                openSocketInternal()
            }
        }
    }

    private fun authHeaders(): Map<String, String> = mapOf(
        "X-Kite-Version" to KITE_VERSION,
        "Authorization" to "token $apiKey:$accessToken"
    )

    private suspend fun throttleHistoricalRateLimit() {
        rateMutex.withLock {
            val now = System.currentTimeMillis()
            val wait = MIN_HISTORICAL_INTERVAL_MS - (now - lastHistoricalCallMs)
            if (wait > 0) delay(wait)
            lastHistoricalCallMs = System.currentTimeMillis()
        }
    }

    private suspend fun throttleQuoteRateLimit() {
        rateMutex.withLock {
            val now = System.currentTimeMillis()
            val wait = MIN_QUOTE_INTERVAL_MS - (now - lastQuoteCallMs)
            if (wait > 0) delay(wait)
            lastQuoteCallMs = System.currentTimeMillis()
        }
    }

    private fun mapHttpError(code: Int, body: String): AdapterResult<Nothing> {
        val errorType = runCatching { JsonParser.parseString(body).asJsonObject.get("error_type")?.asString.orEmpty() }.getOrDefault("")
        val msg = runCatching { JsonParser.parseString(body).asJsonObject.get("message")?.asString ?: body.take(180) }.getOrDefault(body.take(180))
        return when {
            code == 403 || errorType.equals("TokenException", ignoreCase = true) -> {
                _connectionHealth.value = ConnectionHealth.SESSION_EXPIRED
                AdapterResult.SessionExpired("Zerodha Kite session expired or invalid token: $msg")
            }
            code == 429 || errorType.equals("NetworkException", ignoreCase = true) -> {
                _connectionHealth.value = ConnectionHealth.RATE_LIMITED
                AdapterResult.RateLimited(1_500L, "Zerodha rate limit reached: $msg")
            }
            else -> AdapterResult.Failure(code, msg)
        }
    }

    private fun parseKiteTimestampMs(tsStr: String): Long? {
        // Normalize ISO "+05:30" -> "+0530" for SimpleDateFormat("yyyy-MM-dd'T'HH:mm:ssZ") (API 21+)
        val normalized = tsStr.trim().replace(Regex("""([+-]\d{2}):(\d{2})$"""), "$1$2")
        return try {
            val fmt = SimpleDateFormat("yyyy-MM-dd'T'HH:mm:ssZ", Locale.US)
            fmt.parse(normalized)?.time
        } catch (_: Exception) {
            null
        }
    }

    private fun splitCsvLine(line: String): List<String> {
        val out = ArrayList<String>(12)
        val sb = StringBuilder()
        var inQuotes = false
        for (ch in line) {
            when {
                ch == '"' -> inQuotes = !inQuotes
                ch == ',' && !inQuotes -> {
                    out.add(sb.toString())
                    sb.setLength(0)
                }
                else -> sb.append(ch)
            }
        }
        out.add(sb.toString())
        return out
    }
}

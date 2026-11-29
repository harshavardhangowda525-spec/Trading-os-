package com.tradeos.ai.data.zerodha

import com.google.gson.JsonParser
import com.tradeos.ai.core.model.Candle
import com.tradeos.ai.core.model.ConnectionHealth
import com.tradeos.ai.core.model.DataSourceTag
import com.tradeos.ai.core.model.InstrumentInfo
import com.tradeos.ai.core.model.MarketTick
import com.tradeos.ai.core.model.Timeframe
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
import okhttp3.FormBody
import okhttp3.HttpUrl.Companion.toHttpUrlOrNull
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.Response
import okhttp3.WebSocket
import okhttp3.WebSocketListener
import okio.ByteString
import java.io.BufferedReader
import java.io.StringReader
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.security.MessageDigest
import java.time.OffsetDateTime
import java.time.ZonedDateTime
import java.time.format.DateTimeFormatter
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger

/**
 * Authorised Zerodha Kite Connect v3 Market Data Adapter (Section 5).
 *
 * SECURITY & COMPLIANCE GUARANTEES:
 * 1. Uses ONLY documented Kite Connect v3 read-only market data endpoints (/instruments, /quote, /instruments/historical, wss://ws.kite.trade).
 * 2. Contains ZERO order-placement endpoints (/orders endpoints are completely absent by design).
 * 3. Performs ZERO password/OTP/TOTP automation; authentication uses official OAuth login URL + request_token exchange.
 * 4. Dynamically resolves NSE:NIFTYBEES instrument_token.
 * 5. Never fabricates live market prices; switches to explicit OFFLINE_REPLAY when credentials are absent or expired.
 */
class ZerodhaKiteAdapter(
    private val baseUrl: String = "https://api.kite.trade",
    private val wsBaseUrl: String = "wss://ws.kite.trade",
    private val httpClient: OkHttpClient = defaultOkHttpClient(),
    private val scope: CoroutineScope = CoroutineScope(Dispatchers.IO)
) {
    companion object {
        private const val KITE_VERSION = "3"
        private const val MIN_HISTORICAL_INTERVAL_MS = 350L // Respects Kite 3 req/sec historical rate limit
        private const val MIN_QUOTE_INTERVAL_MS = 110L      // Respects Kite 10 req/sec quote rate limit

        private val KITE_DATE_PARAM_FMT: DateTimeFormatter = DateTimeFormatter.ofPattern("yyyy-MM-dd HH:mm:ss")

        fun defaultOkHttpClient(): OkHttpClient = OkHttpClient.Builder()
            .connectTimeout(15, TimeUnit.SECONDS)
            .readTimeout(20, TimeUnit.SECONDS)
            .pingInterval(20, TimeUnit.SECONDS)
            .build()

        fun computeSessionChecksum(apiKey: String, requestToken: String, apiSecret: String): String {
            val digest = MessageDigest.getInstance("SHA-256")
            val bytes = digest.digest((apiKey + requestToken + apiSecret).toByteArray(Charsets.UTF_8))
            return bytes.joinToString("") { "%02x".format(it) }
        }

        /**
         * Parses official Kite Connect v3 binary WebSocket frames (Big-Endian).
         * Supports LTP (8B), Index/Quote (28B/44B), and Full (184B) packets; prices are in paise (1/100 INR).
         */
        fun parseBinaryTickPacket(
            bytes: ByteArray,
            symbolResolver: (Long) -> String = { "NIFTYBEES" },
            receivedAtMs: Long = System.currentTimeMillis()
        ): List<MarketTick> {
            if (bytes.size <= 2) {
                // 1-byte heartbeat ping frame from Kite Ticker
                return emptyList()
            }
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
                    buf.int // total buy qty
                    buf.int // total sell qty
                    buf.int // open
                    buf.int // high
                    buf.int // low
                    buf.int // close
                }

                if (packetLen >= 64) {
                    buf.int // last traded timestamp
                    buf.int // oi
                    buf.int // oi day high
                    buf.int // oi day low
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

    private var webSocket: WebSocket? = null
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

    /**
     * Exchanges an authorised OAuth request_token for an access_token via official POST /session/token.
     * Prefer executing this on the protected TradeOS Backend whenever deployed.
     */
    suspend fun exchangeRequestToken(
        kiteApiKey: String,
        requestToken: String,
        kiteApiSecret: String
    ): AdapterResult<String> = withContext(Dispatchers.IO) {
        if (kiteApiKey.isBlank() || requestToken.isBlank() || kiteApiSecret.isBlank()) {
            return@withContext AdapterResult.CredentialsMissing("API key, request_token, and API secret are required.")
        }
        val checksum = computeSessionChecksum(kiteApiKey.trim(), requestToken.trim(), kiteApiSecret.trim())
        val form = FormBody.Builder()
            .add("api_key", kiteApiKey.trim())
            .add("request_token", requestToken.trim())
            .add("checksum", checksum)
            .build()

        val req = Request.Builder()
            .url("$baseUrl/session/token")
            .header("X-Kite-Version", KITE_VERSION)
            .post(form)
            .build()

        try {
            httpClient.newCall(req).execute().use { resp ->
                val body = resp.body?.string().orEmpty()
                if (!resp.isSuccessful) {
                    return@withContext mapHttpError(resp.code, body)
                }
                val root = JsonParser.parseString(body).asJsonObject
                val token = root.getAsJsonObject("data")?.get("access_token")?.asString
                    ?: return@withContext AdapterResult.Failure(resp.code, "Missing access_token in Kite response.")
                configureCredentials(kiteApiKey, token)
                AdapterResult.Success(token)
            }
        } catch (e: Exception) {
            AdapterResult.Failure(null, "Network error during session exchange: ${e.message}")
        }
    }

    /**
     * Dynamically resolves NSE:NIFTYBEES from Zerodha's official /instruments/NSE CSV dump.
     */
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
        val req = authorizedGet("$baseUrl/instruments/$exchange")
        try {
            httpClient.newCall(req).execute().use { resp ->
                val body = resp.body?.string().orEmpty()
                if (!resp.isSuccessful) {
                    return@withContext mapHttpError(resp.code, body)
                }
                val parsed = parseInstrumentCsv(body, exchange, symbol)
                    ?: return@withContext AdapterResult.Failure(resp.code, "Instrument $exchange:$symbol not found in Kite dump.")
                resolvedNiftyBees = parsed
                _connectionHealth.value = ConnectionHealth.CONNECTED
                AdapterResult.Success(parsed)
            }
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
            val exch = if (exchIdx >= 0 && exchIdx < cols.size) cols[exchIdx].trim().removeSurrounding("\"") else targetExchange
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

    /**
     * Fetches historical OHLCV candlesticks via official Kite Connect v3 historical API.
     */
    suspend fun fetchHistoricalCandles(
        instrumentToken: Long,
        symbol: String = "NIFTYBEES",
        exchange: String = "NSE",
        timeframe: Timeframe,
        fromIst: ZonedDateTime,
        toIst: ZonedDateTime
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

        val url = ("$baseUrl/instruments/historical/$instrumentToken/$kiteInterval".toHttpUrlOrNull()
            ?: return@withContext AdapterResult.Failure(null, "Invalid historical URL"))
            .newBuilder()
            .addQueryParameter("from", fromIst.format(KITE_DATE_PARAM_FMT))
            .addQueryParameter("to", toIst.format(KITE_DATE_PARAM_FMT))
            .build()

        val req = authorizedGet(url.toString())
        try {
            httpClient.newCall(req).execute().use { resp ->
                val body = resp.body?.string().orEmpty()
                if (!resp.isSuccessful) {
                    return@withContext mapHttpError(resp.code, body)
                }
                val candles = parseHistoricalCandlesJson(
                    jsonText = body,
                    instrumentToken = instrumentToken,
                    symbol = symbol,
                    exchange = exchange,
                    timeframe = timeframe,
                    nowMs = System.currentTimeMillis()
                )
                _connectionHealth.value = ConnectionHealth.CONNECTED
                AdapterResult.Success(candles)
            }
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
            val o = arr[1].asDouble
            val h = arr[2].asDouble
            val l = arr[3].asDouble
            val c = arr[4].asDouble
            val v = arr[5].asLong
            val candle = Candle(
                instrumentToken = instrumentToken,
                symbol = symbol,
                exchange = exchange,
                timeframe = timeframe,
                openTimeMs = openMs,
                closeTimeMs = closeMs,
                open = o,
                high = h,
                low = l,
                close = c,
                volume = v,
                dataSource = DataSourceTag.ZERODHA_HISTORICAL,
                isComplete = closeMs <= nowMs
            )
            if (candle.isValid()) {
                result.add(candle)
            }
        }
        return result
    }

    /**
     * Fetches current Last Traded Price (LTP) and cumulative volume for NSE:NIFTYBEES.
     */
    suspend fun fetchQuote(exchange: String = "NSE", symbol: String = "NIFTYBEES"): AdapterResult<QuoteSnapshot> =
        withContext(Dispatchers.IO) {
            if (!hasCredentials()) {
                return@withContext AdapterResult.CredentialsMissing("Zerodha credentials not configured.")
            }
            throttleQuoteRateLimit()
            val key = "$exchange:$symbol"
            val url = ("$baseUrl/quote".toHttpUrlOrNull()
                ?: return@withContext AdapterResult.Failure(null, "Invalid quote URL"))
                .newBuilder()
                .addQueryParameter("i", key)
                .build()

            try {
                httpClient.newCall(authorizedGet(url.toString())).execute().use { resp ->
                    val body = resp.body?.string().orEmpty()
                    if (!resp.isSuccessful) {
                        return@withContext mapHttpError(resp.code, body)
                    }
                    val dataObj = JsonParser.parseString(body).asJsonObject
                        .getAsJsonObject("data")
                        ?.getAsJsonObject(key)
                        ?: return@withContext AdapterResult.Failure(resp.code, "Missing quote payload for $key")

                    val token = dataObj.get("instrument_token")?.asLong ?: 0L
                    val ltp = dataObj.get("last_price")?.asDouble ?: 0.0
                    val vol = dataObj.get("volume")?.asLong ?: 0L
                    val avg = dataObj.get("average_price")?.asDouble ?: ltp
                    if (ltp <= 0.0) {
                        return@withContext AdapterResult.Failure(resp.code, "Invalid zero LTP returned for $key")
                    }
                    _connectionHealth.value = ConnectionHealth.CONNECTED
                    AdapterResult.Success(
                        QuoteSnapshot(
                            instrumentToken = token,
                            symbol = symbol,
                            lastPrice = ltp,
                            volume = vol,
                            averagePrice = avg,
                            timestampMs = System.currentTimeMillis()
                        )
                    )
                }
            } catch (e: Exception) {
                AdapterResult.Failure(null, "Quote fetch failed: ${e.message}")
            }
        }

    /**
     * Connects to official Kite WebSocket ticker and subscribes in `full` mode for NIFTYBEES.
     */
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
        webSocket?.close(1000, "Client shutdown")
        webSocket = null
        if (hasCredentials()) {
            _connectionHealth.value = ConnectionHealth.DISCONNECTED
        } else {
            _connectionHealth.value = ConnectionHealth.OFFLINE_REPLAY
        }
    }

    private fun openSocketInternal() {
        val wsUrl = "$wsBaseUrl?api_key=$apiKey&access_token=$accessToken"
        val req = Request.Builder().url(wsUrl).build()
        webSocket?.cancel()
        webSocket = httpClient.newWebSocket(req, object : WebSocketListener() {
            override fun onOpen(webSocket: WebSocket, response: Response) {
                reconnectAttempts.set(0)
                _connectionHealth.value = ConnectionHealth.CONNECTED
                val tokenList = synchronized(subscribedTokens) { subscribedTokens.toList() }
                if (tokenList.isNotEmpty()) {
                    val tokenArrayJson = tokenList.joinToString(",")
                    webSocket.send("""{"a":"subscribe","v":[$tokenArrayJson]}""")
                    webSocket.send("""{"a":"mode","v":["full",[$tokenArrayJson]]}""")
                }
            }

            override fun onMessage(webSocket: WebSocket, bytes: ByteString) {
                val parsed = parseBinaryTickPacket(
                    bytes = bytes.toByteArray(),
                    symbolResolver = { tok ->
                        resolvedNiftyBees?.takeIf { it.instrumentToken == tok }?.tradingSymbol ?: "NIFTYBEES"
                    }
                )
                for (tick in parsed) {
                    _tickStream.tryEmit(tick)
                }
            }

            override fun onMessage(webSocket: WebSocket, text: String) {
                // Kite text messages carry error / session notices
                if (text.contains("TokenException", ignoreCase = true)) {
                    shouldStayConnected.set(false)
                    _connectionHealth.value = ConnectionHealth.SESSION_EXPIRED
                }
            }

            override fun onClosing(webSocket: WebSocket, code: Int, reason: String) {
                webSocket.close(code, reason)
            }

            override fun onClosed(webSocket: WebSocket, code: Int, reason: String) {
                if (shouldStayConnected.get()) {
                    scheduleReconnect()
                }
            }

            override fun onFailure(webSocket: WebSocket, t: Throwable, response: Response?) {
                if (response?.code == 403) {
                    shouldStayConnected.set(false)
                    _connectionHealth.value = ConnectionHealth.SESSION_EXPIRED
                    return
                }
                if (shouldStayConnected.get()) {
                    _connectionHealth.value = ConnectionHealth.DEGRADED_RECONNECTING
                    scheduleReconnect()
                }
            }
        })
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

    private fun authorizedGet(url: String): Request =
        Request.Builder()
            .url(url)
            .header("X-Kite-Version", KITE_VERSION)
            .header("Authorization", "token $apiKey:$accessToken")
            .get()
            .build()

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
        val errorType = try {
            JsonParser.parseString(body).asJsonObject.get("error_type")?.asString.orEmpty()
        } catch (_: Exception) {
            ""
        }
        val msg = try {
            JsonParser.parseString(body).asJsonObject.get("message")?.asString ?: body.take(180)
        } catch (_: Exception) {
            body.take(180)
        }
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
        return try {
            OffsetDateTime.parse(tsStr).toInstant().toEpochMilli()
        } catch (_: Exception) {
            try {
                val fmt = DateTimeFormatter.ofPattern("yyyy-MM-dd'T'HH:mm:ssZ")
                OffsetDateTime.parse(tsStr, fmt).toInstant().toEpochMilli()
            } catch (_: Exception) {
                null
            }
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

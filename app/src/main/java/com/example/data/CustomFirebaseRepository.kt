package com.example.data

import android.content.Context
import android.util.Log
import com.example.model.CustomFirebaseConfig
import com.example.model.DeskConfig
import com.example.model.MemberAccessStatus
import com.example.model.SignalSide
import com.example.model.SignalStatus
import com.example.model.TeamMember
import com.example.model.TradeStats
import com.example.model.TradingSignal
import com.google.firebase.FirebaseApp
import com.google.firebase.FirebaseOptions
import com.google.firebase.firestore.DocumentSnapshot
import com.google.firebase.firestore.FieldValue
import com.google.firebase.firestore.FirebaseFirestore
import com.google.firebase.firestore.FirebaseFirestoreException
import com.google.firebase.firestore.Query
import com.google.firebase.firestore.snapshots
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.catch
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.flow.flowOn
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.isActive
import kotlinx.coroutines.tasks.await
import kotlinx.coroutines.withContext
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import org.json.JSONObject
import java.io.BufferedReader
import java.io.InputStreamReader
import java.util.UUID
import java.util.concurrent.TimeUnit

/**
 * Connects dynamically at runtime to a user-pasted FirebaseConfig:
 * - If `databaseURL` is present: real-time Firebase Realtime Database via OkHttp SSE + REST,
 *   using `limitToLast=50` on `$key` to minimize free-tier Spark bandwidth.
 * - Else if `projectId` + `apiKey` + `appId` are present: secondary named FirebaseApp -> Firestore `(default)`.
 */
class CustomFirebaseRepository(private val appContext: Context) {

    private val httpClient = OkHttpClient.Builder()
        .connectTimeout(15, TimeUnit.SECONDS)
        .readTimeout(75, TimeUnit.SECONDS) // RTDB SSE sends keep-alive every ~30s; 75s detects dead Doze sockets
        .pingInterval(25, TimeUnit.SECONDS)
        .retryOnConnectionFailure(true)
        .build()

    private val restClient = OkHttpClient.Builder()
        .connectTimeout(15, TimeUnit.SECONDS)
        .readTimeout(15, TimeUnit.SECONDS)
        .build()

    private val jsonMediaType = "application/json; charset=utf-8".toMediaType()
    private val rtdbEtagCache = java.util.concurrent.ConcurrentHashMap<String, Pair<String, List<TradingSignal>>>()

    data class TeamSyncResult(
        val status: MemberAccessStatus,
        val expiresAtMillis: Long,
        val deskConfig: DeskConfig
    )

    // --- REALTIME DATABASE (SSE + REST) ---

    fun observeRtdbSignals(
        databaseUrl: String,
        limit: Int = 35,
        onConnected: () -> Unit,
        onDisconnected: (String) -> Unit
    ): Flow<List<TradingSignal>> = flow {
        val baseUrl = databaseUrl.trim().trimEnd('/')
        val signalsMap = linkedMapOf<String, TradingSignal>()
        var useLimitQuery = true

        while (currentCoroutineContext().isActive) {
            try {
                val streamUrl = if (useLimitQuery) {
                    "$baseUrl/signals.json?orderBy=%22%24key%22&limitToLast=$limit"
                } else {
                    "$baseUrl/signals.json"
                }

                val request = Request.Builder()
                    .url(streamUrl)
                    .header("Accept", "text/event-stream")
                    .build()

                httpClient.newCall(request).execute().use { response ->
                    if (response.code == 400 && useLimitQuery) {
                        useLimitQuery = false
                        throw IllegalStateException("Retrying RTDB stream without limit query")
                    }
                    if (!response.isSuccessful) {
                        val errBody = response.body?.string()?.take(200) ?: ""
                        throw IllegalStateException("RTDB HTTP ${response.code}: $errBody")
                    }
                    onConnected()
                    val body = response.body ?: throw IllegalStateException("Empty RTDB stream")
                    val reader = BufferedReader(InputStreamReader(body.byteStream()))

                    var eventName = ""
                    val dataBuilder = StringBuilder()

                    while (currentCoroutineContext().isActive) {
                        val line = reader.readLine() ?: break
                        if (line.isEmpty()) {
                            if (eventName.isNotEmpty() && dataBuilder.isNotEmpty()) {
                                val rawData = dataBuilder.toString().trim()
                                when (eventName) {
                                    "put", "patch" -> {
                                        applyRtdbSseEvent(eventName, rawData, signalsMap)
                                        emit(signalsMap.values.sortedByDescending { it.effectiveTimestampMillis() })
                                    }
                                    "cancel", "auth_revoked" -> {
                                        throw IllegalStateException("RTDB stream $eventName: $rawData")
                                    }
                                }
                            }
                            eventName = ""
                            dataBuilder.clear()
                        } else if (line.startsWith("event:")) {
                            eventName = line.removePrefix("event:").trim()
                        } else if (line.startsWith("data:")) {
                            if (dataBuilder.isNotEmpty()) dataBuilder.append('\n')
                            dataBuilder.append(line.removePrefix("data:").trim())
                        }
                    }
                }
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                Log.w("CustomFirebaseRepo", "RTDB SSE error: ${e.message}", e)
                onDisconnected(e.localizedMessage ?: "Realtime Database connection failed")
                delay(3500)
            }
        }
    }.flowOn(Dispatchers.IO)

    fun observeRtdbSignalsEco(
        databaseUrl: String,
        limit: Int = 35,
        pollIntervalMillis: Long = 20_000L,
        onConnected: () -> Unit,
        onDisconnected: (String) -> Unit
    ): Flow<List<TradingSignal>> = flow {
        val baseUrl = databaseUrl.trim().trimEnd('/')
        var hasConnectedOnce = false
        while (currentCoroutineContext().isActive) {
            val res = fetchRtdbSignalsOnce(
                databaseUrl = baseUrl,
                limit = limit,
                useEtagCache = true
            )
            res.onSuccess { list ->
                hasConnectedOnce = true
                onConnected()
                emit(list)
            }.onFailure { err ->
                onDisconnected(err.localizedMessage ?: "Eco sync failed")
            }
            delay(if (hasConnectedOnce) pollIntervalMillis else 5_000L)
        }
    }.flowOn(Dispatchers.IO)

    suspend fun fetchRtdbSignalsOnce(
        databaseUrl: String,
        limit: Int = 20,
        useEtagCache: Boolean = true
    ): Result<List<TradingSignal>> = withContext(Dispatchers.IO) {
        try {
            val baseUrl = databaseUrl.trim().trimEnd('/')
            require(baseUrl.isNotBlank()) { "Missing databaseURL" }
            val limitedUrl = "$baseUrl/signals.json?orderBy=%22%24key%22&limitToLast=$limit"
            val cached = if (useEtagCache) rtdbEtagCache[limitedUrl] else null

            val reqBuilder = Request.Builder()
                .url(limitedUrl)
                .header("X-Firebase-ETag", "true")
                .get()
            if (cached != null) {
                reqBuilder.header("If-None-Match", cached.first)
            }

            restClient.newCall(reqBuilder.build()).execute().use { res ->
                if (res.code == 304 && cached != null) {
                    return@withContext Result.success(cached.second)
                }
                if (res.code == 400) {
                    res.close()
                    val fallbackUrl = "$baseUrl/signals.json"
                    val fallbackCached = if (useEtagCache) rtdbEtagCache[fallbackUrl] else null
                    val fallbackBuilder = Request.Builder()
                        .url(fallbackUrl)
                        .header("X-Firebase-ETag", "true")
                        .get()
                    if (fallbackCached != null) {
                        fallbackBuilder.header("If-None-Match", fallbackCached.first)
                    }
                    restClient.newCall(fallbackBuilder.build()).execute().use { fallbackRes ->
                        if (fallbackRes.code == 304 && fallbackCached != null) {
                            return@withContext Result.success(fallbackCached.second)
                        }
                        if (!fallbackRes.isSuccessful) {
                            return@withContext Result.failure(IllegalStateException("RTDB HTTP ${fallbackRes.code}"))
                        }
                        val raw = fallbackRes.body?.string() ?: "null"
                        val parsed = parseRestSignalsMap(raw)
                        val newEtag = fallbackRes.header("ETag")
                        if (useEtagCache && !newEtag.isNullOrBlank()) {
                            rtdbEtagCache[fallbackUrl] = newEtag to parsed
                        }
                        return@withContext Result.success(parsed)
                    }
                }
                if (!res.isSuccessful) {
                    return@withContext Result.failure(IllegalStateException("RTDB HTTP ${res.code}"))
                }
                val raw = res.body?.string() ?: "null"
                val parsed = parseRestSignalsMap(raw)
                val newEtag = res.header("ETag")
                if (useEtagCache && !newEtag.isNullOrBlank()) {
                    rtdbEtagCache[limitedUrl] = newEtag to parsed
                }
                Result.success(parsed)
            }
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            Result.failure(e)
        }
    }

    internal fun parseRestSignalsMap(rawJson: String): List<TradingSignal> {
        val trimmed = rawJson.trim()
        if (trimmed.isEmpty() || trimmed == "null") return emptyList()
        val root = JSONObject(trimmed)
        val parsed = mutableListOf<TradingSignal>()
        val keys = root.keys()
        while (keys.hasNext()) {
            val key = keys.next()
            val itemObj = root.optJSONObject(key) ?: continue
            val sig = parseValidSignalOrNull(key, itemObj)
            if (sig != null && sig.isMeaningfulSignal()) {
                parsed.add(sig)
            }
        }
        return parsed.sortedByDescending { it.effectiveTimestampMillis() }
    }

    suspend fun fetchRtdbStats(databaseUrl: String): TradeStats? = withContext(Dispatchers.IO) {
        try {
            val baseUrl = databaseUrl.trim().trimEnd('/')
            val request = Request.Builder().url("$baseUrl/stats.json").get().build()
            restClient.newCall(request).execute().use { response ->
                if (!response.isSuccessful) return@withContext null
                val raw = response.body?.string() ?: return@withContext null
                if (raw == "null" || raw.isBlank()) return@withContext null
                val obj = JSONObject(raw)
                TradeStats(
                    todayWins = obj.optLong("todayWins", 0L),
                    todayLosses = obj.optLong("todayLosses", 0L),
                    todayNetPnl = obj.optDouble("todayNetPnl", 0.0),
                    yesterdayWins = obj.optLong("yesterdayWins", 0L),
                    yesterdayLosses = obj.optLong("yesterdayLosses", 0L),
                    yesterdayNetPnl = obj.optDouble("yesterdayNetPnl", 0.0),
                    winRate = obj.optDouble("winRate", 0.0),
                    activeCount = obj.optLong("activeCount", 0L)
                )
            }
        } catch (e: CancellationException) {
            throw e
        } catch (_: Exception) {
            null
        }
    }

    suspend fun updateRtdbSignalStatus(
        databaseUrl: String,
        signal: TradingSignal,
        newStatus: SignalStatus
    ): Result<Unit> = withContext(Dispatchers.IO) {
        try {
            val baseUrl = databaseUrl.trim().trimEnd('/')
            require(signal.id.isNotBlank()) { "Signal ID missing" }
            val newPnl = signal.calculatePnlForStatus(newStatus)
            val payload = JSONObject().apply {
                put("status", newStatus.name)
                put("pnlPercent", newPnl)
            }.toString()

            val request = Request.Builder()
                .url("$baseUrl/signals/${signal.id}.json")
                .patch(payload.toRequestBody(jsonMediaType))
                .build()

            restClient.newCall(request).execute().use { response ->
                if (!response.isSuccessful) {
                    val err = response.body?.string() ?: "HTTP ${response.code}"
                    return@withContext Result.failure(IllegalStateException("RTDB update failed: $err"))
                }
            }
            Result.success(Unit)
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            Result.failure(e)
        }
    }

    suspend fun clearAllRtdbSignals(databaseUrl: String): Result<Unit> = withContext(Dispatchers.IO) {
        try {
            val baseUrl = databaseUrl.trim().trimEnd('/')
            val request = Request.Builder()
                .url("$baseUrl/signals.json")
                .delete()
                .build()
            restClient.newCall(request).execute().use { response ->
                if (!response.isSuccessful) {
                    val err = response.body?.string() ?: "HTTP ${response.code}"
                    return@withContext Result.failure(IllegalStateException("RTDB clear failed: $err"))
                }
            }
            Result.success(Unit)
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            Result.failure(e)
        }
    }

    suspend fun sendTestSignalToRtdb(databaseUrl: String): Result<TradingSignal> = withContext(Dispatchers.IO) {
        try {
            val baseUrl = databaseUrl.trim().trimEnd('/')
            val sample = BuiltInFirestoreRepository.buildSampleTestSignal()
            val json = sample.toRtdbJson().toString()
            val request = Request.Builder()
                .url("$baseUrl/signals.json")
                .post(json.toRequestBody(jsonMediaType))
                .build()
            restClient.newCall(request).execute().use { response ->
                if (!response.isSuccessful) {
                    val err = response.body?.string() ?: "HTTP ${response.code}"
                    return@withContext Result.failure(IllegalStateException("RTDB write failed: $err"))
                }
                val respObj = JSONObject(response.body?.string() ?: "{}")
                val generatedId = respObj.optString("name", "")
                Result.success(sample.copy(id = generatedId))
            }
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            Result.failure(e)
        }
    }

    // --- TEAM MEMBERS & DESK CONFIG (RTDB, LOW-BANDWIDTH SPARK SAFE) ---

    suspend fun syncMemberAndDeskConfig(
        databaseUrl: String,
        deviceId: String,
        memberName: String,
        isOwnerDevice: Boolean,
        appVersion: String = "1.0"
    ): Result<TeamSyncResult> = withContext(Dispatchers.IO) {
        try {
            val baseUrl = databaseUrl.trim().trimEnd('/')
            val deskConfig = fetchDeskConfigInternal(baseUrl)

            if (deviceId.isBlank()) {
                return@withContext Result.success(
                    TeamSyncResult(
                        status = MemberAccessStatus.ACTIVE,
                        expiresAtMillis = 0L,
                        deskConfig = deskConfig
                    )
                )
            }

            val memberReq = Request.Builder().url("$baseUrl/team_members/$deviceId.json").get().build()
            val existingObj = restClient.newCall(memberReq).execute().use { res ->
                if (!res.isSuccessful) {
                    throw IllegalStateException("Member sync HTTP ${res.code}")
                }
                val raw = res.body?.string() ?: "null"
                if (raw == "null" || raw.isBlank()) null else JSONObject(raw)
            }

            val now = System.currentTimeMillis()
            val resolvedStatus: MemberAccessStatus
            val resolvedExpiry: Long
            if (existingObj == null) {
                resolvedExpiry = 0L
                resolvedStatus = when {
                    isOwnerDevice -> MemberAccessStatus.ACTIVE
                    deskConfig.requireApproval -> MemberAccessStatus.PENDING
                    else -> MemberAccessStatus.ACTIVE
                }
                val createPayload = JSONObject().apply {
                    put("deviceId", deviceId)
                    put("name", memberName.trim().ifBlank { "Trader" }.take(32))
                    put("status", resolvedStatus.name)
                    put("joinedAt", now)
                    put("lastSeenAt", now)
                    put("expiresAtMillis", 0L)
                    put("appVersion", appVersion)
                }.toString()
                val putReq = Request.Builder()
                    .url("$baseUrl/team_members/$deviceId.json")
                    .put(createPayload.toRequestBody(jsonMediaType))
                    .build()
                restClient.newCall(putReq).execute().close()
            } else {
                val remoteStatus = MemberAccessStatus.fromRaw(existingObj.optString("status", "ACTIVE"))
                resolvedExpiry = if (isOwnerDevice) 0L else existingObj.optLong("expiresAtMillis", 0L).coerceAtLeast(0L)
                val isExpiredNow = !isOwnerDevice && resolvedExpiry > 0L && now >= resolvedExpiry
                resolvedStatus = when {
                    isOwnerDevice -> MemberAccessStatus.ACTIVE
                    remoteStatus == MemberAccessStatus.ACTIVE && isExpiredNow -> MemberAccessStatus.EXPIRED
                    else -> remoteStatus
                }
                val lastSeen = existingObj.optLong("lastSeenAt", 0L)
                val storedName = existingObj.optString("name", "")
                val cleanName = memberName.trim().ifBlank { "Trader" }.take(32)
                val needsHeartbeat = (now - lastSeen) >= 10 * 60_000L
                val needsNameUpdate = cleanName.isNotBlank() && cleanName != "Trader" && cleanName != storedName
                val needsStatusPatch = (isOwnerDevice && remoteStatus != MemberAccessStatus.ACTIVE) ||
                    (remoteStatus == MemberAccessStatus.ACTIVE && isExpiredNow)

                if (needsHeartbeat || needsNameUpdate || needsStatusPatch) {
                    val patchObj = JSONObject().apply {
                        if (needsHeartbeat) put("lastSeenAt", now)
                        if (needsNameUpdate) put("name", cleanName)
                        if (needsStatusPatch) put("status", resolvedStatus.name)
                    }.toString()
                    val patchReq = Request.Builder()
                        .url("$baseUrl/team_members/$deviceId.json")
                        .patch(patchObj.toRequestBody(jsonMediaType))
                        .build()
                    restClient.newCall(patchReq).execute().close()
                }
            }
            Result.success(
                TeamSyncResult(
                    status = resolvedStatus,
                    expiresAtMillis = resolvedExpiry,
                    deskConfig = deskConfig
                )
            )
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            Result.failure(e)
        }
    }

    private fun fetchDeskConfigInternal(baseUrl: String): DeskConfig {
        return try {
            val req = Request.Builder().url("$baseUrl/desk_config.json").get().build()
            restClient.newCall(req).execute().use { res ->
                if (!res.isSuccessful) return DeskConfig()
                val raw = res.body?.string() ?: return DeskConfig()
                if (raw == "null" || raw.isBlank()) return DeskConfig()
                val obj = JSONObject(raw)
                DeskConfig(
                    announcement = obj.optString("announcement", "").trim(),
                    requireApproval = obj.optBoolean("requireApproval", false),
                    ecoPollingMode = obj.optBoolean("ecoPollingMode", false),
                    updatedAt = obj.optLong("updatedAt", 0L)
                )
            }
        } catch (_: Exception) {
            DeskConfig()
        }
    }

    suspend fun fetchAllTeamMembers(databaseUrl: String): Result<List<TeamMember>> = withContext(Dispatchers.IO) {
        try {
            val baseUrl = databaseUrl.trim().trimEnd('/')
            val req = Request.Builder().url("$baseUrl/team_members.json").get().build()
            restClient.newCall(req).execute().use { res ->
                if (!res.isSuccessful) {
                    return@withContext Result.failure(IllegalStateException("HTTP ${res.code}"))
                }
                val raw = res.body?.string() ?: "null"
                if (raw == "null" || raw.isBlank()) return@withContext Result.success(emptyList())
                val root = JSONObject(raw)
                val list = mutableListOf<TeamMember>()
                val keys = root.keys()
                while (keys.hasNext()) {
                    val key = keys.next()
                    val item = root.optJSONObject(key) ?: continue
                    list.add(
                        TeamMember(
                            deviceId = item.optString("deviceId", key),
                            name = item.optString("name", "Trader"),
                            status = item.optString("status", MemberAccessStatus.ACTIVE.name),
                            joinedAt = item.optLong("joinedAt", 0L),
                            lastSeenAt = item.optLong("lastSeenAt", 0L),
                            expiresAtMillis = item.optLong("expiresAtMillis", 0L).coerceAtLeast(0L),
                            appVersion = item.optString("appVersion", "1.0")
                        )
                    )
                }
                Result.success(list.sortedByDescending { it.lastSeenAt })
            }
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            Result.failure(e)
        }
    }

    suspend fun updateMemberStatus(
        databaseUrl: String,
        deviceId: String,
        newStatus: MemberAccessStatus
    ): Result<Unit> = withContext(Dispatchers.IO) {
        try {
            val baseUrl = databaseUrl.trim().trimEnd('/')
            val payload = JSONObject().apply {
                put("status", newStatus.name)
            }.toString()
            val req = Request.Builder()
                .url("$baseUrl/team_members/$deviceId.json")
                .patch(payload.toRequestBody(jsonMediaType))
                .build()
            restClient.newCall(req).execute().use { res ->
                if (!res.isSuccessful) {
                    return@withContext Result.failure(IllegalStateException("Update member HTTP ${res.code}"))
                }
            }
            Result.success(Unit)
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            Result.failure(e)
        }
    }

    suspend fun updateMemberExpiry(
        databaseUrl: String,
        deviceId: String,
        expiresAtMillis: Long,
        restoreActive: Boolean = true
    ): Result<Unit> = withContext(Dispatchers.IO) {
        try {
            val baseUrl = databaseUrl.trim().trimEnd('/')
            val payload = JSONObject().apply {
                put("expiresAtMillis", expiresAtMillis.coerceAtLeast(0L))
                if (restoreActive) {
                    put("status", MemberAccessStatus.ACTIVE.name)
                }
            }.toString()
            val req = Request.Builder()
                .url("$baseUrl/team_members/$deviceId.json")
                .patch(payload.toRequestBody(jsonMediaType))
                .build()
            restClient.newCall(req).execute().use { res ->
                if (!res.isSuccessful) {
                    return@withContext Result.failure(IllegalStateException("Update expiry HTTP ${res.code}"))
                }
            }
            Result.success(Unit)
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            Result.failure(e)
        }
    }

    suspend fun removeTeamMember(
        databaseUrl: String,
        deviceId: String
    ): Result<Unit> = withContext(Dispatchers.IO) {
        try {
            val baseUrl = databaseUrl.trim().trimEnd('/')
            val req = Request.Builder()
                .url("$baseUrl/team_members/$deviceId.json")
                .delete()
                .build()
            restClient.newCall(req).execute().use { res ->
                if (!res.isSuccessful) {
                    return@withContext Result.failure(IllegalStateException("Remove member HTTP ${res.code}"))
                }
            }
            Result.success(Unit)
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            Result.failure(e)
        }
    }

    suspend fun updateDeskConfig(
        databaseUrl: String,
        config: DeskConfig
    ): Result<Unit> = withContext(Dispatchers.IO) {
        try {
            val baseUrl = databaseUrl.trim().trimEnd('/')
            val payload = JSONObject().apply {
                put("announcement", config.announcement.trim().take(240))
                put("requireApproval", config.requireApproval)
                put("ecoPollingMode", config.ecoPollingMode)
                put("updatedAt", System.currentTimeMillis())
            }.toString()
            val req = Request.Builder()
                .url("$baseUrl/desk_config.json")
                .put(payload.toRequestBody(jsonMediaType))
                .build()
            restClient.newCall(req).execute().use { res ->
                if (!res.isSuccessful) {
                    return@withContext Result.failure(IllegalStateException("Desk config HTTP ${res.code}"))
                }
            }
            Result.success(Unit)
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            Result.failure(e)
        }
    }

    suspend fun closeStaleOpenSignals(
        databaseUrl: String,
        signals: List<TradingSignal>,
        maxAgeMillis: Long = 24L * 3600_000L
    ): Result<Int> = withContext(Dispatchers.IO) {
        try {
            val baseUrl = databaseUrl.trim().trimEnd('/')
            val cutoff = System.currentTimeMillis() - maxAgeMillis
            val stale = signals.filter {
                it.id.isNotBlank() && it.parsedStatus.isOpen && it.effectiveTimestampMillis() < cutoff
            }
            if (stale.isEmpty()) return@withContext Result.success(0)

            val multiPatch = JSONObject()
            stale.forEach { sig ->
                multiPatch.put("${sig.id}/status", SignalStatus.CLOSED.name)
                if (sig.parsedStatus == SignalStatus.TP1_HIT && sig.pnlPercent == 0.0) {
                    multiPatch.put("${sig.id}/pnlPercent", sig.calculatePnlForStatus(SignalStatus.TP1_HIT))
                }
            }
            val req = Request.Builder()
                .url("$baseUrl/signals.json")
                .patch(multiPatch.toString().toRequestBody(jsonMediaType))
                .build()
            restClient.newCall(req).execute().use { res ->
                if (!res.isSuccessful) {
                    return@withContext Result.failure(IllegalStateException("Close stale HTTP ${res.code}"))
                }
            }
            Result.success(stale.size)
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            Result.failure(e)
        }
    }

    suspend fun pruneOldSignals(
        databaseUrl: String,
        keepLatestCount: Int = 35
    ): Result<Int> = withContext(Dispatchers.IO) {
        try {
            val baseUrl = databaseUrl.trim().trimEnd('/')
            val shallowReq = Request.Builder().url("$baseUrl/signals.json?shallow=true").get().build()
            val allKeys = restClient.newCall(shallowReq).execute().use { res ->
                if (!res.isSuccessful) {
                    return@withContext Result.failure(IllegalStateException("Prune keys HTTP ${res.code}"))
                }
                val raw = res.body?.string() ?: "null"
                if (raw == "null" || raw.isBlank()) return@withContext Result.success(0)
                val obj = JSONObject(raw)
                val list = mutableListOf<String>()
                val it = obj.keys()
                while (it.hasNext()) list.add(it.next())
                list.sorted()
            }

            if (allKeys.size <= keepLatestCount) return@withContext Result.success(0)
            val toDelete = allKeys.dropLast(keepLatestCount)
            val multiDeletePatch = JSONObject()
            toDelete.forEach { key ->
                multiDeletePatch.put(key, JSONObject.NULL)
            }
            val patchReq = Request.Builder()
                .url("$baseUrl/signals.json")
                .patch(multiDeletePatch.toString().toRequestBody(jsonMediaType))
                .build()
            restClient.newCall(patchReq).execute().use { res ->
                if (!res.isSuccessful) {
                    return@withContext Result.failure(IllegalStateException("Prune delete HTTP ${res.code}"))
                }
            }
            Result.success(toDelete.size)
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            Result.failure(e)
        }
    }

    private fun applyRtdbSseEvent(
        eventName: String,
        rawJson: String,
        signalsMap: MutableMap<String, TradingSignal>
    ) {
        val envelope = JSONObject(rawJson)
        val path = envelope.optString("path", "/")
        val data = envelope.opt("data")

        if (path == "/") {
            if (eventName == "put") {
                signalsMap.clear()
            }
            if (data is JSONObject) {
                val keys = data.keys()
                while (keys.hasNext()) {
                    val key = keys.next()
                    val itemObj = data.optJSONObject(key)
                    if (itemObj != null) {
                        val existing = signalsMap[key]
                        val parsed = if (eventName == "patch" && existing != null) {
                            mergeSignalJson(existing, itemObj)
                        } else {
                            parseValidSignalOrNull(key, itemObj)
                        }
                        if (parsed != null && parsed.isMeaningfulSignal()) {
                            signalsMap[key] = parsed
                        } else {
                            signalsMap.remove(key)
                        }
                    } else if (data.isNull(key)) {
                        signalsMap.remove(key)
                    }
                }
            }
        } else {
            val segments = path.trimStart('/').split('/')
            val signalId = segments.firstOrNull().orEmpty()
            if (signalId.isBlank()) return

            if (segments.size == 1) {
                if (data == null || data == JSONObject.NULL) {
                    signalsMap.remove(signalId)
                } else if (data is JSONObject) {
                    val existing = signalsMap[signalId]
                    val updated = if (eventName == "patch" && existing != null) {
                        mergeSignalJson(existing, data)
                    } else {
                        parseValidSignalOrNull(signalId, data)
                    }
                    if (updated != null && updated.isMeaningfulSignal()) {
                        signalsMap[signalId] = updated
                    } else {
                        signalsMap.remove(signalId)
                    }
                }
            } else if (segments.size == 2) {
                val field = segments[1]
                val existing = signalsMap[signalId] ?: return
                val updated = when (field) {
                    "status" -> existing.copy(status = SignalStatus.fromRaw(data?.toString()).name)
                    "pnlPercent", "pnl_percent" -> {
                        val pnl = parseAnyDouble(data)
                        if (pnl != null) existing.copy(pnlPercent = pnl) else existing
                    }
                    "entry", "entry_price", "entryPrice" -> {
                        val v = parseAnyDouble(data)
                        if (v != null) existing.copy(entry = v) else existing
                    }
                    "sl", "stop_loss", "stopLoss" -> {
                        val v = parseAnyDouble(data)
                        if (v != null) existing.copy(sl = v) else existing
                    }
                    "tp1", "tp_1", "take_profit_1", "takeProfit1" -> {
                        val v = parseAnyDouble(data)
                        if (v != null) existing.copy(tp1 = v) else existing
                    }
                    "tp2", "tp_2", "take_profit_2", "takeProfit2" -> {
                        val v = parseAnyDouble(data)
                        if (v != null) existing.copy(tp2 = v) else existing
                    }
                    "tp3", "tp_3", "take_profit_3", "takeProfit3" -> {
                        val v = parseAnyDouble(data)
                        if (v != null) existing.copy(tp3 = v) else existing
                    }
                    else -> existing
                }
                if (updated.isMeaningfulSignal()) {
                    signalsMap[signalId] = updated
                } else {
                    signalsMap.remove(signalId)
                }
            }
        }
    }

    private fun parseValidSignalOrNull(id: String, obj: JSONObject): TradingSignal? {
        val symbol = safeString(obj, "symbol", "pair")?.uppercase() ?: return null
        val entry = safeDouble(obj, "entry", "entry_price", "entryPrice") ?: 0.0
        val sl = safeDouble(obj, "sl", "stop_loss", "stopLoss") ?: 0.0
        val tp1 = safeDouble(obj, "tp1", "tp_1", "take_profit_1", "takeProfit1") ?: 0.0
        val tp2 = safeDouble(obj, "tp2", "tp_2", "take_profit_2", "takeProfit2") ?: 0.0
        val tp3 = safeDouble(obj, "tp3", "tp_3", "take_profit_3", "takeProfit3") ?: 0.0

        val parsed = TradingSignal(
            id = safeString(obj, "id") ?: id,
            symbol = symbol,
            timeframe = safeString(obj, "timeframe", "tf") ?: "M15",
            side = SignalSide.fromRaw(safeString(obj, "side", "direction", "type")).name,
            strategy = safeString(obj, "strategy", "model", "setup") ?: "Price Action",
            entry = entry,
            sl = sl,
            tp1 = tp1,
            tp2 = tp2,
            tp3 = tp3,
            rr = safeString(obj, "rr", "risk_reward", "riskReward") ?: "1:2.0",
            lotSize = safeString(obj, "lotSize", "lot_size") ?: "",
            status = SignalStatus.fromRaw(safeString(obj, "status")).name,
            timestamp = safeTimestampMillis(obj),
            pnlPercent = safeDouble(obj, "pnlPercent", "pnl_percent", "pnl") ?: 0.0,
            notes = safeString(obj, "notes", "note", "comment")
        )
        return parsed.takeIf { it.isMeaningfulSignal() }
    }

    private fun mergeSignalJson(existing: TradingSignal, patch: JSONObject): TradingSignal {
        val patchedSymbol = safeString(patch, "symbol", "pair")?.uppercase()
        val patchedTf = safeString(patch, "timeframe", "tf")
        val patchedSide = safeString(patch, "side", "direction", "type")
        val patchedStrategy = safeString(patch, "strategy", "model", "setup")
        val patchedEntry = safeDouble(patch, "entry", "entry_price", "entryPrice")
        val patchedSl = safeDouble(patch, "sl", "stop_loss", "stopLoss")
        val patchedTp1 = safeDouble(patch, "tp1", "tp_1", "take_profit_1", "takeProfit1")
        val patchedTp2 = safeDouble(patch, "tp2", "tp_2", "take_profit_2", "takeProfit2")
        val patchedTp3 = safeDouble(patch, "tp3", "tp_3", "take_profit_3", "takeProfit3")
        val patchedRr = safeString(patch, "rr", "risk_reward", "riskReward")
        val patchedLot = safeString(patch, "lotSize", "lot_size")
        val patchedStatus = safeString(patch, "status")
        val patchedTs = safeTimestampMillis(patch)
        val patchedPnl = safeDouble(patch, "pnlPercent", "pnl_percent", "pnl")
        val patchedNotes = safeString(patch, "notes", "note", "comment")

        return existing.copy(
            symbol = patchedSymbol ?: existing.symbol,
            timeframe = patchedTf ?: existing.timeframe,
            side = patchedSide?.let { SignalSide.fromRaw(it).name } ?: existing.side,
            strategy = patchedStrategy ?: existing.strategy,
            entry = patchedEntry ?: existing.entry,
            sl = patchedSl ?: existing.sl,
            tp1 = patchedTp1 ?: existing.tp1,
            tp2 = patchedTp2 ?: existing.tp2,
            tp3 = patchedTp3 ?: existing.tp3,
            rr = patchedRr ?: existing.rr,
            lotSize = patchedLot ?: existing.lotSize,
            status = patchedStatus?.let { SignalStatus.fromRaw(it).name } ?: existing.status,
            timestamp = if (patchedTs > 0L) patchedTs else existing.timestamp,
            pnlPercent = patchedPnl ?: existing.pnlPercent,
            notes = patchedNotes ?: existing.notes
        )
    }

    private fun safeString(obj: JSONObject, vararg keys: String): String? {
        for (key in keys) {
            if (!obj.has(key) || obj.isNull(key)) continue
            val raw = obj.opt(key)?.toString()?.trim().orEmpty()
            if (raw.isNotEmpty() && !raw.equals("null", ignoreCase = true)) {
                return raw
            }
        }
        return null
    }

    private fun safeDouble(obj: JSONObject, vararg keys: String): Double? {
        for (key in keys) {
            if (!obj.has(key) || obj.isNull(key)) continue
            val parsed = parseAnyDouble(obj.opt(key))
            if (parsed != null) return parsed
        }
        return null
    }

    private fun parseAnyDouble(raw: Any?): Double? {
        val value = when (raw) {
            is Number -> raw.toDouble()
            is String -> raw.trim().toDoubleOrNull()
            else -> null
        } ?: return null
        return if (value.isFinite()) value else null
    }

    private fun safeTimestampMillis(obj: JSONObject): Long {
        val keys = arrayOf("timestamp", "time", "created_at", "createdAt", "updatedAt")
        for (key in keys) {
            if (!obj.has(key) || obj.isNull(key)) continue
            val raw = obj.opt(key)
            val parsed = when (raw) {
                is Number -> raw.toLong()
                is String -> raw.trim().toDoubleOrNull()?.toLong()
                else -> null
            } ?: continue
            if (parsed <= 0L) continue
            return if (parsed < 10_000_000_000L) parsed * 1000L else parsed
        }
        return 0L
    }

    // --- CUSTOM EXTERNAL FIRESTORE ---

    private fun getOrCreateCustomFirestore(config: CustomFirebaseConfig): FirebaseFirestore {
        val appName = "custom_signaldesk_${config.projectId}_${config.appId.takeLast(6)}"
        val existingApp = FirebaseApp.getApps(appContext).firstOrNull { it.name == appName }
        val app = existingApp ?: FirebaseApp.initializeApp(
            appContext,
            FirebaseOptions.Builder()
                .setApiKey(config.apiKey)
                .setApplicationId(config.appId)
                .setProjectId(config.projectId)
                .apply {
                    if (config.databaseURL.isNotBlank()) {
                        setDatabaseUrl(config.databaseURL)
                    }
                }
                .build(),
            appName
        )
        return FirebaseFirestore.getInstance(app, "(default)")
    }

    fun observeCustomFirestoreSignals(config: CustomFirebaseConfig): Flow<List<TradingSignal>> {
        val db = getOrCreateCustomFirestore(config)
        return db.collection("signals")
            .orderBy("timestamp", Query.Direction.DESCENDING)
            .limit(50)
            .snapshots()
            .map { snapshot ->
                snapshot.toObjects(
                    TradingSignal::class.java,
                    DocumentSnapshot.ServerTimestampBehavior.ESTIMATE
                ).filter { it.isMeaningfulSignal() }
                    .sortedByDescending { it.effectiveTimestampMillis() }
            }
            .catch { error ->
                val firestoreError = generateSequence(error) { it.cause }
                    .filterIsInstance<FirebaseFirestoreException>()
                    .firstOrNull()
                if (firestoreError == null && error is CancellationException) throw error
                throw (firestoreError ?: error)
            }
    }

    suspend fun updateCustomFirestoreStatus(
        config: CustomFirebaseConfig,
        signal: TradingSignal,
        newStatus: SignalStatus
    ): Result<Unit> {
        return try {
            val db = getOrCreateCustomFirestore(config)
            require(signal.id.isNotBlank()) { "Signal ID missing" }
            val newPnl = signal.calculatePnlForStatus(newStatus)
            db.collection("signals").document(signal.id)
                .update(
                    mapOf(
                        "status" to newStatus.name,
                        "pnlPercent" to newPnl,
                        "updatedAt" to FieldValue.serverTimestamp()
                    )
                )
                .await()
            Result.success(Unit)
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            Result.failure(e)
        }
    }

    suspend fun sendTestSignalToCustomFirestore(config: CustomFirebaseConfig): Result<TradingSignal> {
        return try {
            val db = getOrCreateCustomFirestore(config)
            val docId = "sig_test_${UUID.randomUUID().toString().replace("-", "").take(10)}"
            val sample = BuiltInFirestoreRepository.buildSampleTestSignal()
            val payload = mapOf(
                "symbol" to sample.symbol,
                "timeframe" to sample.timeframe,
                "side" to sample.side,
                "strategy" to sample.strategy,
                "entry" to sample.entry,
                "sl" to sample.sl,
                "tp1" to sample.tp1,
                "tp2" to sample.tp2,
                "rr" to sample.rr,
                "status" to sample.status,
                "timestamp" to sample.timestamp,
                "pnlPercent" to sample.pnlPercent,
                "createdAt" to FieldValue.serverTimestamp(),
                "updatedAt" to FieldValue.serverTimestamp()
            )
            db.collection("signals").document(docId).set(payload).await()
            Result.success(sample.copy(id = docId))
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            Result.failure(e)
        }
    }
}

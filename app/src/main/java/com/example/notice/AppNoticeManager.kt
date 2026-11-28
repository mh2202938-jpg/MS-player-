package com.example.notice

import android.content.ClipData
import android.content.ClipboardManager
import android.content.Context
import android.content.Intent
import android.net.Uri
import android.util.Log
import com.example.BuildConfig
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import org.json.JSONArray
import org.json.JSONObject
import java.io.ByteArrayOutputStream
import java.net.HttpURLConnection
import java.net.URL
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import java.util.concurrent.atomic.AtomicBoolean

enum class NoticeType(val wireValue: String, val displayLabel: String) {
    ANNOUNCEMENT("announcement", "Normal Announcement"),
    IMPORTANT("important", "Important Notice"),
    UPDATE("update", "Update Notice");

    companion object {
        fun fromWire(raw: String?): NoticeType {
            return when (raw?.trim()?.lowercase(Locale.US)) {
                "important", "warning", "alert", "urgent" -> IMPORTANT
                "update", "release", "upgrade" -> UPDATE
                else -> ANNOUNCEMENT
            }
        }
    }
}

enum class NoticeRepeatMode(val wireValue: String, val displayLabel: String) {
    FIXED("fixed", "Fixed Count"),
    UNLIMITED("unlimited", "Unlimited"),
    UNTIL_ACKNOWLEDGED("until_acknowledged", "Until Acknowledged");

    companion object {
        fun fromWire(raw: String?): NoticeRepeatMode? {
            return when (raw?.trim()?.lowercase(Locale.US)) {
                "fixed", "count" -> FIXED
                "unlimited", "forever", "always" -> UNLIMITED
                "until_acknowledged", "until_ack", "acknowledge" -> UNTIL_ACKNOWLEDGED
                else -> null
            }
        }
    }
}

data class RemoteAppNotice(
    val noticeId: String,
    val enabled: Boolean,
    val title: String,
    val message: String,
    val type: String = "announcement",
    val publishedAt: String? = null,
    val buttonText: String = "OK",
    val latestVersion: String? = null,
    val versionCode: Int? = null,
    val downloadUrl: String? = null,
    val repeatMode: NoticeRepeatMode = NoticeRepeatMode.FIXED,
    val maxRepeatCount: Int = 3,
    val repeatIntervalMinutes: Long = 24L * 60L,
    val acknowledgeButtonText: String = "Acknowledge"
) {
    val resolvedType: NoticeType
        get() = NoticeType.fromWire(type)

    val hasDownloadUpdate: Boolean
        get() = !downloadUrl.isNullOrBlank() &&
            NoticeApkUpdateDownloader.validateApkDownloadUrl(downloadUrl) == null

    val requiresExplicitAcknowledge: Boolean
        get() = repeatMode == NoticeRepeatMode.UNTIL_ACKNOWLEDGED || resolvedType == NoticeType.IMPORTANT
}

data class NoticeLocalRecord(
    val noticeId: String,
    val shownCount: Int = 0,
    val lastShownAtMs: Long = 0L,
    val acknowledged: Boolean = false,
    val completed: Boolean = false,
    val firstSeenAtMs: Long = 0L
)

data class AppNoticeState(
    val pendingNotice: RemoteAppNotice? = null,
    val latestRemoteNotice: RemoteAppNotice? = null,
    val isFetching: Boolean = false,
    val lastCheckedAtMs: Long = 0L,
    val lastError: String? = null,
    val drafts: List<RemoteAppNotice> = emptyList()
)

/**
 * Advanced, zero-backend Notice System for MS Player backed by Google Drive `notice.json`.
 *
 * Capabilities:
 * - Preserves existing Google Drive JSON feed (`1-J1-fNaUKp3-M_DVa3I1ybzjGVHZj_l6`).
 * - Supports optional APK update fields (`latestVersion`, `versionCode`, `downloadUrl`, `buttonText`).
 * - Supports Notice Types (`announcement`, `important`, `update`) with smart defaults and admin overrides.
 * - Supports Repeat Count (1, 2, 3, 5, 10, Unlimited, Until Acknowledged) & Repeat Interval (1h..3d + Custom).
 * - Separates X/Back temporary dismissal (keeps repeating per schedule) from Acknowledge (stops repeating).
 * - Automatically stops update notices once installed `BuildConfig.VERSION_CODE >= notice.versionCode`.
 * - Persists per-noticeId state locally in SharedPreferences across app restarts with zero duplicate popups.
 */
class AppNoticeManager(
    context: Context,
    private val feedUrl: String = DEFAULT_NOTICE_FEED_URL
) {
    companion object {
        private const val TAG = "AppNoticeManager"
        const val DEFAULT_NOTICE_FILE_ID = "1-J1-fNaUKp3-M_DVa3I1ybzjGVHZj_l6"
        const val DEFAULT_NOTICE_FEED_URL =
            "https://drive.google.com/uc?export=download&id=$DEFAULT_NOTICE_FILE_ID"
        const val DEFAULT_NOTICE_DRIVE_VIEW_URL =
            "https://drive.google.com/file/d/$DEFAULT_NOTICE_FILE_ID/view"

        private const val PREFS_NAME = "ms_player_notice_prefs"
        private const val KEY_SEEN_NOTICE_IDS = "seen_notice_ids" // legacy migration support
        private const val KEY_NOTICE_RECORDS_JSON = "notice_records_v2_json"
        private const val KEY_ADMIN_DRAFTS_JSON = "admin_notice_drafts_json"
        private const val MAX_STORED_RECORDS = 100
        private const val MAX_RESPONSE_BYTES = 256 * 1024 // 256 KB safety cap
        private const val FOREGROUND_COOLDOWN_MS = 10_000L
        private const val CONNECT_TIMEOUT_MS = 8_000
        private const val READ_TIMEOUT_MS = 10_000
        private const val USER_AGENT = "MS-Player-Notice/${BuildConfig.VERSION_NAME} (Android)"

        private val GDRIVE_FILE_D_REGEX = Regex(
            "https?://drive\\.google\\.com/file/d/([a-zA-Z0-9_-]+)",
            RegexOption.IGNORE_CASE
        )
        private val GDRIVE_QUERY_ID_REGEX = Regex(
            "[?&]id=([a-zA-Z0-9_-]+)",
            RegexOption.IGNORE_CASE
        )
        private val BARE_DRIVE_ID_REGEX = Regex("^[a-zA-Z0-9_-]{20,64}$")

        fun normalizeGoogleDriveFeedUrl(raw: String): String {
            val trimmed = raw.trim()
            if (trimmed.isEmpty()) return ""
            if (BARE_DRIVE_ID_REGEX.matches(trimmed)) {
                return "https://drive.google.com/uc?export=download&id=$trimmed"
            }
            val withScheme = if (!trimmed.startsWith("http://", true) && !trimmed.startsWith("https://", true)) {
                "https://$trimmed"
            } else {
                trimmed
            }
            GDRIVE_FILE_D_REGEX.find(withScheme)?.let { match ->
                return "https://drive.google.com/uc?export=download&id=${match.groupValues[1]}"
            }
            if (withScheme.contains("drive.google.com", ignoreCase = true)) {
                GDRIVE_QUERY_ID_REGEX.find(withScheme)?.let { match ->
                    return "https://drive.google.com/uc?export=download&id=${match.groupValues[1]}"
                }
            }
            return withScheme
        }

        /**
         * Safely parses both legacy simple `notice.json` and advanced repeat/update `notice.json`.
         */
        fun parseNoticeJson(rawJson: String): RemoteAppNotice? {
            return runCatching {
                val cleaned = rawJson.removePrefix("\uFEFF").trim()
                if (cleaned.isEmpty() || !cleaned.startsWith("{")) return null

                val obj = JSONObject(cleaned)
                val noticeId = obj.optString("noticeId", "").trim()
                val title = obj.optString("title", "").trim()
                val message = obj.optString("message", "").trim()
                if (noticeId.isEmpty() || title.isEmpty() || message.isEmpty()) return null

                val enabled = obj.optBoolean("enabled", false)
                val typeRaw = obj.optString("type", "announcement").trim().ifEmpty { "announcement" }
                val resolvedType = NoticeType.fromWire(typeRaw)
                val publishedAt = obj.optString("publishedAt", "").trim().takeIf { it.isNotEmpty() }

                val latestVersion = obj.optString("latestVersion", "").trim().takeIf { it.isNotEmpty() }
                val versionCode = if (obj.has("versionCode") && !obj.isNull("versionCode")) {
                    obj.optInt("versionCode", -1).takeIf { it > 0 }
                } else {
                    null
                }
                val downloadUrl = obj.optString("downloadUrl", "").trim().takeIf { it.isNotEmpty() }

                val defaultButton = if (!downloadUrl.isNullOrBlank()) "Download Update" else "OK"
                val buttonText = obj.optString("buttonText", "").trim().ifEmpty { defaultButton }
                val ackButtonText = obj.optString("acknowledgeButtonText", "").trim().ifEmpty { "Acknowledge" }

                // Determine repeat mode with smart type defaults when omitted
                val parsedRepeatMode = NoticeRepeatMode.fromWire(obj.optString("repeatMode", ""))
                val hasExplicitMaxRepeat = obj.has("maxRepeatCount") || obj.has("repeatCount")
                val rawRepeatCount = when {
                    obj.has("maxRepeatCount") && !obj.isNull("maxRepeatCount") -> obj.optInt("maxRepeatCount", -99)
                    obj.has("repeatCount") && !obj.isNull("repeatCount") -> obj.optInt("repeatCount", -99)
                    else -> -99
                }

                val repeatMode = when {
                    parsedRepeatMode != null -> parsedRepeatMode
                    rawRepeatCount == -1 -> NoticeRepeatMode.UNLIMITED
                    resolvedType == NoticeType.IMPORTANT && !hasExplicitMaxRepeat -> NoticeRepeatMode.UNTIL_ACKNOWLEDGED
                    else -> NoticeRepeatMode.FIXED
                }

                val maxRepeatCount = when {
                    repeatMode != NoticeRepeatMode.FIXED -> -1
                    rawRepeatCount > 0 -> rawRepeatCount
                    resolvedType == NoticeType.UPDATE -> 5
                    else -> 3 // Normal Announcement default: max 3 times (once/day for 3 days)
                }

                val repeatIntervalMinutes = when {
                    obj.has("repeatIntervalMinutes") && !obj.isNull("repeatIntervalMinutes") ->
                        obj.optLong("repeatIntervalMinutes", 24L * 60L).coerceAtLeast(1L)
                    obj.has("repeatIntervalHours") && !obj.isNull("repeatIntervalHours") ->
                        (obj.optDouble("repeatIntervalHours", 24.0) * 60.0).toLong().coerceAtLeast(1L)
                    else -> 24L * 60L // Default: 24 hours (1 bar per day)
                }

                RemoteAppNotice(
                    noticeId = noticeId,
                    enabled = enabled,
                    title = title,
                    message = message,
                    type = typeRaw,
                    publishedAt = publishedAt,
                    buttonText = buttonText,
                    latestVersion = latestVersion,
                    versionCode = versionCode,
                    downloadUrl = downloadUrl,
                    repeatMode = repeatMode,
                    maxRepeatCount = maxRepeatCount,
                    repeatIntervalMinutes = repeatIntervalMinutes,
                    acknowledgeButtonText = ackButtonText
                )
            }.getOrNull()
        }

        /**
         * Serializes a [RemoteAppNotice] into clean, formatted `notice.json` ready to paste/upload to Google Drive.
         */
        fun toNoticeJson(notice: RemoteAppNotice): String {
            val obj = JSONObject().apply {
                put("noticeId", notice.noticeId.trim())
                put("enabled", notice.enabled)
                put("title", notice.title.trim())
                put("message", notice.message.trim())
                put("type", notice.type.trim().ifEmpty { NoticeType.ANNOUNCEMENT.wireValue })
                put("publishedAt", notice.publishedAt ?: todayIsoDate())
                put("buttonText", notice.buttonText.trim().ifEmpty {
                    if (notice.hasDownloadUpdate) "Download Update" else "OK"
                })
                put("repeatMode", notice.repeatMode.wireValue)
                if (notice.repeatMode == NoticeRepeatMode.FIXED) {
                    put("maxRepeatCount", notice.maxRepeatCount.coerceAtLeast(1))
                } else {
                    put("maxRepeatCount", -1)
                }
                put("repeatIntervalMinutes", notice.repeatIntervalMinutes.coerceAtLeast(1L))
                put("repeatIntervalHours", notice.repeatIntervalMinutes.coerceAtLeast(1L) / 60.0)
                if (notice.requiresExplicitAcknowledge) {
                    put("acknowledgeButtonText", notice.acknowledgeButtonText.ifBlank { "Acknowledge" })
                }
                if (!notice.latestVersion.isNullOrBlank()) {
                    put("latestVersion", notice.latestVersion.trim())
                }
                if (notice.versionCode != null && notice.versionCode > 0) {
                    put("versionCode", notice.versionCode)
                }
                if (!notice.downloadUrl.isNullOrBlank()) {
                    put("downloadUrl", notice.downloadUrl.trim())
                }
            }
            return obj.toString(2)
        }

        /**
         * Backward-compatible overload preserved for existing tests.
         */
        fun shouldShowNotice(notice: RemoteAppNotice, seenIds: Set<String>): Boolean {
            return notice.enabled &&
                notice.noticeId.isNotBlank() &&
                notice.noticeId !in seenIds
        }

        /**
         * Pure scheduling & repeat evaluation engine for advanced notices.
         */
        fun shouldShowNotice(
            notice: RemoteAppNotice,
            record: NoticeLocalRecord?,
            nowMs: Long,
            installedVersionCode: Int = BuildConfig.VERSION_CODE
        ): Boolean {
            if (!notice.enabled || notice.noticeId.isBlank()) return false

            // Update notice auto-stop: once installed app reaches required versionCode, stop permanently.
            val reqVersion = notice.versionCode
            if ((notice.resolvedType == NoticeType.UPDATE || notice.hasDownloadUpdate) &&
                reqVersion != null && reqVersion > 0 &&
                installedVersionCode >= reqVersion
            ) {
                return false
            }

            if (record == null) return true
            if (record.completed || record.acknowledged) return false

            when (notice.repeatMode) {
                NoticeRepeatMode.FIXED -> {
                    val limit = notice.maxRepeatCount.coerceAtLeast(1)
                    if (record.shownCount >= limit) return false
                }
                NoticeRepeatMode.UNLIMITED, NoticeRepeatMode.UNTIL_ACKNOWLEDGED -> {
                    // Continues repeating until acknowledged, disabled remotely, or update version reached.
                }
            }

            if (record.lastShownAtMs > 0L) {
                val intervalMs = notice.repeatIntervalMinutes.coerceAtLeast(1L) * 60_000L
                val elapsed = nowMs - record.lastShownAtMs
                if (elapsed < intervalMs) {
                    return false
                }
            }
            return true
        }

        fun todayIsoDate(): String {
            return SimpleDateFormat("yyyy-MM-dd", Locale.US).format(Date())
        }
    }

    private val appContext = context.applicationContext
    private val prefs = appContext.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private val fetchInFlight = AtomicBoolean(false)

    private val _state = MutableStateFlow(AppNoticeState(drafts = loadAdminDrafts()))
    val state: StateFlow<AppNoticeState> = _state.asStateFlow()

    init {
        migrateLegacySeenIdsIfNeeded()
    }

    /**
     * Fetches and parses the Google Drive notice JSON asynchronously.
     * Safe to invoke on app open and on every `ON_RESUME` foreground transition.
     */
    fun checkForNotice(
        force: Boolean = false,
        installedVersionCode: Int = BuildConfig.VERSION_CODE
    ) {
        val now = System.currentTimeMillis()
        if (!force && (now - _state.value.lastCheckedAtMs) < FOREGROUND_COOLDOWN_MS) {
            return
        }
        if (!fetchInFlight.compareAndSet(false, true)) return

        val endpoint = normalizeGoogleDriveFeedUrl(feedUrl)
        if (endpoint.isBlank()) {
            fetchInFlight.set(false)
            return
        }

        scope.launch {
            try {
                _state.update { it.copy(isFetching = true, lastError = null) }
                val rawBody = fetchJsonSafely(endpoint)
                if (rawBody.isNullOrBlank()) {
                    _state.update {
                        it.copy(
                            isFetching = false,
                            lastCheckedAtMs = System.currentTimeMillis(),
                            lastError = "Unable to reach notice feed"
                        )
                    }
                    return@launch
                }

                val parsed = parseNoticeJson(rawBody)
                if (parsed == null) {
                    Log.w(TAG, "Notice feed returned non-JSON or incomplete payload; ignoring safely.")
                    _state.update {
                        it.copy(
                            isFetching = false,
                            lastCheckedAtMs = System.currentTimeMillis(),
                            lastError = "Invalid notice format"
                        )
                    }
                    return@launch
                }

                applyEvaluatedRemoteNotice(parsed, System.currentTimeMillis(), installedVersionCode)
            } catch (e: Exception) {
                Log.w(TAG, "Notice check failed gracefully: ${e.message}")
                _state.update {
                    it.copy(
                        isFetching = false,
                        lastCheckedAtMs = System.currentTimeMillis(),
                        lastError = e.localizedMessage
                    )
                }
            } finally {
                fetchInFlight.set(false)
            }
        }
    }

    /**
     * Evaluates a parsed [RemoteAppNotice] against local persistence and updates [state].
     * Exposed internally for deterministic testing as well as live remote fetch.
     */
    fun applyEvaluatedRemoteNotice(
        parsed: RemoteAppNotice,
        nowMs: Long = System.currentTimeMillis(),
        installedVersionCode: Int = BuildConfig.VERSION_CODE
    ) {
        val records = readRecordsMap().toMutableMap()
        val existingRecord = records[parsed.noticeId]

        // Auto-mark completed if update notice versionCode is already satisfied on this device
        val reqVersion = parsed.versionCode
        if ((parsed.resolvedType == NoticeType.UPDATE || parsed.hasDownloadUpdate) &&
            reqVersion != null && reqVersion > 0 &&
            installedVersionCode >= reqVersion
        ) {
            val completedRecord = (existingRecord ?: NoticeLocalRecord(parsed.noticeId, firstSeenAtMs = nowMs))
                .copy(completed = true)
            records[parsed.noticeId] = completedRecord
            saveRecordsMap(records)
        }

        val currentPending = _state.value.pendingNotice
        val latestRecord = records[parsed.noticeId]
        val nextPending = when {
            // Prevent duplicate popup if same noticeId is already on screen and still enabled
            currentPending != null && currentPending.noticeId == parsed.noticeId && parsed.enabled -> parsed
            shouldShowNotice(parsed, latestRecord, nowMs, installedVersionCode) -> parsed
            currentPending != null && currentPending.noticeId == parsed.noticeId && !parsed.enabled -> null
            else -> null
        }

        _state.update {
            it.copy(
                pendingNotice = nextPending,
                latestRemoteNotice = parsed,
                isFetching = false,
                lastCheckedAtMs = nowMs,
                lastError = null
            )
        }
    }

    /**
     * Triggered when user closes notice via **X** button or **Back** button (temporary dismiss).
     * - Increments `shownCount` and stamps `lastShownAtMs`.
     * - Does **NOT** set `acknowledged = true`, so repeat rules continue cleanly after the interval.
     */
    fun dismissNoticeTemporarily(noticeId: String, nowMs: Long = System.currentTimeMillis()) {
        val cleanId = noticeId.trim()
        if (cleanId.isNotEmpty()) {
            val records = readRecordsMap().toMutableMap()
            val cur = records[cleanId] ?: NoticeLocalRecord(noticeId = cleanId, firstSeenAtMs = nowMs)
            records[cleanId] = cur.copy(
                shownCount = cur.shownCount + 1,
                lastShownAtMs = nowMs,
                firstSeenAtMs = if (cur.firstSeenAtMs > 0L) cur.firstSeenAtMs else nowMs
            )
            saveRecordsMap(records)
        }
        _state.update { state ->
            if (state.pendingNotice?.noticeId == cleanId || cleanId.isEmpty()) {
                state.copy(pendingNotice = null)
            } else {
                state
            }
        }
    }

    /**
     * Triggered when user explicitly taps **Acknowledge** (or completes a non-repeating notice).
     * Permanently stops the notice for this `noticeId`.
     */
    fun acknowledgeNotice(noticeId: String, nowMs: Long = System.currentTimeMillis()) {
        val cleanId = noticeId.trim()
        if (cleanId.isNotEmpty()) {
            val records = readRecordsMap().toMutableMap()
            val cur = records[cleanId] ?: NoticeLocalRecord(noticeId = cleanId, firstSeenAtMs = nowMs)
            records[cleanId] = cur.copy(
                shownCount = cur.shownCount + 1,
                lastShownAtMs = nowMs,
                acknowledged = true,
                completed = true,
                firstSeenAtMs = if (cur.firstSeenAtMs > 0L) cur.firstSeenAtMs else nowMs
            )
            saveRecordsMap(records)
        }
        _state.update { state ->
            if (state.pendingNotice?.noticeId == cleanId || cleanId.isEmpty()) {
                state.copy(pendingNotice = null)
            } else {
                state
            }
        }
    }

    /**
     * Legacy helper kept compatible with earlier callers: delegates to [dismissNoticeTemporarily].
     */
    fun markNoticeDismissed(noticeId: String) {
        dismissNoticeTemporarily(noticeId)
    }

    fun getLocalRecord(noticeId: String): NoticeLocalRecord? {
        return readRecordsMap()[noticeId.trim()]
    }

    fun resetLocalTrackingForNotice(noticeId: String) {
        val cleanId = noticeId.trim()
        if (cleanId.isEmpty()) return
        val records = readRecordsMap().toMutableMap()
        records.remove(cleanId)
        saveRecordsMap(records)
    }

    // --- Admin Notice Drafts & Publishing Helpers (Local Storage + JSON Export for Google Drive) ---

    fun saveAdminDraft(notice: RemoteAppNotice): Result<RemoteAppNotice> {
        val cleanId = notice.noticeId.trim()
        if (cleanId.isEmpty()) return Result.failure(IllegalArgumentException("Notice ID is required."))
        if (notice.title.trim().isEmpty()) return Result.failure(IllegalArgumentException("Notice Title is required."))
        if (notice.message.trim().isEmpty()) return Result.failure(IllegalArgumentException("Notice Message is required."))
        if (!notice.downloadUrl.isNullOrBlank()) {
            val urlErr = NoticeApkUpdateDownloader.validateApkDownloadUrl(notice.downloadUrl)
            if (urlErr != null) return Result.failure(IllegalArgumentException(urlErr))
        }

        val normalized = notice.copy(
            noticeId = cleanId,
            title = notice.title.trim(),
            message = notice.message.trim(),
            publishedAt = notice.publishedAt?.trim().takeIf { !it.isNullOrEmpty() } ?: todayIsoDate(),
            buttonText = notice.buttonText.trim().ifEmpty {
                if (!notice.downloadUrl.isNullOrBlank()) "Download Update" else "OK"
            },
            latestVersion = notice.latestVersion?.trim()?.takeIf { it.isNotEmpty() },
            downloadUrl = notice.downloadUrl?.trim()?.takeIf { it.isNotEmpty() }
        )

        val list = _state.value.drafts.toMutableList()
        val idx = list.indexOfFirst { it.noticeId == normalized.noticeId }
        if (idx >= 0) {
            list[idx] = normalized
        } else {
            list.add(0, normalized)
        }
        saveAdminDrafts(list)
        _state.update { it.copy(drafts = list) }
        return Result.success(normalized)
    }

    fun toggleAdminDraftEnabled(noticeId: String) {
        val list = _state.value.drafts.map {
            if (it.noticeId == noticeId) it.copy(enabled = !it.enabled) else it
        }
        saveAdminDrafts(list)
        _state.update { it.copy(drafts = list) }
    }

    fun deleteAdminDraft(noticeId: String) {
        val list = _state.value.drafts.filterNot { it.noticeId == noticeId }
        saveAdminDrafts(list)
        _state.update { it.copy(drafts = list) }
    }

    fun copyNoticeJsonToClipboard(notice: RemoteAppNotice): Boolean {
        return runCatching {
            val json = toNoticeJson(notice)
            val clipboard = appContext.getSystemService(Context.CLIPBOARD_SERVICE) as ClipboardManager
            clipboard.setPrimaryClip(ClipData.newPlainText("notice.json", json))
            true
        }.getOrDefault(false)
    }

    fun openGoogleDriveNoticeFile(): Boolean {
        return runCatching {
            val intent = Intent(Intent.ACTION_VIEW, Uri.parse(DEFAULT_NOTICE_DRIVE_VIEW_URL)).apply {
                addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
            }
            appContext.startActivity(intent)
            true
        }.getOrDefault(false)
    }

    private fun migrateLegacySeenIdsIfNeeded() {
        val legacy = prefs.getStringSet(KEY_SEEN_NOTICE_IDS, null) ?: return
        if (legacy.isEmpty()) return
        val existing = readRecordsMap().toMutableMap()
        val now = System.currentTimeMillis()
        var changed = false
        legacy.forEach { id ->
            if (id.isNotBlank() && id !in existing) {
                existing[id] = NoticeLocalRecord(
                    noticeId = id,
                    shownCount = 1,
                    lastShownAtMs = now,
                    acknowledged = true,
                    completed = true,
                    firstSeenAtMs = now
                )
                changed = true
            }
        }
        if (changed) {
            saveRecordsMap(existing)
        }
        prefs.edit().remove(KEY_SEEN_NOTICE_IDS).apply()
    }

    private fun readRecordsMap(): Map<String, NoticeLocalRecord> {
        val raw = prefs.getString(KEY_NOTICE_RECORDS_JSON, null) ?: return emptyMap()
        return runCatching {
            val arr = JSONArray(raw)
            buildMap {
                for (i in 0 until arr.length()) {
                    val obj = arr.optJSONObject(i) ?: continue
                    val id = obj.optString("noticeId", "").trim()
                    if (id.isEmpty()) continue
                    put(
                        id,
                        NoticeLocalRecord(
                            noticeId = id,
                            shownCount = obj.optInt("shownCount", 0),
                            lastShownAtMs = obj.optLong("lastShownAtMs", 0L),
                            acknowledged = obj.optBoolean("acknowledged", false),
                            completed = obj.optBoolean("completed", false),
                            firstSeenAtMs = obj.optLong("firstSeenAtMs", 0L)
                        )
                    )
                }
            }
        }.getOrDefault(emptyMap())
    }

    private fun saveRecordsMap(map: Map<String, NoticeLocalRecord>) {
        val trimmed = if (map.size > MAX_STORED_RECORDS) {
            map.values.sortedByDescending { maxOf(it.lastShownAtMs, it.firstSeenAtMs) }.take(MAX_STORED_RECORDS)
        } else {
            map.values.toList()
        }
        val arr = JSONArray()
        trimmed.forEach { rec ->
            arr.put(
                JSONObject().apply {
                    put("noticeId", rec.noticeId)
                    put("shownCount", rec.shownCount)
                    put("lastShownAtMs", rec.lastShownAtMs)
                    put("acknowledged", rec.acknowledged)
                    put("completed", rec.completed)
                    put("firstSeenAtMs", rec.firstSeenAtMs)
                }
            )
        }
        prefs.edit().putString(KEY_NOTICE_RECORDS_JSON, arr.toString()).apply()
    }

    private fun saveAdminDrafts(list: List<RemoteAppNotice>) {
        val arr = JSONArray()
        list.forEach { notice ->
            arr.put(JSONObject(toNoticeJson(notice)))
        }
        prefs.edit().putString(KEY_ADMIN_DRAFTS_JSON, arr.toString()).apply()
    }

    private fun loadAdminDrafts(): List<RemoteAppNotice> {
        val raw = prefs.getString(KEY_ADMIN_DRAFTS_JSON, null) ?: return emptyList()
        return runCatching {
            val arr = JSONArray(raw)
            buildList {
                for (i in 0 until arr.length()) {
                    val obj = arr.optJSONObject(i) ?: continue
                    parseNoticeJson(obj.toString())?.let { add(it) }
                }
            }
        }.getOrDefault(emptyList())
    }

    private fun fetchJsonSafely(urlString: String): String? {
        var current = urlString
        var redirects = 0
        while (redirects <= 6) {
            var conn: HttpURLConnection? = null
            try {
                val parsedUrl = URL(current)
                conn = (parsedUrl.openConnection() as HttpURLConnection).apply {
                    instanceFollowRedirects = false
                    connectTimeout = CONNECT_TIMEOUT_MS
                    readTimeout = READ_TIMEOUT_MS
                    requestMethod = "GET"
                    useCaches = false
                    setRequestProperty("User-Agent", USER_AGENT)
                    setRequestProperty("Accept", "application/json, text/plain, */*")
                    setRequestProperty("Cache-Control", "no-cache, no-store")
                    setRequestProperty("Pragma", "no-cache")
                }

                val code = conn.responseCode
                if (code in 301..308 && code != 304) {
                    val location = conn.getHeaderField("Location") ?: return null
                    current = URL(parsedUrl, location).toString()
                    redirects++
                    continue
                }
                if (code !in 200..299) {
                    Log.w(TAG, "Google Drive notice HTTP error: $code")
                    return null
                }

                val contentType = conn.contentType.orEmpty().lowercase()
                if (contentType.contains("text/html")) {
                    Log.w(TAG, "Google Drive returned HTML instead of JSON (check public Viewer sharing).")
                    return null
                }

                val bytesOut = ByteArrayOutputStream()
                val buffer = ByteArray(4096)
                var totalRead = 0
                conn.inputStream.use { input ->
                    while (true) {
                        val count = input.read(buffer)
                        if (count <= 0) break
                        totalRead += count
                        if (totalRead > MAX_RESPONSE_BYTES) {
                            Log.w(TAG, "Notice JSON exceeded ${MAX_RESPONSE_BYTES}B safety limit.")
                            return null
                        }
                        bytesOut.write(buffer, 0, count)
                    }
                }
                val text = bytesOut.toString(Charsets.UTF_8.name())
                val trimmed = text.removePrefix("\uFEFF").trim()
                if (trimmed.startsWith("<", ignoreCase = true)) {
                    return null
                }
                return trimmed
            } catch (e: Exception) {
                Log.w(TAG, "Notice download failed gracefully: ${e.message}")
                return null
            } finally {
                runCatching { conn?.disconnect() }
            }
        }
        return null
    }
}

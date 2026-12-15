package com.novaime.android.state

import android.content.ClipDescription
import android.content.ClipboardManager
import android.content.Context
import android.os.Build
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import org.json.JSONArray
import org.json.JSONObject

data class ClipboardEntry(
    val id: String,
    val text: String,
    val timestampMs: Long,
    val pinned: Boolean = false
)

/**
 * 纯 JVM 可测试的剪贴板隐私与裁剪策略：
 * - 严格尊重 `historyEnabled` 开关；
 * - 拒绝记录系统或密码管理器标记为敏感（`EXTRA_IS_SENSITIVE`）的内容；
 * - 内存与持久化统一保留最多 20 条置顶项 + 20 条最近未置顶项，重启前后数量完全一致。
 */
object ClipboardHistoryPolicy {
    const val MAX_PINNED_ITEMS = 20
    const val MAX_UNPINNED_ITEMS = 20
    const val MAX_TEXT_LENGTH = 2000
    const val EXTRA_IS_SENSITIVE_KEY = "android.content.extra.IS_SENSITIVE"

    fun shouldRecordClip(
        historyEnabled: Boolean,
        isSensitive: Boolean,
        rawText: String?
    ): Boolean {
        if (!historyEnabled || isSensitive) return false
        val clean = rawText?.trim().orEmpty()
        return clean.isNotEmpty() && clean.length <= MAX_TEXT_LENGTH
    }

    fun trimEntries(list: List<ClipboardEntry>): List<ClipboardEntry> {
        val pinned = list.filter { it.pinned }
            .sortedByDescending { it.timestampMs }
            .take(MAX_PINNED_ITEMS)
        val unpinned = list.filterNot { it.pinned }
            .sortedByDescending { it.timestampMs }
            .take(MAX_UNPINNED_ITEMS)
        return pinned + unpinned
    }
}

/**
 * Gboard 风格剪贴板历史管理器：
 * - 仅在用户开启「剪贴板历史」开关时监听系统剪贴板；
 * - 自动过滤 Android `ClipDescription.EXTRA_IS_SENSITIVE` 敏感剪贴板（密码管理器、验证码等）；
 * - 内存与持久化上限统一为 20 条未置顶项 + 20 条置顶项，重启不缩水。
 */
class ClipboardHistoryStore private constructor(context: Context) {

    private val appContext = context.applicationContext
    private val prefs = appContext.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
    private val systemClipboard = appContext.getSystemService(Context.CLIPBOARD_SERVICE) as ClipboardManager

    private val _entries = MutableStateFlow(loadPersistedEntries())
    val entries: StateFlow<List<ClipboardEntry>> = _entries.asStateFlow()

    @Volatile
    private var listening = false

    @Volatile
    private var historyEnabled = false

    private val listener = ClipboardManager.OnPrimaryClipChangedListener {
        if (historyEnabled) {
            captureCurrentSystemClip(enabled = true)
        }
    }

    fun setHistoryEnabled(enabled: Boolean) {
        historyEnabled = enabled
        if (enabled) {
            startListening()
        } else {
            stopListening()
        }
    }

    fun startListening() {
        historyEnabled = true
        if (listening) return
        listening = true
        runCatching {
            systemClipboard.addPrimaryClipChangedListener(listener)
            captureCurrentSystemClip(enabled = true)
        }
    }

    fun stopListening() {
        historyEnabled = false
        if (!listening) return
        listening = false
        runCatching {
            systemClipboard.removePrimaryClipChangedListener(listener)
        }
    }

    fun captureCurrentSystemClip(enabled: Boolean = historyEnabled) {
        if (!enabled) return
        runCatching {
            val clip = systemClipboard.primaryClip ?: return
            if (clip.itemCount <= 0) return
            if (isSensitiveDescription(clip.description)) return
            val raw = clip.getItemAt(0).coerceToText(appContext)?.toString()
            if (!ClipboardHistoryPolicy.shouldRecordClip(enabled, isSensitive = false, rawText = raw)) {
                return
            }
            addClipText(raw!!.trim())
        }
    }

    private fun isSensitiveDescription(desc: ClipDescription?): Boolean {
        val extras = desc?.extras ?: return false
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
            if (extras.getBoolean(ClipDescription.EXTRA_IS_SENSITIVE, false)) return true
        }
        return extras.getBoolean(ClipboardHistoryPolicy.EXTRA_IS_SENSITIVE_KEY, false)
    }

    fun addClipText(text: String) {
        val clean = text.trim()
        if (clean.isEmpty() || clean.length > ClipboardHistoryPolicy.MAX_TEXT_LENGTH) return
        val current = _entries.value
        val existing = current.firstOrNull { it.text == clean }
        val updated = if (existing != null) {
            // 移到对应分组顶部
            val refreshed = existing.copy(timestampMs = System.currentTimeMillis())
            listOf(refreshed) + current.filterNot { it.id == existing.id }
        } else {
            val fresh = ClipboardEntry(
                id = "${System.currentTimeMillis()}_${clean.hashCode()}",
                text = clean,
                timestampMs = System.currentTimeMillis(),
                pinned = false
            )
            listOf(fresh) + current
        }
        applyAndPersist(ClipboardHistoryPolicy.trimEntries(updated))
    }

    fun togglePin(id: String) {
        val updated = _entries.value.map { entry ->
            if (entry.id == id) entry.copy(pinned = !entry.pinned) else entry
        }
        applyAndPersist(ClipboardHistoryPolicy.trimEntries(updated))
    }

    fun delete(id: String) {
        applyAndPersist(_entries.value.filterNot { it.id == id })
    }

    fun clearUnpinned() {
        applyAndPersist(_entries.value.filter { it.pinned })
    }

    private fun applyAndPersist(list: List<ClipboardEntry>) {
        val trimmed = ClipboardHistoryPolicy.trimEntries(list)
        _entries.value = trimmed
        runCatching {
            val arr = JSONArray()
            // 与内存视图保持完全一致：持久化全部置顶项（最多 20）+ 最近 20 条未置顶项
            trimmed.forEach { item ->
                arr.put(
                    JSONObject().apply {
                        put("id", item.id)
                        put("text", item.text)
                        put("ts", item.timestampMs)
                        put("pinned", item.pinned)
                    }
                )
            }
            prefs.edit().putString(KEY_ITEMS, arr.toString()).apply()
        }
    }

    private fun loadPersistedEntries(): List<ClipboardEntry> {
        val json = prefs.getString(KEY_ITEMS, null) ?: return emptyList()
        return runCatching {
            val arr = JSONArray(json)
            val list = ArrayList<ClipboardEntry>(arr.length())
            for (i in 0 until arr.length()) {
                val obj = arr.optJSONObject(i) ?: continue
                val text = obj.optString("text", "")
                if (text.isEmpty()) continue
                list.add(
                    ClipboardEntry(
                        id = obj.optString("id", "$i"),
                        text = text,
                        timestampMs = obj.optLong("ts", 0L),
                        pinned = obj.optBoolean("pinned", false)
                    )
                )
            }
            ClipboardHistoryPolicy.trimEntries(list)
        }.getOrDefault(emptyList())
    }

    companion object {
        private const val PREFS_NAME = "nova_clipboard_history"
        private const val KEY_ITEMS = "items_v1"

        @Volatile
        private var instance: ClipboardHistoryStore? = null

        fun getInstance(context: Context): ClipboardHistoryStore {
            return instance ?: synchronized(this) {
                instance ?: ClipboardHistoryStore(context).also { instance = it }
            }
        }
    }
}

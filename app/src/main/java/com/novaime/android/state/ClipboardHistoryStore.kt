package com.novaime.android.state

import android.content.ClipboardManager
import android.content.Context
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
 * Gboard 风格剪贴板历史管理器：
 * - 自动监听系统剪贴板文本变更（仅保留最近 20 条未固定项）
 * - 支持固定/置顶（持久化至本地，重启不丢失）、删除与一键清空未固定项
 */
class ClipboardHistoryStore private constructor(context: Context) {

    private val appContext = context.applicationContext
    private val prefs = appContext.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
    private val systemClipboard = appContext.getSystemService(Context.CLIPBOARD_SERVICE) as ClipboardManager

    private val _entries = MutableStateFlow(loadPersistedEntries())
    val entries: StateFlow<List<ClipboardEntry>> = _entries.asStateFlow()

    @Volatile
    private var listening = false

    private val listener = ClipboardManager.OnPrimaryClipChangedListener {
        captureCurrentSystemClip()
    }

    fun startListening() {
        if (listening) return
        listening = true
        runCatching {
            systemClipboard.addPrimaryClipChangedListener(listener)
            captureCurrentSystemClip()
        }
    }

    fun stopListening() {
        if (!listening) return
        listening = false
        runCatching {
            systemClipboard.removePrimaryClipChangedListener(listener)
        }
    }

    fun captureCurrentSystemClip() {
        runCatching {
            val clip = systemClipboard.primaryClip ?: return
            if (clip.itemCount <= 0) return
            val raw = clip.getItemAt(0).coerceToText(appContext)?.toString()?.trim() ?: return
            if (raw.isEmpty() || raw.length > 2000) return
            addClipText(raw)
        }
    }

    fun addClipText(text: String) {
        val clean = text.trim()
        if (clean.isEmpty()) return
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
        applyAndPersist(trimList(updated))
    }

    fun togglePin(id: String) {
        val updated = _entries.value.map { entry ->
            if (entry.id == id) entry.copy(pinned = !entry.pinned) else entry
        }
        applyAndPersist(trimList(updated))
    }

    fun delete(id: String) {
        applyAndPersist(_entries.value.filterNot { it.id == id })
    }

    fun clearUnpinned() {
        applyAndPersist(_entries.value.filter { it.pinned })
    }

    private fun trimList(list: List<ClipboardEntry>): List<ClipboardEntry> {
        val pinned = list.filter { it.pinned }.sortedByDescending { it.timestampMs }.take(20)
        val unpinned = list.filterNot { it.pinned }.sortedByDescending { it.timestampMs }.take(20)
        return pinned + unpinned
    }

    private fun applyAndPersist(list: List<ClipboardEntry>) {
        _entries.value = list
        runCatching {
            val arr = JSONArray()
            // 持久化全部置顶项 + 最近 10 条历史项
            val toSave = list.filter { it.pinned } + list.filterNot { it.pinned }.take(10)
            toSave.forEach { item ->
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
            trimList(list)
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

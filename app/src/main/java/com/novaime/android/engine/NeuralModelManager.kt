package com.novaime.android.engine

import android.content.Context
import android.util.Log
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.launch
import java.io.BufferedInputStream
import java.io.File
import java.io.FileInputStream
import java.io.FileOutputStream
import java.net.HttpURLConnection
import java.net.URL
import java.util.zip.ZipInputStream

/**
 * 神经语言模型官方分级（严格对齐桌面端 Nova-1 官方模型家族）：
 * - 基础模型 `Nova-1` 内置打包于 APK 开箱即用；
 * - 极速版 `Nova-1 Lite`、旗舰版 `Nova-1 Large (Qwen3)`、极致版 `Nova-1 Ultra (Qwen3)` 均直连官方
 *   `nova-model` 仓库 `.novaplugin` 包，下载后自动流式解压提取 `model.gguf`。
 */
enum class NeuralModelTier(
    val id: String,
    val title: String,
    val subtitle: String,
    val fileName: String,
    val sizeDesc: String,
    val isBundled: Boolean,
    val downloadUrl: String?
) {
    BASE_GPT2(
        id = "base_gpt2",
        title = "Nova-1 标准（内置 GPT-2）",
        subtitle = "随 APK 内置，eval1 80.3%，字符级前缀树增量推理，断网即用",
        fileName = "gpt2.gguf",
        sizeDesc = "111 MB（已内置）",
        isBundled = true,
        downloadUrl = null
    ),
    LITE_GPT2(
        id = "nova_1_lite",
        title = "Nova-1 Lite（极速轻量）",
        subtitle = "eval1 77.8%，体积最小功耗最低，老旧机型也能毫秒级响应",
        fileName = "nova-1-lite.gguf",
        sizeDesc = "按需下载（63 MB）",
        isBundled = false,
        downloadUrl = "https://github.com/nova-ime/nova-model/releases/download/nova-1/nova-1-lite.novaplugin"
    ),
    LARGE_QWEN3(
        id = "nova_1_large",
        title = "Nova-1 Large（旗舰 Qwen3 · 推荐）",
        subtitle = "eval1 86.5%，官方高精 Qwen3 模型，主流手机流畅运行",
        fileName = "nova-1-large.gguf",
        sizeDesc = "按需下载（290 MB）",
        isBundled = false,
        downloadUrl = "https://github.com/nova-ime/nova-model/releases/download/nova-1/nova-1-large.novaplugin"
    ),
    ULTRA_QWEN3(
        id = "nova_1_ultra",
        title = "Nova-1 Ultra（极致 Qwen3）",
        subtitle = "eval1 88.9%，最高整句准确率，适合大内存旗舰手机",
        fileName = "nova-1-ultra.gguf",
        sizeDesc = "按需下载（880 MB）",
        isBundled = false,
        downloadUrl = "https://github.com/nova-ime/nova-model/releases/download/nova-1/nova-1-ultra.novaplugin"
    )
}

data class NeuralModelStatus(
    val activeTier: NeuralModelTier = NeuralModelTier.BASE_GPT2,
    val isNativeSupported: Boolean = NativeNeuralLm.isNativeLibraryAvailable(),
    val isLoaded: Boolean = false,
    val statusMessage: String = "正在初始化内置基础神经网络…",
    val downloadedTiers: Set<NeuralModelTier> = setOf(NeuralModelTier.BASE_GPT2),
    val downloadingTier: NeuralModelTier? = null,
    val downloadProgress: Float = 0f
)

/**
 * 负责管理内置基础 GPT-2 模型的自动解压与加载，以及快速/高级模型的按需下载、切换与删除。
 */
class NeuralModelManager private constructor(context: Context) {

    private val appContext = context.applicationContext
    private val modelsDir = File(appContext.filesDir, "nova_lm").apply { mkdirs() }
    private val prefs = appContext.getSharedPreferences("nova_model_mgr", Context.MODE_PRIVATE)
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)

    val neuralLm: NativeNeuralLm = NativeNeuralLm()

    private val _status = MutableStateFlow(
        NeuralModelStatus(
            activeTier = readSelectedTier(),
            downloadedTiers = scanDownloadedTiers()
        )
    )
    val status: StateFlow<NeuralModelStatus> = _status.asStateFlow()

    @Volatile
    private var initStarted = false

    fun ensureInitializedAsync() {
        if (initStarted) return
        initStarted = true
        scope.launch {
            loadTierInternal(readSelectedTier())
        }
    }

    fun selectAndLoadTier(tier: NeuralModelTier) {
        prefs.edit().putString("active_tier", tier.id).apply()
        scope.launch {
            loadTierInternal(tier)
        }
    }

    fun downloadTier(tier: NeuralModelTier, customUrl: String? = null) {
        val urlStr = customUrl ?: tier.downloadUrl ?: return
        if (_status.value.downloadingTier != null) return

        scope.launch {
            _status.value = _status.value.copy(
                downloadingTier = tier,
                downloadProgress = 0f,
                statusMessage = "正在下载 ${tier.title}…"
            )
            val target = File(modelsDir, tier.fileName)
            val tmp = File(modelsDir, "${tier.fileName}.download")
            val extractTmp = File(modelsDir, "${tier.fileName}.gguf.tmp")
            val ok = runCatching {
                val conn = (URL(urlStr).openConnection() as HttpURLConnection).apply {
                    connectTimeout = 20_000
                    readTimeout = 45_000
                    instanceFollowRedirects = true
                }
                conn.connect()
                if (conn.responseCode !in 200..299) {
                    error("HTTP ${conn.responseCode}")
                }
                val total = conn.contentLengthLong.coerceAtLeast(1L)
                var copied = 0L
                conn.inputStream.use { input ->
                    FileOutputStream(tmp).use { output ->
                        val buf = ByteArray(128 * 1024)
                        while (true) {
                            val read = input.read(buf)
                            if (read <= 0) break
                            output.write(buf, 0, read)
                            copied += read
                            _status.value = _status.value.copy(
                                // 下载占 0..90%，解压提取 model.gguf 占 90..100%
                                downloadProgress = ((copied.toFloat() / total.toFloat()) * 0.90f).coerceIn(0f, 0.90f)
                            )
                        }
                    }
                }

                // 自动识别官方 .novaplugin (ZIP) 或直链 .gguf 文件
                val magic = ByteArray(4)
                FileInputStream(tmp).use { it.read(magic) }
                val isZip = magic[0] == 'P'.code.toByte() && magic[1] == 'K'.code.toByte()
                val isGguf = magic[0] == 'G'.code.toByte() && magic[1] == 'G'.code.toByte() &&
                    magic[2] == 'U'.code.toByte() && magic[3] == 'F'.code.toByte()

                if (isZip) {
                    _status.value = _status.value.copy(
                        downloadProgress = 0.92f,
                        statusMessage = "正在解压 ${tier.title} 模型包…"
                    )
                    var extractedGguf = false
                    ZipInputStream(BufferedInputStream(FileInputStream(tmp), 128 * 1024)).use { zis ->
                        val buf = ByteArray(128 * 1024)
                        while (true) {
                            val entry = zis.nextEntry ?: break
                            val entryName = entry.name.lowercase()
                            if (!entry.isDirectory && entryName.endsWith(".gguf")) {
                                FileOutputStream(extractTmp).use { out ->
                                    while (true) {
                                        val r = zis.read(buf)
                                        if (r <= 0) break
                                        out.write(buf, 0, r)
                                    }
                                }
                                extractedGguf = true
                                zis.closeEntry()
                                break
                            }
                            zis.closeEntry()
                        }
                    }
                    tmp.delete()
                    if (!extractedGguf || !hasValidGgufHeader(extractTmp)) {
                        extractTmp.delete()
                        error("插件包内未找到有效的 model.gguf")
                    }
                    if (target.exists()) target.delete()
                    extractTmp.renameTo(target)
                } else if (isGguf) {
                    if (target.exists()) target.delete()
                    tmp.renameTo(target)
                } else {
                    tmp.delete()
                    error("下载文件格式无效（非 GGUF / novaplugin）")
                }
            }.onFailure { err ->
                Log.e(TAG, "Download failed for ${tier.id}", err)
                tmp.delete()
                extractTmp.delete()
                _status.value = _status.value.copy(
                    downloadingTier = null,
                    downloadProgress = 0f,
                    statusMessage = "下载失败：${err.message ?: "请检查网络"}"
                )
            }.getOrDefault(false)

            if (ok) {
                _status.value = _status.value.copy(
                    downloadingTier = null,
                    downloadProgress = 1f,
                    downloadedTiers = scanDownloadedTiers()
                )
                selectAndLoadTier(tier)
            }
        }
    }

    fun deleteDownloadedTier(tier: NeuralModelTier) {
        if (tier.isBundled) return
        scope.launch {
            val file = File(modelsDir, tier.fileName)
            if (file.exists()) file.delete()
            val refreshed = scanDownloadedTiers()
            _status.value = _status.value.copy(downloadedTiers = refreshed)
            if (_status.value.activeTier == tier) {
                selectAndLoadTier(NeuralModelTier.BASE_GPT2)
            }
        }
    }

    private fun loadTierInternal(tier: NeuralModelTier) {
        if (!NativeNeuralLm.isNativeLibraryAvailable()) {
            _status.value = _status.value.copy(
                activeTier = tier,
                isNativeSupported = false,
                isLoaded = false,
                statusMessage = "当前设备架构未启用原生 ARM64 推理，已自动使用 142k 词库 Viterbi 引擎"
            )
            return
        }

        val targetFile = if (tier.isBundled) {
            extractBundledBaseModelIfNeeded()
        } else {
            File(modelsDir, tier.fileName).takeIf { it.isFile && it.length() > 1024 * 1024 }
                ?: extractBundledBaseModelIfNeeded()
        }

        if (targetFile == null) {
            _status.value = _status.value.copy(
                activeTier = tier,
                isLoaded = false,
                statusMessage = "模型文件准备失败，已回退 142k 词库 Viterbi 引擎"
            )
            return
        }

        _status.value = _status.value.copy(
            activeTier = tier,
            statusMessage = "正在加载 ${tier.title}…"
        )

        val charmapFile = extractBundledCharmapIfNeeded()
        val ok = neuralLm.loadModel(targetFile, charmapFile, tier.title)
        _status.value = _status.value.copy(
            activeTier = tier,
            isLoaded = ok,
            downloadedTiers = scanDownloadedTiers(),
            statusMessage = if (ok) {
                "${tier.title} 运行中（ggml ARM64 前缀树推理）"
            } else {
                "神经网络加载失败，已自动回退 142k 词库 Viterbi 引擎"
            }
        )
    }

    private fun extractBundledCharmapIfNeeded(): File? {
        val dst = File(modelsDir, "charmap.tsv")
        if (dst.isFile && dst.length() > 10_000L) return dst
        return runCatching {
            val tmp = File(modelsDir, "charmap.tsv.tmp")
            appContext.assets.open("nova_lm/charmap.tsv").use { input ->
                FileOutputStream(tmp).use { output -> input.copyTo(output) }
            }
            if (dst.exists()) dst.delete()
            tmp.renameTo(dst)
            dst
        }.onFailure {
            Log.e(TAG, "Failed extracting charmap.tsv", it)
        }.getOrNull()
    }

    private fun extractBundledBaseModelIfNeeded(): File? {
        val dst = File(modelsDir, NeuralModelTier.BASE_GPT2.fileName)
        // 检查是否已完整解压（gpt2.gguf 约 116 MB）
        if (dst.isFile && dst.length() > 100L * 1024 * 1024) {
            return dst
        }
        return runCatching {
            _status.value = _status.value.copy(statusMessage = "首次启动：正在准备内置基础 GPT-2 模型（仅一次）…")
            val tmp = File(modelsDir, "${NeuralModelTier.BASE_GPT2.fileName}.tmp")
            appContext.assets.open("nova_lm/gpt2.gguf").use { input ->
                FileOutputStream(tmp).use { output ->
                    val buf = ByteArray(256 * 1024)
                    while (true) {
                        val read = input.read(buf)
                        if (read <= 0) break
                        output.write(buf, 0, read)
                    }
                }
            }
            if (dst.exists()) dst.delete()
            tmp.renameTo(dst)
            dst
        }.onFailure {
            Log.e(TAG, "Failed extracting bundled gpt2.gguf", it)
        }.getOrNull()
    }

    private fun hasValidGgufHeader(file: File): Boolean {
        if (!file.isFile || file.length() < 1024 * 1024L) return false
        return runCatching {
            val magic = ByteArray(4)
            FileInputStream(file).use { it.read(magic) }
            magic[0] == 'G'.code.toByte() && magic[1] == 'G'.code.toByte() &&
                magic[2] == 'U'.code.toByte() && magic[3] == 'F'.code.toByte()
        }.getOrDefault(false)
    }

    private fun scanDownloadedTiers(): Set<NeuralModelTier> {
        val set = mutableSetOf(NeuralModelTier.BASE_GPT2)
        for (t in NeuralModelTier.entries) {
            if (!t.isBundled) {
                val f = File(modelsDir, t.fileName)
                if (hasValidGgufHeader(f)) {
                    set.add(t)
                }
            }
        }
        return set
    }

    private fun readSelectedTier(): NeuralModelTier {
        val saved = prefs.getString("active_tier", NeuralModelTier.BASE_GPT2.id)
        return when (saved) {
            "fast_qwen" -> NeuralModelTier.LITE_GPT2
            "advanced_llm" -> NeuralModelTier.LARGE_QWEN3
            else -> NeuralModelTier.entries.firstOrNull { it.id == saved } ?: NeuralModelTier.BASE_GPT2
        }
    }

    companion object {
        private const val TAG = "NeuralModelManager"

        @Volatile
        private var instance: NeuralModelManager? = null

        fun getInstance(context: Context): NeuralModelManager {
            return instance ?: synchronized(this) {
                instance ?: NeuralModelManager(context).also { instance = it }
            }
        }
    }
}

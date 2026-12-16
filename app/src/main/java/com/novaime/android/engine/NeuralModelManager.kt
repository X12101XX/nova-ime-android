package com.novaime.android.engine

import android.app.ActivityManager
import android.content.Context
import android.os.StatFs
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
import java.io.FilterInputStream
import java.io.InputStream
import java.net.HttpURLConnection
import java.net.URL
import java.security.DigestInputStream
import java.security.MessageDigest
import java.util.zip.ZipInputStream

/**
 * 神经语言模型官方分级（严格对齐桌面端 Nova-1 官方模型家族）：
 * - 基础模型 `Nova-1` 内置打包于 APK 开箱即用；
 * - 极速版 `Nova-1 Lite`、旗舰版 `Nova-1 Large (Qwen3)`、极致版 `Nova-1 Ultra (Qwen3)` 均直连官方
 *   `nova-model` 仓库 `.novaplugin` 包，下载时采用**单遍真流式解压 + SHA-256 校验**，无需双倍磁盘临时空间。
 */
enum class NeuralModelTier(
    val id: String,
    val title: String,
    val subtitle: String,
    val fileName: String,
    val sizeDesc: String,
    val isBundled: Boolean,
    val downloadUrl: String?,
    val expectedArchiveBytes: Long,
    val requiredDiskBytes: Long,
    val minRamMb: Long,
    val expectedArchiveSha256: String?,
    val kvCacheCap: Int
) {
    BASE_GPT2(
        id = "base_gpt2",
        title = "Nova-1 标准（内置 GPT-2）",
        subtitle = "随 APK 内置，eval1 80.3%，字符级前缀树增量推理，断网即用",
        fileName = "gpt2.gguf",
        sizeDesc = "111 MB（已内置）",
        isBundled = true,
        downloadUrl = null,
        expectedArchiveBytes = 116_198_144L,
        requiredDiskBytes = 140L * 1024 * 1024,
        minRamMb = 1536L,
        expectedArchiveSha256 = null,
        kvCacheCap = 2048
    ),
    LITE_GPT2(
        id = "nova_1_lite",
        title = "Nova-1 Lite（极速轻量）",
        subtitle = "eval1 77.8%，体积最小功耗最低，老旧机型也能毫秒级响应",
        fileName = "nova-1-lite.gguf",
        sizeDesc = "按需下载（63 MB）",
        isBundled = false,
        downloadUrl = "https://github.com/nova-ime/nova-model/releases/download/nova-1/nova-1-lite.novaplugin",
        expectedArchiveBytes = 63_328_108L,
        requiredDiskBytes = 96L * 1024 * 1024,
        minRamMb = 1024L,
        expectedArchiveSha256 = "a40a601db4da9eb63765c602923c8cc4dd00fbb4171413890bc9de6859d95206",
        kvCacheCap = 2048
    ),
    LARGE_QWEN3(
        id = "nova_1_large",
        title = "Nova-1 Large（旗舰 Qwen3 · 推荐）",
        subtitle = "eval1 86.5%，官方高精 Qwen3 模型，建议 4 GB 以上内存手机",
        fileName = "nova-1-large.gguf",
        sizeDesc = "按需下载（290 MB）",
        isBundled = false,
        downloadUrl = "https://github.com/nova-ime/nova-model/releases/download/nova-1/nova-1-large.novaplugin",
        expectedArchiveBytes = 297_611_549L,
        requiredDiskBytes = 380L * 1024 * 1024,
        minRamMb = 3584L,
        expectedArchiveSha256 = "31f9a395276a2541218f6f3d9f4e6c9b80dd7e5e945b8758301cd3f5a2378539",
        kvCacheCap = 3072
    ),
    ULTRA_QWEN3(
        id = "nova_1_ultra",
        title = "Nova-1 Ultra（极致 Qwen3）",
        subtitle = "eval1 88.9%，最高整句准确率，建议 6 GB 以上大内存旗舰手机",
        fileName = "nova-1-ultra.gguf",
        sizeDesc = "按需下载（880 MB）",
        isBundled = false,
        downloadUrl = "https://github.com/nova-ime/nova-model/releases/download/nova-1/nova-1-ultra.novaplugin",
        expectedArchiveBytes = 909_271_429L,
        requiredDiskBytes = 1_100L * 1024 * 1024,
        minRamMb = 5632L,
        expectedArchiveSha256 = "a6ae91b05486ffee74a652395c7b42202cdce0734259e37e2658476128088629",
        kvCacheCap = 4096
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
 * 负责管理内置基础 GPT-2 模型的自动解压与加载，以及官方 `.novaplugin` 模型的单遍真流式下载解压、
 * SHA-256 校验、空间/内存准入检查、状态一致性回退与切换。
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
            // 1. 下载前存储空间与内存安全准入检查
            val availBytes = runCatching { StatFs(modelsDir.absolutePath).availableBytes }.getOrDefault(Long.MAX_VALUE)
            if (availBytes < tier.requiredDiskBytes) {
                val needMb = tier.requiredDiskBytes / (1024 * 1024)
                val availMb = availBytes / (1024 * 1024)
                _status.value = _status.value.copy(
                    statusMessage = "存储空间不足：${tier.title} 至少需要 ${needMb} MB，当前剩余 ${availMb} MB"
                )
                return@launch
            }
            val totalRamMb = queryTotalDeviceRamMb()
            if (totalRamMb > 0L && totalRamMb < tier.minRamMb) {
                _status.value = _status.value.copy(
                    statusMessage = "设备内存不足（当前约 ${totalRamMb} MB，${tier.title} 建议 >= ${tier.minRamMb} MB），为防闪退已取消下载"
                )
                return@launch
            }

            _status.value = _status.value.copy(
                downloadingTier = tier,
                downloadProgress = 0f,
                statusMessage = "正在流式下载并解压 ${tier.title}…"
            )
            val target = File(modelsDir, tier.fileName)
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
                val totalBytes = conn.contentLengthLong
                    .takeIf { it > 0L }
                    ?: tier.expectedArchiveBytes.coerceAtLeast(1L)

                val sha256 = MessageDigest.getInstance("SHA-256")
                val countingStream = CountingInputStream(conn.inputStream) { bytesRead ->
                    _status.value = _status.value.copy(
                        downloadProgress = (bytesRead.toFloat() / totalBytes.toFloat()).coerceIn(0f, 0.99f)
                    )
                }
                val digestStream = DigestInputStream(countingStream, sha256)
                val buffered = BufferedInputStream(digestStream, 128 * 1024)
                buffered.mark(8)
                val magic = ByteArray(4)
                val readMagic = buffered.read(magic)
                buffered.reset()
                if (readMagic < 4) error("下载响应为空")

                val isZip = magic[0] == 'P'.code.toByte() && magic[1] == 'K'.code.toByte()
                val isGguf = magic[0] == 'G'.code.toByte() && magic[1] == 'G'.code.toByte() &&
                    magic[2] == 'U'.code.toByte() && magic[3] == 'F'.code.toByte()

                val buf = ByteArray(128 * 1024)
                if (isZip) {
                    // 单遍真流式解压：边下载边直接提取 model.gguf 写盘，不落地第二份整包，临时磁盘占用减半！
                    var extractedGguf = false
                    ZipInputStream(buffered).use { zis ->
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
                            }
                            zis.closeEntry()
                        }
                        // 读完剩余 ZIP 中央目录尾部字节，确保 SHA-256 覆盖完整文件
                        while (buffered.read(buf) > 0) {
                            // drain tail for complete digest
                        }
                    }
                    if (!extractedGguf) error("插件包内未找到 model.gguf")
                } else if (isGguf) {
                    FileOutputStream(extractTmp).use { out ->
                        while (true) {
                            val r = buffered.read(buf)
                            if (r <= 0) break
                            out.write(buf, 0, r)
                        }
                    }
                } else {
                    error("下载文件格式无效（非 GGUF / novaplugin）")
                }

                // 官方模型包完整性 SHA-256 校验（自定义 URL 时跳过固定哈希比对）
                val expectedSha = if (customUrl == null) tier.expectedArchiveSha256 else null
                if (expectedSha != null) {
                    val actualSha = sha256.digest().joinToString("") { "%02x".format(it) }
                    if (!actualSha.equals(expectedSha, ignoreCase = true)) {
                        error("SHA-256 校验失败，文件可能已损坏")
                    }
                }
                if (!hasValidGgufHeader(extractTmp)) {
                    error("提取的模型文件 GGUF 头校验失败")
                }
                if (target.exists()) target.delete()
                if (!extractTmp.renameTo(target)) {
                    error("无法保存模型文件")
                }
                true
            }.onFailure { err ->
                Log.e(TAG, "Download failed for ${tier.id}", err)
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

    private fun loadTierInternal(requestedTier: NeuralModelTier) {
        if (!NativeNeuralLm.isNativeLibraryAvailable()) {
            _status.value = _status.value.copy(
                activeTier = NeuralModelTier.BASE_GPT2,
                isNativeSupported = false,
                isLoaded = false,
                statusMessage = "当前设备架构未启用原生 ARM64 推理，已自动使用 191k 词库 Viterbi 引擎"
            )
            return
        }

        // 严格区分“请求档位”与“实际加载档位”，避免高级模型缺失回退到内置 GPT-2 时仍错误显示高级模型运行中！
        var effectiveTier = requestedTier
        var fallbackNote: String? = null

        val targetFile: File? = if (requestedTier.isBundled) {
            extractBundledBaseModelIfNeeded()
        } else {
            val customFile = File(modelsDir, requestedTier.fileName).takeIf { hasValidGgufHeader(it) }
            val ramMb = queryTotalDeviceRamMb()
            if (customFile == null) {
                effectiveTier = NeuralModelTier.BASE_GPT2
                fallbackNote = "${requestedTier.title} 尚未就绪，已回退至内置标准模型"
                prefs.edit().putString("active_tier", effectiveTier.id).apply()
                extractBundledBaseModelIfNeeded()
            } else if (ramMb > 0L && ramMb < requestedTier.minRamMb) {
                effectiveTier = NeuralModelTier.BASE_GPT2
                fallbackNote = "设备内存不足以运行 ${requestedTier.title}，已回退至内置标准模型"
                prefs.edit().putString("active_tier", effectiveTier.id).apply()
                extractBundledBaseModelIfNeeded()
            } else {
                customFile
            }
        }

        if (targetFile == null) {
            _status.value = _status.value.copy(
                activeTier = effectiveTier,
                isLoaded = false,
                statusMessage = "模型文件准备失败，已回退 191k 词库 Viterbi 引擎"
            )
            return
        }

        _status.value = _status.value.copy(
            activeTier = effectiveTier,
            statusMessage = "正在加载 ${effectiveTier.title}…"
        )

        val charmapFile = extractBundledTextAssetIfNeeded("charmap.tsv", minBytes = 10_000L)
        val rareFile = extractBundledTextAssetIfNeeded("nova_rare.txt", minBytes = 50_000L)
        val lexiconFile = extractBundledTextAssetIfNeeded("nova_lexicon.txt", minBytes = 1_000_000L)
        val wordReadingsFile = extractBundledTextAssetIfNeeded("nova_word_readings.txt", minBytes = 500_000L)
        val ok = neuralLm.loadModel(
            modelFile = targetFile,
            charmapFile = charmapFile,
            displayName = "${effectiveTier.id}:${effectiveTier.title}",
            rareFile = rareFile,
            lexiconFile = lexiconFile,
            wordReadingsFile = wordReadingsFile,
            cap = effectiveTier.kvCacheCap
        )
        val variantTag = NativeNeuralLm.activeNativeVariant
        _status.value = _status.value.copy(
            activeTier = effectiveTier,
            isLoaded = ok,
            downloadedTiers = scanDownloadedTiers(),
            statusMessage = when {
                ok && fallbackNote != null -> "$fallbackNote（$variantTag）"
                ok -> "${effectiveTier.title} 运行中（$variantTag）"
                else -> "神经网络加载失败，已自动回退 191k 词库 Viterbi 引擎"
            }
        )
    }

    private fun queryTotalDeviceRamMb(): Long {
        return runCatching {
            val am = appContext.getSystemService(Context.ACTIVITY_SERVICE) as? ActivityManager ?: return 0L
            val info = ActivityManager.MemoryInfo()
            am.getMemoryInfo(info)
            info.totalMem / (1024L * 1024L)
        }.getOrDefault(0L)
    }

    private fun extractBundledTextAssetIfNeeded(fileName: String, minBytes: Long): File? {
        val dst = File(modelsDir, fileName)
        if (dst.isFile && dst.length() > minBytes) return dst
        return runCatching {
            val tmp = File(modelsDir, "$fileName.tmp")
            appContext.assets.open("nova_lm/$fileName").use { input ->
                FileOutputStream(tmp).use { output -> input.copyTo(output) }
            }
            if (dst.exists()) dst.delete()
            tmp.renameTo(dst)
            dst
        }.onFailure {
            Log.e(TAG, "Failed extracting $fileName", it)
        }.getOrNull()
    }

    private fun extractBundledBaseModelIfNeeded(): File? {
        val dst = File(modelsDir, NeuralModelTier.BASE_GPT2.fileName)
        if (dst.isFile && dst.length() > 100L * 1024 * 1024 && hasValidGgufHeader(dst)) {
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

    private class CountingInputStream(
        input: InputStream,
        private val onProgress: (Long) -> Unit
    ) : FilterInputStream(input) {
        private var count = 0L
        private var lastReported = 0L

        override fun read(): Int {
            val b = super.read()
            if (b != -1) {
                count++
                maybeReport()
            }
            return b
        }

        override fun read(b: ByteArray, off: Int, len: Int): Int {
            val n = super.read(b, off, len)
            if (n > 0) {
                count += n
                maybeReport()
            }
            return n
        }

        private fun maybeReport() {
            if (count - lastReported >= 256 * 1024L) {
                lastReported = count
                onProgress(count)
            }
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

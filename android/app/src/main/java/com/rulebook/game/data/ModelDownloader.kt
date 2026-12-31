package com.rulebook.game.data

import android.content.Context
import android.os.StatFs
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import java.io.File
import java.net.HttpURLConnection
import java.net.URL

/** 手机本机可下载的精选 GGUF 模型池（完整迁移自 android_server.py PHONE_MODEL_CATALOG） */
data class PhoneModelItem(
    val ggufFile: String,
    val repo: String,
    val sizeBytes: Long,
    val title: String,
)

object PhoneCatalog {
    val ITEMS = listOf(
        PhoneModelItem("qwen2.5-0.5b-instruct-q4_k_m.gguf", "Qwen/Qwen2.5-0.5B-Instruct-GGUF", 491_400_032L,
            "通义千问 Qwen2.5 0.5B（超轻量·约 470MB·入门首选）"),
        PhoneModelItem("qwen2.5-1.5b-instruct-q4_k_m.gguf", "Qwen/Qwen2.5-1.5B-Instruct-GGUF", 1_110_000_000L,
            "通义千问 Qwen2.5 1.5B（中文自然·约 1.1GB·推荐主力）"),
        PhoneModelItem("qwen2.5-3b-instruct-q4_k_m.gguf", "Qwen/Qwen2.5-3B-Instruct-GGUF", 2_000_000_000L,
            "通义千问 Qwen2.5 3B（更聪明·约 2.0GB·适合 8GB+ 内存手机）"),
    )
    val DEFAULT_GGUF_MAP = mapOf(
        "qwen2.5:3b" to "qwen2.5-3b-instruct-q4_k_m.gguf",
        "qwen2.5:1.5b" to "qwen2.5-1.5b-instruct-q4_k_m.gguf",
        "llama3.2:3b" to "qwen2.5-1.5b-instruct-q4_k_m.gguf",
        "gemma2:2b" to "qwen2.5-0.5b-instruct-q4_k_m.gguf",
        "deepseek-r1:1.5b" to "qwen2.5-0.5b-instruct-q4_k_m.gguf",
    )
}

/** 设备性能分级（借鉴 PocketPal services/deviceRules + HardwareInfoModule）：按 RAM 推荐模型档位 */
object DeviceProfile {
    data class Profile(val ramGb: Double, val cores: Int, val recommended: String)

    fun detect(context: Context): Profile {
        val am = context.getSystemService(Context.ACTIVITY_SERVICE) as? android.app.ActivityManager
        val mi = android.app.ActivityManager.MemoryInfo()
        if (am != null) am.getMemoryInfo(mi)
        val ramGb = (mi.totalMem / (1024.0 * 1024 * 1024)).let { (it * 10).toInt() / 10.0 }
        val cores = Runtime.getRuntime().availableProcessors()
        val recommended = when {
            ramGb >= 8 -> PhoneCatalog.ITEMS[2].ggufFile
            ramGb >= 5 -> PhoneCatalog.ITEMS[1].ggufFile
            else -> PhoneCatalog.ITEMS[0].ggufFile
        }
        return Profile(ramGb, cores, recommended)
    }
}

/** 模型下载任务状态机（借鉴 PocketPal modelStore / DownloadManager） */
class DownloadTask(val id: String, val targets: List<PhoneModelItem>) {
    @Volatile var state: String = "running"    // running | done | error
    @Volatile var progress: Int = 0
    val logs: MutableList<String> = mutableListOf("开始准备手机本机模型…")
    val startedAt: Long = System.currentTimeMillis()

    fun log(msg: String) {
        synchronized(logs) {
            logs.add(msg)
            while (logs.size > 40) logs.removeAt(0)
        }
    }
    fun snapshotLogs(): List<String> = synchronized(logs) { logs.toList() }
}

/** 模型下载器：多源（ModelScope → hf-mirror → HF）+ Range 断点续传 + GGUF 魔数校验
 *  （完整迁移自 android_server.py _download_task，线程 → 协程 IO） */
object ModelDownloader {

    suspend fun download(context: Context, repo: AppRepository, mode: String, provider: String, selectedFiles: List<String>?) {
        val modelsDir = repo.modelsDir
        val catalog = PhoneCatalog.ITEMS
        val targets = when {
            mode == "quick" -> catalog.take(2)
            mode == "tiny" -> catalog.take(1)
            mode == "full" -> catalog.take(3)
            selectedFiles?.isNotEmpty() == true -> catalog.filter { it.ggufFile in selectedFiles }
                .also { if (it.isEmpty()) throw IllegalStateException("所选模型文件不在内置下载列表中") }
            else -> catalog.take(2)
        }
        val task = DownloadTask("phone_dl_${System.currentTimeMillis()}", targets)
        repo.addTask(task)

        try {
            withContext(Dispatchers.IO) {
                // 存储空间预检
                try {
                    val stat = StatFs(modelsDir.absolutePath)
                    val freeB = stat.availableBytes
                    var needB = 0L
                    for (item in targets) {
                        val dest = File(modelsDir, item.ggufFile)
                        val tmp = File(modelsDir, item.ggufFile + ".part")
                        val done = if (tmp.exists()) tmp.length() else 0L
                        if (!(dest.exists() && dest.length() > 50L * 1024 * 1024)) {
                            needB += maxOf(0L, item.sizeBytes - done)
                        }
                    }
                    if (freeB < needB + 300L * 1024 * 1024) {
                        throw IllegalStateException(
                            "手机剩余存储空间不足：还需下载约 %.2fGB，当前仅剩 %.2fGB（需额外预留 0.3GB 余量）。请先清理空间或改下 0.5B 小模型。"
                                .format(needB / 1073741824.0, freeB / 1073741824.0))
                    }
                } catch (e: RuntimeException) {
                    throw e
                } catch (_: Exception) { /* StatFs 不可用时跳过预检 */ }

                for (item in targets) {
                    val dest = File(modelsDir, item.ggufFile)
                    if (dest.exists() && dest.length() > 50L * 1024 * 1024 && hasGgufMagic(dest)) {
                        task.log("已有本地模型：${item.ggufFile}，跳过下载")
                        continue
                    }
                    val tmp = File(modelsDir, item.ggufFile + ".part")
                    val urls = listOf(
                        "https://modelscope.cn/models/${item.repo}/resolve/master/${item.ggufFile}",
                        "https://hf-mirror.com/${item.repo}/resolve/main/${item.ggufFile}",
                        "https://huggingface.co/${item.repo}/resolve/main/${item.ggufFile}",
                    )
                    var ok = false
                    var lastReason = ""
                    for (url in urls) {
                        try {
                            task.log("下载 ${item.ggufFile}（从 ${URL(url).host}）…")
                            var pos = if (tmp.exists()) tmp.length() else 0L
                            val conn = (URL(url).openConnection() as HttpURLConnection).apply {
                                connectTimeout = 15000
                                readTimeout = 45000
                                setRequestProperty("User-Agent", "Mozilla/5.0 (Linux; Android 13) Mobile")
                                if (pos > 0) setRequestProperty("Range", "bytes=$pos-")
                            }
                            val code = conn.responseCode
                            val append = pos > 0 && code == 206
                            if (!append) pos = 0
                            val total = (conn.contentLengthLong) + pos
                            var downloaded = pos
                            var lastPct = -1
                            var lastT = System.currentTimeMillis()
                            tmp.parentFile?.mkdirs()
                            val fos = java.io.FileOutputStream(tmp, append)
                            conn.inputStream.use { ins ->
                                val buf = ByteArray(256 * 1024)
                                while (true) {
                                    val n = ins.read(buf)
                                    if (n < 0) break
                                    fos.write(buf, 0, n)
                                    downloaded += n
                                    val now = System.currentTimeMillis()
                                    if (total > 0 && now - lastT > 400) {
                                        lastT = now
                                        val pct = (downloaded * 100 / total).toInt()
                                        if (pct != lastPct) {
                                            lastPct = pct
                                            task.progress = minOf(99, pct)
                                            task.log("下载 ${item.ggufFile}: $pct% (${downloaded / 1048576}/${total / 1048576} MB)")
                                        }
                                    }
                                }
                            }
                            fos.close()
                            if (total > 0 && tmp.length() < total) {
                                throw java.io.IOException("传输提前中断（${tmp.length()}/$total 字节，已保留断点可续传）")
                            }
                            if (!hasGgufMagic(tmp) || tmp.length() < 40L * 1024 * 1024) {
                                tmp.delete()
                                throw java.io.IOException("下载内容不是有效的 GGUF 模型文件（文件头校验失败），切换线路重试")
                            }
                            tmp.renameTo(dest)
                            ok = true
                            task.log("${item.ggufFile} 下载完成并校验通过！")
                            break
                        } catch (e: Exception) {
                            lastReason = "${e.javaClass.simpleName}: ${e.message}"
                            task.log("线路暂不可用或中断（${lastReason.take(90)}），3 秒后切换/重试…")
                            Thread.sleep(3000)
                        }
                    }
                    if (!ok) throw IllegalStateException("${item.ggufFile} 下载失败（${lastReason.take(100)}）。请检查网络后重试，已下载部分支持断点续传。")
                }

                // 把已下载的模型绑定到槽位：主持人优先大模型
                val have = PhoneCatalog.ITEMS.map { it.ggufFile }
                    .filter { File(modelsDir, it).let { f -> f.exists() && f.length() > 50L * 1024 * 1024 } }
                    .ifEmpty { listOf(targets[0].ggufFile) }
                val largerFirst = have.sortedBy { f ->
                    when { "3b" in f -> 0; "1.5b" in f -> 1; else -> 2 }
                }
                val prov = if (provider == "mock") "mock" else "android_local"
                var i = 0
                for ((k, _) in repo.config.snapshot()) {
                    var fname = have[i % have.size]
                    if (k == "host" || k == "survivor_2") fname = largerFirst[0]
                    repo.config.slots[k] = repo.config.slots[k]!!.copy(
                        provider = prov, ggufFile = fname, model = fname.removeSuffix(".gguf"))
                    i++
                }
                repo.saveConfig()
                task.log("全部就绪！所有角色已绑定手机本机模型，开始离线怪谈吧。")
            }
            task.state = "done"
            task.progress = 100
        } catch (e: Exception) {
            task.state = "error"
            task.log("出错：${e.message}")
        }
    }

    fun hasGgufMagic(f: File): Boolean = try {
        val head = f.inputStream().use { it.readNBytes(4) }
        head.contentEquals(byteArrayOf(0x47, 0x47, 0x55, 0x46)) // "GGUF"
    } catch (_: Exception) { false }
}

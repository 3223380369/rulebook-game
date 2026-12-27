package com.rulebook.game.data

import com.rulebook.game.llm.SlotConfig
import com.rulebook.game.engine.Tunables
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import org.json.JSONObject
import java.io.File

/** 应用配置（对应 android_server.py 的 CONFIG：6 槽位 + 全局参数 + JSON 持久化）
 *  v2.0.2：加入 configVersion 状态流——槽位修改后 UI 自动重组，彻底解决"点了没反应"。 */
class AppConfig {
    val slots: MutableMap<String, SlotConfig> = linkedMapOf(
        "host" to SlotConfig(provider = "mock", model = "离线主持人"),
        "survivor_1" to SlotConfig(provider = "mock", model = "离线人格·林晚"),
        "survivor_2" to SlotConfig(provider = "mock", model = "离线人格·陈默"),
        "survivor_3" to SlotConfig(provider = "mock", model = "离线人格·老周"),
        "survivor_4" to SlotConfig(provider = "mock", model = "离线人格·苏叶"),
        "survivor_5" to SlotConfig(provider = "mock", model = "离线人格·阿凯"),
        "scriptwriter" to SlotConfig(provider = "mock", model = "离线执笔人（程序化随机）"),
    )

    private val _version = MutableStateFlow(0L)
    val version: StateFlow<Long> = _version

    @Volatile
    var rawGlobal: JSONObject = JSONObject()
        private set

    @Volatile
    var modelsJsonActive: Boolean = false

    /** v2.0.6：观战模式中替玩家做关键决策的槽位（可在模型面板切换） */
    @Volatile
    var autoDecisionSlot: String = "survivor_1"

    /** 槽位修改的唯一入口：更新 + bump 版本（UI 收集此流自动重组） */
    fun updateSlot(slot: String, cfg: SlotConfig) {
        slots[slot] = cfg
        bump()
    }

    fun bump() { _version.value = System.currentTimeMillis() }

    // ---------- 持久化 ----------
    fun load(userCfg: File, factoryCfg: File, modelsDir: File, defaultGguf: Map<String, String>) {
        val fromSaved = userCfg.exists()
        val src = if (fromSaved) userCfg else factoryCfg
        var json: JSONObject? = null
        try {
            json = JSONObject(src.readText())
        } catch (_: Exception) {
            try { json = JSONObject(factoryCfg.readText()) } catch (_: Exception) {}
        }
        if (json == null) return
        val slotsJson = json.optJSONObject("slots") ?: JSONObject()
        for (key in slots.keys) {
            val sc = slotsJson.optJSONObject(key)
            if (sc == null) {
                val prov = slots[key]!!.provider
                if (!fromSaved && prov != "mock" && prov != "android_local") {
                    slots[key] = slots[key]!!.copy(provider = "mock")
                }
                continue
            }
            var provider = sc.optString("provider", "mock")
            if (!fromSaved && provider != "mock" && provider != "android_local") provider = "android_local"
            if (provider !in listOf("mock", "android_local", "openai")) provider = "mock"
            val gguf = sc.optString("gguf_file", defaultGguf[sc.optString("model")] ?: "")
            val model = sc.optString("model", "")
            var cfg = SlotConfig(provider, model, gguf, sc.optString("base_url", ""), sc.optString("api_key", ""))
            if (provider == "android_local") {
                val f = File(modelsDir, gguf)
                if (!f.exists() || f.length() <= 1024 * 1024) cfg = cfg.copy(provider = "mock")
            }
            slots[key] = cfg
        }
        rawGlobal = json.optJSONObject("global") ?: JSONObject()
        Tunables.applyFromGlobal(rawGlobal)
        bump()
    }

    fun save(userCfg: File) {
        try {
            rawGlobal = Tunables.toGlobalJson() // 参数中心回写
            userCfg.parentFile?.mkdirs()
            val root = JSONObject()
            val slotsJson = JSONObject()
            for ((k, v) in slots) {
                slotsJson.put(k, JSONObject()
                    .put("provider", v.provider)
                    .put("model", v.model)
                    .put("gguf_file", v.ggufFile)
                    .put("base_url", v.baseUrl)
                    .put("api_key", v.apiKey))
            }
            root.put("slots", slotsJson)
            root.put("global", rawGlobal)
            val tmp = File(userCfg.parentFile, userCfg.name + ".part")
            tmp.writeText(root.toString(2))
            tmp.renameTo(userCfg)
            bump()
        } catch (_: Exception) {
        }
    }

    fun offlineMode(offline: Boolean) {
        for ((k, v) in slots) {
            slots[k] = v.copy(provider = if (offline) "mock" else "android_local")
        }
        bump()
    }

    fun allMock(): Boolean = slots.values.all { it.provider == "mock" }
}

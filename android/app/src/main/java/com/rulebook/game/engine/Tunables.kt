package com.rulebook.game.engine

import org.json.JSONObject
import kotlin.math.max
import kotlin.math.min

/** v2.0.2 参数中心：消灭散落各处的魔法数字。
 *  全部可调参数集中于此，并持久化到配置 global 字段（模型面板可在线修改）。 */
object Tunables {
    // 推理参数（默认值按设备动态计算，可被配置覆盖）
    var llamaThreads: Int = minOf(8, maxOf(2, Runtime.getRuntime().availableProcessors()))
    var llamaCtxSize: Int = 4096
    var llamaMaxTokens: Int = 260
    var llamaTemperature: Double = 0.85
    var openaiTemperature: Double = 0.85
    var openaiMaxTokens: Int = 300
    var httpTimeoutMs: Int = 120_000
    var ttsPitch: Double = 0.88
    var ttsRate: Double = 0.95

    // 默认连接地址（不再是 UI 里写死的字符串字面量）
    const val DEFAULT_PC_URL: String = "http://192.168.1.100:8787"
    const val DEFAULT_ENGINE_URL: String = "http://127.0.0.1:8080/v1"

    /** 按设备内存自适应上下文窗口（借鉴 PocketPal deviceRules 思路） */
    fun adaptToDevice(ramGb: Double) {
        llamaCtxSize = when {
            ramGb >= 8 -> 8192
            ramGb >= 5 -> 6144
            else -> 4096
        }
    }

    fun applyFromGlobal(json: JSONObject?) {
        if (json == null) return
        llamaThreads = max(1, json.optInt("llama_threads", llamaThreads))
        llamaCtxSize = max(1024, json.optInt("llama_ctx", llamaCtxSize))
        llamaMaxTokens = max(16, json.optInt("llama_max_tokens", llamaMaxTokens))
        llamaTemperature = json.optDouble("llama_temperature", llamaTemperature)
        openaiTemperature = json.optDouble("openai_temperature", openaiTemperature)
        openaiMaxTokens = max(16, json.optInt("openai_max_tokens", openaiMaxTokens))
        httpTimeoutMs = max(10_000, json.optInt("http_timeout_ms", httpTimeoutMs))
        ttsPitch = json.optDouble("tts_pitch", ttsPitch)
        ttsRate = json.optDouble("tts_rate", ttsRate)
    }

    fun toGlobalJson(): JSONObject = JSONObject().apply {
        put("llama_threads", llamaThreads)
        put("llama_ctx", llamaCtxSize)
        put("llama_max_tokens", llamaMaxTokens)
        put("llama_temperature", llamaTemperature)
        put("openai_temperature", openaiTemperature)
        put("openai_max_tokens", openaiMaxTokens)
        put("http_timeout_ms", httpTimeoutMs)
        put("tts_pitch", ttsPitch)
        put("tts_rate", ttsRate)
    }
}

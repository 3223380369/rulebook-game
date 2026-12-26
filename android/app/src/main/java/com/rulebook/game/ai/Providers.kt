package com.rulebook.game.ai

import org.json.JSONArray
import org.json.JSONObject
import java.net.HttpURLConnection
import java.net.URL

/** 统一推理引擎抽象（借鉴 PocketPal completionEngines 设计）：
 *  - android_local: llama.cpp JNI（进程内原生推理）
 *  - openai:        OpenAI 兼容 HTTP API（MobiInfer / PocketPal / llama-server / Ollama）
 *  - mock:          离线人格（由 MockBrain 兜底，不经过本类）
 */
class LlmException(message: String) : Exception(message)

data class ChatMessage(val role: String, val content: String)

data class SlotConfig(
    val provider: String = "mock",           // android_local | openai | mock
    val model: String = "",
    val ggufFile: String = "",
    val baseUrl: String = "",                // openai 模式
    val apiKey: String = "",
)

data class ProbeResult(val status: String, val detail: String)

object Providers {
    private const val TIMEOUT_MS = 120_000

    /** 单轮对话补全：本地走 JNI，远程走 OpenAI 兼容 /chat/completions。返回 (文本, 模型标签)。 */
    fun chatOnce(slot: SlotConfig, messages: List<ChatMessage>, global: JSONObject?): Pair<String, String> {
        return when (slot.provider) {
            "android_local" -> chatLocal(slot, messages, global)
            "openai" -> chatOpenAi(slot, messages, global)
            else -> throw LlmException("槽位未连接任何推理引擎（provider=${slot.provider}）")
        }
    }

    /** llama.cpp 原生推理：把 system+user 拼成 Qwen 风格 chat 模板喂给 JNI 后端 */
    private fun chatLocal(slot: SlotConfig, messages: List<ChatMessage>, global: JSONObject?): Pair<String, String> {
        val sb = StringBuilder()
        for (m in messages) {
            when (m.role) {
                "system" -> sb.append("<|im_start|>system\n").append(m.content).append("<|im_end|>\n")
                "user" -> sb.append("<|im_start|>user\n").append(m.content).append("<|im_end|>\n")
                "assistant" -> sb.append("<|im_start|>assistant\n").append(m.content).append("<|im_end|>\n")
            }
        }
        sb.append("<|im_start|>assistant\n")
        val prompt = sb.toString()
        val maxTokens = global?.optInt("llama_max_tokens", 260) ?: 260
        val text = com.rulebook.game.native.LocalModelRuntime
            .generateBlocking(slot.ggufFile, prompt, maxTokens)
            ?: throw LlmException("本机 llama.cpp 引擎返回空结果（模型未加载或内存不足）")
        // 清理可能出现的模板残片
        val cleaned = text.replace("<|im_end|>", "").replace("<|im_start|>", "").trim()
        if (cleaned.isEmpty()) throw LlmException("模型返回了空内容")
        return cleaned to (slot.model.ifEmpty { slot.ggufFile })
    }

    /** OpenAI 兼容 chat completions（非流式，拿 choices[0].message.content） */
    private fun chatOpenAi(slot: SlotConfig, messages: List<ChatMessage>, global: JSONObject?): Pair<String, String> {
        if (slot.baseUrl.isBlank()) throw LlmException("外部引擎接口地址为空")
        val body = JSONObject().apply {
            put("model", slot.model.ifEmpty { "local-model" })
            put("stream", false)
            put("temperature", global?.optDouble("openai_temperature", 0.85) ?: 0.85)
            put("max_tokens", global?.optInt("openai_max_tokens", 300) ?: 300)
            val arr = JSONArray()
            for (m in messages) {
                if (m.role == "system") {
                    // 小模型思考链截断规避：关闭 reasoning（部分引擎支持）
                    arr.put(JSONObject().put("role", "system").put("content", m.content + "\n（直接给结论，不要输出思考过程）"))
                } else {
                    arr.put(JSONObject().put("role", m.role).put("content", m.content))
                }
            }
            put("messages", arr)
        }
        val conn = openHttp(slot.baseUrl.trimEnd('/') + "/chat/completions", "POST")
        conn.setRequestProperty("Content-Type", "application/json")
        if (slot.apiKey.isNotBlank()) conn.setRequestProperty("Authorization", "Bearer ${slot.apiKey}")
        conn.outputStream.use { it.write(body.toString().toByteArray(Charsets.UTF_8)) }
        val code = conn.responseCode
        val resp = (if (code in 200..299) conn.inputStream else conn.errorStream)?.readBytes()?.toString(Charsets.UTF_8) ?: ""
        if (code !in 200..299) throw LlmException("HTTP $code: ${resp.take(160)}")
        val obj = JSONObject(resp)
        val content = obj.optJSONArray("choices")?.optJSONObject(0)?.optJSONObject("message")?.optString("content")
        if (content.isNullOrBlank()) throw LlmException("引擎返回空内容")
        return content.trim() to (obj.optString("model", slot.model))
    }

    /** 探测槽位健康度 */
    fun probe(slot: SlotConfig): ProbeResult {
        return try {
            when (slot.provider) {
                "mock" -> ProbeResult("mock", "离线人格模式")
                "android_local" -> {
                    val ready = com.rulebook.game.native.LocalModelRuntime.isModelReady(slot.ggufFile)
                    if (ready) ProbeResult("online", "本机 llama.cpp 已就绪：${slot.ggufFile}")
                    else ProbeResult("offline", "本机模型未加载：${slot.ggufFile}")
                }
                "openai" -> {
                    if (slot.baseUrl.isBlank()) return ProbeResult("offline", "未配置接口地址")
                    val conn = openHttp(slot.baseUrl.trimEnd('/') + "/models", "GET")
                    if (slot.apiKey.isNotBlank()) conn.setRequestProperty("Authorization", "Bearer ${slot.apiKey}")
                    val code = conn.responseCode
                    if (code in 200..299) ProbeResult("online", "外部引擎在线：${slot.baseUrl}")
                    else ProbeResult("offline", "外部引擎响应 HTTP $code")
                }
                else -> ProbeResult("offline", "未知 provider")
            }
        } catch (e: Exception) {
            ProbeResult("offline", "连接失败：${e.message?.take(80) ?: e.javaClass.simpleName}")
        }
    }

    private fun openHttp(url: String, method: String): HttpURLConnection {
        val conn = URL(url).openConnection() as HttpURLConnection
        conn.requestMethod = method
        conn.connectTimeout = 8000
        conn.readTimeout = TIMEOUT_MS
        return conn
    }
}

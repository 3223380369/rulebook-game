package com.rulebook.game.llm

import org.json.JSONArray
import org.json.JSONObject
import java.io.BufferedReader
import java.io.InputStreamReader
import java.net.HttpURLConnection
import java.net.URL
import java.net.URLEncoder

/** LLM 接入层（借鉴 PocketPal src/api/openai.ts 的会话封装）：
 *  统一 OpenAI Chat Completions 兼容协议，覆盖 ①内置 llama.cpp JNI ②MobiInfer/PocketPal 本机 API ③ollama ④远程 API。 */
class LlmException(message: String) : Exception(message)

data class ChatMessage(val role: String, val content: String)



data class ProbeResult(val status: String, val detail: String)

/** v2.3.5：SlotConfig 实体随 LLM 域迁入 llm 包（原 ai.SlotConfig） */
data class SlotConfig(
    val provider: String = "mock",           // android_local | openai | mock
    val model: String = "",
    val ggufFile: String = "",
    val baseUrl: String = "",                // openai 模式
    val apiKey: String = "",
)

object Providers {

    /** 单轮对话补全（非流式，游戏对话均为短文本）。返回 (文本, 模型标签)。 */
    fun chatOnce(slot: SlotConfig, messages: List<ChatMessage>, global: JSONObject?): Pair<String, String> {
        return when (slot.provider) {
            "android_local" -> chatLocal(slot, messages, global)
            "openai" -> chatOpenAi(slot, messages, global)
            else -> throw LlmException("槽位未连接任何推理引擎（provider=${slot.provider}）")
        }
    }

    /** llama.cpp 原生推理：system/user 分开传给 C++，由 C++ 侧按模型自带 chat template 组装提示词 */
    private fun chatLocal(slot: SlotConfig, messages: List<ChatMessage>, global: JSONObject?): Pair<String, String> {
        val sys = messages.firstOrNull { it.role == "system" }?.content ?: ""
        val user = messages.lastOrNull { it.role == "user" }?.content ?: ""
        val maxTokens = com.rulebook.game.engine.Tunables.llamaMaxTokens
        val text = com.rulebook.game.native.LocalModelRuntime
            .generateBlocking(slot.ggufFile, sys, user, maxTokens)
            ?: throw LlmException("本机 llama.cpp 引擎返回空结果（模型未加载或内存不足）")
        val cleaned = text.replace("<|im_end|>", "").replace("<|im_start|>", "").trim()
        if (cleaned.isEmpty()) throw LlmException("模型返回了空内容")
        return cleaned to (slot.model.ifEmpty { slot.ggufFile })
    }

    /** OpenAI 兼容 chat completions（非流式，拿 choices[0].message.content） */
    private fun chatOpenAi(slot: SlotConfig, messages: List<ChatMessage>, @Suppress("UNUSED_PARAMETER") global: JSONObject?): Pair<String, String> {
        if (slot.baseUrl.isBlank()) throw LlmException("外部引擎接口地址为空")
        var withThinking = true
        var lastErr: LlmException? = null
        // PocketPal 原版 LocalApiServerStore 最多 2 个在途请求，超出直接 503 不排队；
        // MobiInfer / 其它 OpenAI 兼容服务也可能返回 429。这里在客户端退避重试。
        repeat(5) { attempt ->
            try {
                return doOpenAiRequest(slot, messages, withThinking)
            } catch (e: LlmException) {
                lastErr = e
                val msg = e.message ?: ""
                when {
                    // 引擎不支持 chat_template_kwargs 时返回 400，去掉字段再试一次
                    withThinking && msg.startsWith("HTTP 400") -> { withThinking = false; Unit }
                    msg.startsWith("HTTP 503") || msg.startsWith("HTTP 429") || msg.contains("server_busy") -> {
                        try { Thread.sleep(600L * (attempt + 1)) } catch (_: InterruptedException) { Thread.currentThread().interrupt() }
                        Unit
                    }
                    else -> throw e
                }
            }
        }
        throw lastErr ?: LlmException("外部引擎请求失败")
    }

    /** 单次 OpenAI 兼容请求；withThinking=false 用于兼容不支持 chat_template_kwargs 的引擎 */
    private fun doOpenAiRequest(slot: SlotConfig, messages: List<ChatMessage>, withThinking: Boolean): Pair<String, String> {
        val body = JSONObject().apply {
            put("model", slot.model.ifEmpty { "local-model" })
            put("stream", false)
            put("temperature", com.rulebook.game.engine.Tunables.openaiTemperature)
            put("max_tokens", com.rulebook.game.engine.Tunables.openaiMaxTokens)
            if (withThinking) {
                // 关闭思考链，避免小模型把 max_tokens 全耗在 <think> 里导致空回复
                put("chat_template_kwargs", JSONObject().put("enable_thinking", false))
            }
            val arr = JSONArray()
            for (m in messages) {
                if (m.role == "system") {
                    // 小模型思考链截断规避：要求直接给结论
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
        val resp = (if (code in 200..299) conn.inputStream else conn.errorStream)
            ?.bufferedReader(Charsets.UTF_8)?.use { it.readText() } ?: ""
        if (code !in 200..299) throw LlmException("HTTP $code: ${resp.take(160)}")
        val obj = JSONObject(resp)
        val content = obj.optJSONArray("choices")?.optJSONObject(0)?.optJSONObject("message")?.optString("content")
        if (content.isNullOrBlank()) throw LlmException("引擎返回空内容")
        return content.trim() to (obj.optString("model", slot.model))
    }

    /** 探测槽位健康度（借鉴 PocketPal servers/detect.ts） */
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

    /** HuggingFace GGUF 搜索（借鉴 PocketPal src/api/hf.ts；走 hf-mirror 兜底） */
    fun searchHfModels(query: String, limit: Int = 20): List<HfModel> {
        val q = URLEncoder.encode(query, "UTF-8")
        val endpoints = listOf(
            "https://huggingface.co/api/models?search=$q&filter=gguf&limit=$limit&sort=downloads&direction=-1",
            "https://hf-mirror.com/api/models?search=$q&filter=gguf&limit=$limit&sort=downloads&direction=-1",
        )
        for (ep in endpoints) {
            try {
                val conn = URL(ep).openConnection() as HttpURLConnection
                conn.connectTimeout = 8000
                conn.readTimeout = 15000
                conn.setRequestProperty("User-Agent", "RulebookGame/2.0")
                val text = BufferedReader(InputStreamReader(conn.inputStream, Charsets.UTF_8)).use { it.readText() }
                conn.disconnect()
                val arr = JSONArray(text)
                val out = mutableListOf<HfModel>()
                for (i in 0 until arr.length()) {
                    val o = arr.getJSONObject(i)
                    out.add(HfModel(o.optString("id"), o.optInt("downloads", 0)))
                }
                return out
            } catch (_: Exception) { /* 换线路 */ }
        }
        return emptyList()
    }

    data class HfModel(val id: String, val downloads: Int)

    private fun openHttp(url: String, method: String): HttpURLConnection {
        val conn = URL(url).openConnection() as HttpURLConnection
        conn.requestMethod = method
        conn.connectTimeout = 8000
        conn.readTimeout = com.rulebook.game.engine.Tunables.httpTimeoutMs
        return conn
    }
}

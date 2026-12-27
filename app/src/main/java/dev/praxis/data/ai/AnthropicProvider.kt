package dev.praxis.data.ai

import dev.praxis.core.ai.AiError
import dev.praxis.core.ai.AiErrorKind
import dev.praxis.core.ai.AiException
import dev.praxis.core.ai.AiProvider
import dev.praxis.core.ai.AiStreamEvent
import dev.praxis.core.ai.AnthropicRequestBuilder
import dev.praxis.core.ai.AnthropicStreamAssembler
import dev.praxis.core.ai.ChatRequest
import dev.praxis.core.ai.SseParser
import dev.praxis.core.gateway.ProviderProtocol
import dev.praxis.core.gateway.ProviderProtocols
import dev.praxis.core.model.settings.CustomHeader
import java.io.IOException
import java.util.concurrent.TimeUnit
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.withContext
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import okhttp3.Response

/**
 * Anthropic Messages 协议的 provider（文档 §5.1）。
 *
 * ## 与 [OpenAiCompatProvider] 的关系
 *
 * 两者实现同一个 [AiProvider]，差异全在协议层：
 * 编码用 [AnthropicRequestBuilder]、组装用 [AnthropicStreamAssembler]、
 * 鉴权头用 `x-api-key` + 版本头（不是 `Bearer`）。
 * **错误分类是共享的**（[dev.praxis.core.gateway.UpstreamErrorClassifier]）——
 * 429/401/413 的判定与协议无关，重复写一遍必然漂移。
 */
class AnthropicProvider(
    private val baseUrl: String,
    private val apiKey: String,
    /** 调试：记请求/响应摘要（不含对话内容）。见 GatewayProvider 的说明。 */
    private val debug: Boolean = false,
    /** 出站 URL 的查询串后缀（上游 quirks.urlSuffix，GLM/MiniMax 要 ?beta=true）。 */
    private val urlSuffix: String = "",
    /** 给工具补 type:"custom"（上游 quirks.anthropicToolType，MiniMax 要求）。 */
    private val toolTypeCustom: Boolean = false,
    private val customHeaders: List<CustomHeader> = emptyList(),
    /** 客户端 UA 伪装（见 `ModelAdvancedSettings.clientUa`）。空串 = 不改。 */
    private val clientUa: String = "",
    private val client: OkHttpClient = defaultClient(),
) : AiProvider {

    override val displayName: String = "Anthropic Messages"

    override fun stream(request: ChatRequest): Flow<AiStreamEvent> = flow {
        val body = AnthropicRequestBuilder.build(request, toolTypeCustom = toolTypeCustom)
        if (debug) {
            dev.praxis.core.data.log.PraxisLogger.i(
                "gateway",
                "请求(Messages) → 模型=" + request.model + " 消息=" + request.messages.size +
                    " 工具=" + request.tools.size + " 正文=" + body.length + " 字节",
            )
        }

        val httpRequest = Request.Builder()
            .url(endpoint())
            .addHeader("Content-Type", "application/json")
            .addHeader("Accept", "text/event-stream")
            .apply {
                // 客户端 UA 伪装（与 OpenAiCompatProvider 同一做法：header 替换）。
                if (clientUa.isNotBlank()) {
                    header("User-Agent", clientUa.replace("\r", "").replace("\n", "").trim())
                }
                // 鉴权头按协议来：Anthropic 用 x-api-key + 版本头，Bearer 会被拒。
                ProviderProtocols
                    .authHeaders(ProviderProtocol.AnthropicMessages, apiKey)
                    .forEach { (name, value) -> addHeader(name, value) }
                customHeaders.forEach { (name, value) ->
                    val trimmed = name.trim()
                    // 伪装生效时跳过 User-Agent —— 否则 addHeader 会追加出
                    // 第二个 User-Agent，上游取第一个（旧值），伪装静默失效。
                    if (clientUa.isNotBlank() && trimmed.equals("User-Agent", ignoreCase = true)) {
                        return@forEach
                    }
                    if (trimmed.isNotEmpty()) {
                        addHeader(trimmed, value.replace("\r", "").replace("\n", "").trim())
                    }
                }
            }
            .post(body.toRequestBody(JSON_MEDIA_TYPE))
            .build()
        val response: Response = try {
            client.newCall(httpRequest).execute()
        } catch (io: IOException) {
            throw AiException(
                AiError(
                    kind = AiErrorKind.NETWORK,
                    message = io.message ?: "network failure",
                    cause = io,
                ),
            )
        }
        response.use { resp ->
            if (debug) {
                dev.praxis.core.data.log.PraxisLogger.i(
                    "gateway",
                    "响应(Messages) ← HTTP=" + resp.code,
                )
            }
            if (!resp.isSuccessful) {
                val errText = runCatching { resp.body?.string() }.getOrNull().orEmpty()
                throw AiException(
                    AiError(
                        kind = dev.praxis.core.gateway.UpstreamErrorClassifier
                            .classify(resp.code, errText),
                        message = "HTTP " + resp.code + ": " + errText.take(300),
                        retryAfterMillis = resp.header("Retry-After")
                            ?.toLongOrNull()?.times(1000),
                    ),
                )
            }
            val source = resp.body?.source()
                ?: throw AiException(AiError(AiErrorKind.PROTOCOL, "响应没有正文"))

            val sse = SseParser()
            val assembler = AnthropicStreamAssembler()
            while (true) {
                val line = withContext(Dispatchers.IO) { source.readUtf8Line() } ?: break
                sse.feed(line + "\n").forEach { payload ->
                    assembler.feed(payload).forEach { emit(it) }
                }
            }
            // 未以空行结尾的最后一件事也要吃进去。
            sse.finish().forEach { payload ->
                assembler.feed(payload).forEach { emit(it) }
            }

            // 上游在流里报的 error：抛出去让上层按失败处理（而不是当成正常结束）。
            assembler.errorMessage()?.let { message ->
                throw AiException(AiError(AiErrorKind.SERVER, message))
            }

            assembler.finish().forEach { emit(it) }
        }
    }

    private fun endpoint(): String {
        val base = baseUrl.trimEnd('/')
        // urlSuffix 追加在路径**之后**（GLM / MiniMax 的 Claude 兼容端点要 ?beta=true）。
        return base + ProviderProtocols.path(ProviderProtocol.AnthropicMessages) + urlSuffix
    }

    private companion object {
        val JSON_MEDIA_TYPE = "application/json; charset=utf-8".toMediaType()

        fun defaultClient(): OkHttpClient = OkHttpClient.Builder()
            .connectTimeout(20, TimeUnit.SECONDS)
            .readTimeout(120, TimeUnit.SECONDS)
            .build()
    }
}

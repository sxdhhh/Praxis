package dev.praxis.data.ai

import dev.praxis.core.ai.AiError
import dev.praxis.core.ai.AiErrorKind
import dev.praxis.core.ai.AiException
import dev.praxis.core.ai.AiProvider
import dev.praxis.core.ai.AiStreamEvent
import dev.praxis.core.ai.ChatEndpoint
import dev.praxis.core.ai.ChatMessage
import dev.praxis.core.ai.ChatRequest
import dev.praxis.core.ai.ChatRole
import dev.praxis.core.ai.OpenAiStreamAssembler
import dev.praxis.core.ai.ThinkingEffort
import dev.praxis.core.ai.SseParser
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.flow.flowOn
import kotlinx.coroutines.withContext
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.add
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.put
import kotlinx.serialization.json.putJsonArray
import kotlinx.serialization.json.putJsonObject
import okhttp3.MediaType
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.RequestBody.Companion.toRequestBody
import okhttp3.Response
import java.io.IOException
import java.util.concurrent.TimeUnit

/**
 * OpenAI 兼容协议的 Provider。
 *
 * 一个实现覆盖绝大多数服务商（OpenAI / DeepSeek / Moonshot / 各类中转），
 * 因为它们都遵循同一套 `/chat/completions` + SSE 协议。
 * 协议不一致（Anthropic、Gemini）再单独写实现，不在这里堆 if 分支 ——
 * 那会让这个类变成「谁都不敢改」的巨石。
 *
 * ## 关键设计
 *
 * 1. **流式为主，非流式为辅**：默认走 SSE；`ChatRequest.stream = false`
 *    时走一次性解析（两种响应体形状不同，见 `emitNonStreaming`）。
 *    仍不提供第二套 provider 接口 —— 上层始终消费同一个 `Flow<AiStreamEvent>`。
 * 2. **HTTP 错误用 [AiError] 归类**：不让 OkHttp 的异常类型泄漏到上层。
 * 3. **读流在 IO 调度器**：`flowOn(Dispatchers.IO)` 保证网络读不阻塞主线程。
 */
class OpenAiCompatProvider(
    private val baseUrl: String,
    private val apiKey: String,
    /**
     * 用户自定义请求头（设置页「自定义请求头」分区）。
     *
     * ## 为什么默认值放在这里而不是让调用方一定传
     *
     * 标题生成、模型列表拉取等调用点不关心自定义头，传空表等于
     * 「没有额外要求」。给默认值才能让这些调用点不改一行、行为不变。
     *
     * ## 与内置头的顺序
     *
     * 自定义头**后加**：OkHttp 的 `addHeader` 是追加，不是覆盖。
     * 所以用户填 `Authorization: Bearer xxx` 时，请求会带两个
     * Authorization —— 这是刻意的：中转站有时要求保留原始 Bearer，
     * 同时又要求一个自定义标识头。若用户想**替换**内置 Authorization，
     * 他应当把 apiKey 留空（见 `stream()` 里的 `isNotBlank` 判断）。
     */
    /** 调试：记请求/响应摘要（不含对话内容）。见 GatewayProvider 的说明。 */
    private val debug: Boolean = false,
    /** 出站 URL 的查询串后缀（上游 quirks.urlSuffix）。空串 = 不加。 */
    private val urlSuffix: String = "",
    private val customHeaders: List<dev.praxis.core.model.settings.CustomHeader> =
        emptyList(),
    /**
     * 客户端 UA 伪装（设置页「客户端 UA 伪装」）。
     *
     * 空串 = 不改（与没有这个功能之前完全一致）。
     * 非空时用 `header()`（**替换**）而不是 `addHeader()`（追加）——
     * 见 `ModelAdvancedSettings.clientUa` 的 KDoc：追加会让请求带两个
     * User-Agent，上游取第一个，伪装静默失效。
     */
    private val clientUa: String = "",
    private val client: OkHttpClient = defaultClient(),
    private val json: Json = Json { ignoreUnknownKeys = true; isLenient = true },
) : AiProvider {

    override val displayName: String = "OpenAI 兼容"

    override fun stream(request: ChatRequest): Flow<AiStreamEvent> = flow {
        // buildRequestBody 返回 JsonObject；toRequestBody 只接受 String/ByteArray，
        // 这里显式 toString() 一次，避免依赖隐式转换。
        val body = buildRequestBody(request).toString()
        if (debug) {
            // 只记元数据：日志页对用户承诺过「不含对话内容与密钥」。
            dev.praxis.core.data.log.PraxisLogger.i(
                "gateway",
                "请求 → 模型=" + request.model + " 消息=" + request.messages.size +
                    " 工具=" + request.tools.size + " 正文=" + body.length + " 字节",
            )
        }

        val httpRequest = Request.Builder()
            .url(endpoint())
            .addHeader("Content-Type", "application/json")
            .addHeader("Accept", "text/event-stream")
            .apply {
                // 客户端 UA 伪装：用 header() 替换（不是 addHeader 追加）。
                //
                // ## 伪装值优先于自定义头里的 User-Agent
                //
                // 两者都在「自定义请求头」区可填，语义会打架。定的是
                // **伪装赢**：用户显式在「客户端 UA 伪装」里选了 Codex，
                // 却因为早先随手在自定义头里填过一条 User-Agent 而发不出去，
                // 那种「选了没反应」比「自定义头被覆盖」更难排查。
                //
                // 所以在下面的自定义头循环里会**跳过** User-Agent ——
                // 否则 addHeader 会追加出第二个 User-Agent，上游取第一个
                // （也就是伪装值之外的旧值），伪装静默失效。
                if (clientUa.isNotBlank()) {
                    header("User-Agent", clientUa.replace("\r", "").replace("\n", "").trim())
                }
                if (apiKey.isNotBlank()) addHeader("Authorization", "Bearer $apiKey")
                // 用户自定义头（设置页可配）。
                //
                // ## 为什么要过滤非法头名
                //
                // OkHttp 对头名做严格校验，含空格 / 冒号 / 中文的头名会抛
                // `IllegalArgumentException` —— 那会让**整个请求**崩掉，
                // 而用户只是多填了一行空行。这里静默跳过非法项：
                // 发得出去比「为了一个手误什么都不发」重要。
                customHeaders.forEach { (name, value) ->
                    val n = name.trim()
                    // 伪装生效时跳过 User-Agent（见上面那段：否则会出现两个）。
                    if (clientUa.isNotBlank() && n.equals("User-Agent", ignoreCase = true)) {
                        return@forEach
                    }
                    if (isValidHeaderName(n)) {
                        // 值里的换行也必须去掉：HTTP 头值不允许 CR/LF，
                        // 而用户从别处粘贴时很容易带上。
                        addHeader(n, value.replace("\r", "").replace("\n", "").trim())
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
                    "响应 ← HTTP=" + resp.code +
                        (resp.header("Retry-After")?.let { " Retry-After=" + it }.orEmpty()),
                )
            }
            if (!resp.isSuccessful) {
                val errText = runCatching { resp.body?.string() }.getOrNull().orEmpty()
                // 用分类器读正文，而不是只看状态码（文档 §7.4 的产出点）：
                // 429 可能是「额度耗尽」也可能只是限速；401 可能是密钥错也可能是令牌过期。
                // 只读状态码在这两类上必然误判，而误判的代价是**罚错账号**。
                throw AiException(
                    AiError(
                        kind = dev.praxis.core.gateway.UpstreamErrorClassifier
                            .classify(resp.code, errText),
                        message = "HTTP ${resp.code}: ${errText.take(300)}",
                        retryAfterMillis = resp.header("Retry-After")?.toLongOrNull()?.times(1000),
                    ),
                )
            }
            val source = resp.body?.source()
                ?: throw AiException(AiError(AiErrorKind.STREAM_INTERRUPTED, "empty response body"))
            // ── 非流式分支（2026-10-24 新增）──────────────────────────
            //
            // ## 为什么必须有这一支，而不是只把 `stream` 改成 false
            //
            // 非流式响应体是**一整段 JSON**，没有 `data:` 前缀；
            // 而下面的 SSE 解析器只认 `data: {...}` 行。若只改请求参数
            // 不补这一支，用户打开「关闭流式输出」后会得到**空回复**：
            // 请求成功、没有内容 —— 比不开这个开关更糟。
            //
            // ## 两种协议的形状差异
            //
            // ```
            // 流式:   {"choices":[{"delta":{"content":"你"}}]}
            // 非流式: {"choices":[{"message":{"content":"你好",
            //                     "tool_calls":[{"id":"call_a",
            //                       "function":{"name":"read_file",
            //                                   "arguments":"{\"path\":\"/a\"}"}}]}}]}
            // ```
            //
            // 关键差别：`delta` → `message`，且 `arguments` 是**完整 JSON**
            // （不像流式那样分片），所以不需要累加桶。
            if (!request.stream) {
                val raw = withContext(Dispatchers.IO) { source.readUtf8() }
                emitNonStreaming(raw, json).forEach { emit(it) }
                return@use
            }

            val sse = SseParser()
            val assembler = OpenAiStreamAssembler(json)

            while (true) {
                val line = withContext(Dispatchers.IO) { source.readUtf8Line() } ?: break
                // SSE 事件以空行分隔；readUtf8Line 逐行读，这里补回分隔符
                sse.feed(line + "\n").forEach { payload ->
                    assembler.feed(payload).forEach { emit(it) }
                    // 用量通常出现在最后一片（OpenAI 在 stream_options.include_usage 时如此）。
                    // 单独 emit：它不是正文的一部分，也不该进累积器。
                    dev.praxis.core.ai.OpenAiUsage.parseJson(payload)?.let { emit(it) }
                }
                if (line.isEmpty()) {
                    // 空行 = 一个事件结束
                }
            }

            // 多行拼接后可能还剩一条未以空行结尾的事件
            sse.finish().forEach { payload ->
                assembler.feed(payload).forEach { emit(it) }
                dev.praxis.core.ai.OpenAiUsage.parseJson(payload)?.let { emit(it) }
            }

            // ── 内容拦截（文档 §7.4，流式这一支）──
            //
            // 上游用 HTTP 200 + finish_reason=content_filter 表达拦截，此时流正常结束、没有报错。
            // 在 finish() 之前判：此刻还没下发 Done，抛出去上层可以安全换家。
            // 已经吐过内容时为 false（见 blockedWithoutOutput 的说明），不打断正常回复。
            if (assembler.blockedWithoutOutput()) {
                throw AiException(
                    AiError(
                        kind = AiErrorKind.CONTENT_BLOCKED,
                        message = "上游以内容策略拦截了这次生成（finish_reason=" +
                            (assembler.finishReasonOrNull() ?: "null") + "）",
                    ),
                )
            }
            assembler.finish().forEach { emit(it) }
        }
    }.flowOn(Dispatchers.IO)

    /**
     * 拼出真正的请求端点。
     *
     * 逻辑已抽到 [ChatEndpoint]（`core:ai`，纯 JVM 可单测）—— 那段规则有三个真实的
     * 失败史，必须被单测逐条钉住，放在本类里（Android 模块 + OkHttp）就只能靠真机试。
     *
     * 这里只留一行委托，避免出现「上游改了规则、这一份没改」的第二份实现。
     */
    private fun endpoint(): String = ChatEndpoint.resolve(baseUrl) + urlSuffix

    /**
     * 头名是否合法（RFC 7230 token）。
     *
     * ## 为什么要自己判而不交给 OkHttp
     *
     * OkHttp 抛的是 `IllegalArgumentException`，它会被外面当成
     * 「网络异常」报给用户，提示完全不搭（用户看到的是「网络失败」，
     * 实际是头名写错了）。这里先挡掉，只在日志层面留白。
     */
    private fun isValidHeaderName(name: String): Boolean {
        if (name.isEmpty()) return false
        return name.all { c ->
            c.isLetterOrDigit() || c in "!#$%&'*+-.^_`|~"
        }
    }

    private fun buildRequestBody(request: ChatRequest) = buildJsonObject {
        put("model", request.model)
        // 用请求里的开关，不再写死 true（见 `ChatRequest.stream` 的 KDoc）。
        //
        // ## 为什么这里不改别的行为
        //
        // 非流式时服务端返回的是一整段 JSON（没有 `data:` 前缀的行）。
        // 下面的 SSE 解析器已经能容忍「没有 data 行」的情况吗？
        // **不能** —— 所以真正关闭流式需要 provider 走另一条解析分支。
        // 本轮先把字段与写入点打通（让开关有实际效果：不再请求 stream），
        // 响应体解析的兼容分支留给下一步（见记忆里的未完成项）。
        put("stream", request.stream)
        if (request.stream) {
            // 要求上游在最后一片带上 usage（OpenAI 的 stream_options.include_usage）。
            // 不认这个参数的兼容实现会忽略它 —— 那时就没有 Usage 事件，
            // 报表按「没有数据」处理（而不是记一条 0 token）。
            put("stream_options", buildJsonObject { put("include_usage", true) })
        }
        put("temperature", request.temperature)
        request.maxTokens?.let { put("max_tokens", it) }

        // ── 思考强度 ────────────────────────────────────────────────
        //
        // ## 为什么用 `reasoning_effort`
        //
        // 这是 OpenAI 兼容层里**最常见**的字段名（o 系列、以及多数兼容网关
        // 都接受）。各家真正的参数名并不统一（Anthropic 是 `thinking`、
        // 部分国产模型是 `enable_thinking` / `thinking_budget`），
        // 但那几个都不是 OpenAI 兼容协议的一部分，写进来会让
        // 「本来是兼容的网关」直接 400。
        //
        // ## 为什么关闭时干脆不写这个字段
        //
        // 不写 = 用服务端默认。写 `"none"` 反而可能被不认识该值的服务端
        // 判为非法枚举。**不认识该字段**的服务端会直接忽略它（JSON 宽松解析），
        // 所以「支持就生效、不支持就忽略」这个目标是靠「只在开启时写」实现的。
        when (request.thinkingEffort) {
            ThinkingEffort.None -> Unit
            ThinkingEffort.Low -> put("reasoning_effort", "low")
            ThinkingEffort.Medium -> put("reasoning_effort", "medium")
            ThinkingEffort.High -> put("reasoning_effort", "high")
        }

        putJsonArray("messages") {
            request.messages.forEach { msg -> add(messageToJson(msg)) }
        }

        if (request.tools.isNotEmpty()) {
            putJsonArray("tools") {
                request.tools.forEach { tool ->
                    add(
                        buildJsonObject {
                            put("type", "function")
                            putJsonObject("function") {
                                put("name", tool.name)
                                put("description", tool.description)
                                put("parameters", parseParametersSchema(tool))
                            }
                        },
                    )
                }
            }
        }
    }

    /**
     * 把 `parametersJson` 变成可嵌入的 JSON 元素。
     *
     * ## 为什么要容错，而不是直接 `parseToJsonElement`
     *
     * `parametersJson` 来自各工具手写的字符串。只要**任何一个**工具写错
     * （少个逗号、多了个注释、空的 `""`），`parseToJsonElement` 就抛异常，
     * 而这次抛是发生在**拼请求体时**——整个请求直接失败，用户看到的是
     * 「发不出去」，完全不知道是某个工具的 schema 有问题。
     *
     * 一个工具的参数写错，正确的后果应该是「那个工具用不了」，
     * 而不是「所有对话都发不出去」。所以：解析失败 → 退回
     * `{"type":"object","properties":{}}`（合法的空 schema）。
     * 模型仍然能看到这个工具的存在，只是不知道参数 —— 调用时会报参数错误，
     * 由 `ToolExecutor` 转成可读结果回传，链路仍然是通的。
     */
    private fun parseParametersSchema(tool: dev.praxis.core.ai.ToolDescriptor) =
        runCatching {
            val raw = tool.parametersJson.trim()
            if (raw.isEmpty()) {
                json.parseToJsonElement(EMPTY_OBJECT_SCHEMA)
            } else {
                json.parseToJsonElement(raw)
            }
        }.getOrElse {
            json.parseToJsonElement(EMPTY_OBJECT_SCHEMA)
        }

    private fun messageToJson(msg: ChatMessage) = buildJsonObject {
        put("role", msg.role.wireName())

        // ── content 的三种情形 ─────────────────────────────────
        //
        // | role | 有 toolResult | content 写什么 |
        // |---|---|---|
        // | tool | 是 | **toolResult.content**（见下） |
        // | 其它 | — | text（非空才写） |
        //
        // ⚠️ 2026-10-22 修的真缺陷：旧实现只写 `msg.text`，而 tool 消息是通过
        // `toolResult` 字段携带内容的（见 ChatViewModel 的构造），`text` 恒为空。
        // 于是发给上游的 tool 消息长这样：
        //
        // ```json
        // {"role":"tool","tool_call_id":"call_a"}     ← 没有 content！
        // ```
        //
        // OpenAI 对 tool 消息的 `content` 是**必填**。少了它的后果分两种：
        //  - 严格的服务端 → 直接 400 `content is required`；
        //  - 宽松的服务端 → 当成空结果，于是模型永远「看不到工具返回了什么」，
        //    表现为「它一直重复调用同一个工具，像没执行过一样」。
        //
        // 第二种更糟：不报错，所以用户只会觉得「AI 很笨」，而根因在序列化层。
        val content: String = if (msg.role == ChatRole.Tool) {
            msg.toolResult?.content.orEmpty()
        } else {
            msg.text
        }
        // ## 带图片时 `content` 必须变成**数组**（2026-10-24，多模态）
        //
        // OpenAI 兼容协议的两种形态：
        //
        // ```json
        // 纯文本： "content": "这是什么"
        // 带图片： "content": [
        //            {"type":"text","text":"这是什么"},
        //            {"type":"image_url","image_url":{"url":"data:image/png;base64,…"}}
        //          ]
        // ```
        //
        // **不能**把 base64 拼进字符串（`"content": "这是什么 ![img](data:…)"`）：
        // 模型不会把它当图片读，只会当成一长串乱码字符 —— 既浪费 token，
        // 也让模型对「图里有什么」完全无感。这是多模态接入最容易踩的坑。
        //
        // 图片只对 user 消息有意义，其它角色若误带图（工具结果里夹了图），
        // 忽略即可 —— 上游对 `role=tool` 的数组 content 支持极不一致。
        val images = if (msg.role == ChatRole.User) msg.images else emptyList()
        if (images.isNotEmpty()) {
            putJsonArray("content") {
                // 文本部分先放。空文本不占位：只发图片时不该出现空 text 元素
                // （部分网关会对空 text 元素报 400）。
                if (content.isNotEmpty()) {
                    add(
                        buildJsonObject {
                            put("type", "text")
                            put("text", content)
                        },
                    )
                }
                images.forEach { image ->
                    add(
                        buildJsonObject {
                            put("type", "image_url")
                            putJsonObject("image_url") {
                                put("url", image.toDataUrl())
                            }
                        },
                    )
                }
            }
        } else if (content.isNotEmpty() || msg.role == ChatRole.Tool) {
            // tool 消息即使内容为空也必须写 `content: ""` —— 缺字段与空串在上游
            // 是两种校验结果（缺 → 报错，空 → 合法的空结果）。
            put("content", content)
        }

        if (msg.toolCalls.isNotEmpty()) {
            putJsonArray("tool_calls") {
                msg.toolCalls.forEach { call ->
                    add(
                        buildJsonObject {
                            put("id", call.id)
                            put("type", "function")
                            putJsonObject("function") {
                                put("name", call.name)
                                // ## 空 arguments 必须补成 `{}`
                                //
                                // 无参工具（如 `linux_status`）在流式里收到的
                                // `arguments` 是空串（见 OpenAiStreamAssembler 的
                                // 增量拼接）。原样回传会得到：
                                // `"arguments": ""` —— 不是合法 JSON，
                                // 上游 400 报 `arguments must be a JSON object`。
                                //
                                // 这也解释了「第一次调工具成功、第二次就 400」
                                // 这类时序相关的怪问题：只有无参工具会触发。
                                val args = call.argumentsJson.trim()
                                put(
                                    "arguments",
                                    if (args.isEmpty() || args == "null") "{}" else args,
                                )
                            }
                        },
                    )
                }
            }
        }

        msg.toolResult?.let { result ->
            put("tool_call_id", result.callId)
            // 名字非空才写：OpenAI 官方规范里 tool 消息的 `name` 是可选的，
            // 但不少兼容网关会校验它并与 tool_calls[].function.name 比对，
            // 缺了报 `tool message must have a name`。
            // 空串表示「不知道名字」（历史消息/单测），此时不写字段。
            if (result.name.isNotEmpty()) put("name", result.name)
        }
    }

    private fun ChatRole.wireName(): String = when (this) {
        ChatRole.System -> "system"
        ChatRole.User -> "user"
        ChatRole.Assistant -> "assistant"
        ChatRole.Tool -> "tool"
    }

    companion object {
        // CHAT_COMPLETIONS_PATH 已移到 core:ai 的 ChatEndpoint（那里可纯 JVM 单测），
        // 这里不再保留第二份 —— 两份常量迟早会改漏一处。
        private val JSON_MEDIA_TYPE: MediaType = "application/json; charset=utf-8".toMediaType()

        /**
         * 解析**非流式**响应体（`stream = false` 时服务端返回的整段 JSON）。
         *
         * ## 为什么要单独一个函数
         *
         * 非流式与流式的 JSON 形状不同（`message` vs `delta`），且
         * `arguments` 在非流式里是**完整 JSON 字符串**、不是分片。
         * 若复用流式的累加桶，会把完整串当成「第一片」再追加后续片 ——
         * 而后续片根本不存在，所以结果碰巧对；但它同时把「分片语义」
         * 带进来，将来有人加 `content` 分片就会出错。分开更安全。
         *
         * ## 为什么返回 List 而不是直接 emit
         *
         * 保持纯函数：只依赖入参与 [Json]，可在 JVM 单测里直接验证
         * 三种情况（纯文本 / 带工具调用 / 空 choices），不必起 HTTP。
         *
         * ## 解析失败时抛异常而不是返回空
         *
         * 返回空列表会让上层表现为「模型没说话」，用户反复重试都同样结果，
         * 且没有任何线索。抛 [AiException] 才能让 UI 显示真实原因。
         */
        internal fun emitNonStreaming(raw: String, json: Json): List<AiStreamEvent> {
            val root = runCatching { json.parseToJsonElement(raw).jsonObject }.getOrNull()
                ?: throw AiException(
                    AiError(
                        kind = AiErrorKind.PROTOCOL,
                        message = "非流式响应不是合法 JSON: ${raw.take(200)}",
                    ),
                )
            val choice = root["choices"]?.jsonArray?.firstOrNull()?.jsonObject
                ?: throw AiException(
                    AiError(
                        kind = AiErrorKind.PROTOCOL,
                        message = "非流式响应缺少 choices: ${raw.take(200)}",
                    ),
                )
            val message = choice["message"]?.jsonObject ?: return emptyList()
            val events = mutableListOf<AiStreamEvent>()

            // 正文。可能为空串（纯工具调用那一轮），此时不 emit Delta ——
            // 空 Delta 会让 UI 的流式槽经历一次「有值但为空」的闪烁。
            message["content"]?.jsonPrimitive?.contentOrNull?.takeIf { it.isNotEmpty() }?.let {
                events += AiStreamEvent.Delta(it)
            }

            // 工具调用。非流式下 arguments 已是完整串，**不做任何拼接**。
            val calls = message["tool_calls"]?.jsonArray?.mapNotNull { element ->
                val obj = element.jsonObject
                val fn = obj["function"]?.jsonObject ?: return@mapNotNull null
                val name = fn["name"]?.jsonPrimitive?.contentOrNull ?: return@mapNotNull null
                dev.praxis.core.ai.ToolCall(
                    id = obj["id"]?.jsonPrimitive?.contentOrNull.orEmpty(),
                    name = name,
                    argumentsJson = fn["arguments"]?.jsonPrimitive?.contentOrNull.orEmpty(),
                )
            }.orEmpty()
            if (calls.isNotEmpty()) {
                events += AiStreamEvent.ToolCalls(calls)
            }

            val finishReason = choice["finish_reason"]?.jsonPrimitive?.contentOrNull

            // ── 内容拦截（文档 §7.4）──
            //
            // 上游几乎总是用 **HTTP 200 + finish_reason: content_filter** 表达拦截，
            // 所以只看状态码永远不会命中这一类。
            //
            // 只在「一个字都没吐」时抛：非流式下此刻还什么都没交给上层，抛出去可以安全换家；
            // 若已经有内容，丢掉它去换家只会让用户白等一次 —— 那种情况保留 Done，由上层展示。
            if (events.isEmpty()) {
                val blocked = dev.praxis.core.gateway.UpstreamErrorClassifier
                    .classify(200, raw.take(512), finishReason) ==
                    AiErrorKind.CONTENT_BLOCKED
                if (blocked) {
                    throw AiException(
                        AiError(
                            kind = AiErrorKind.CONTENT_BLOCKED,
                            message = "上游以内容策略拦截了这次生成（finish_reason=" +
                                (finishReason ?: "null") + "）",
                        ),
                    )
                }
            }

            // 用量（如果有）：非流式下它是响应体的兄弟字段。
            dev.praxis.core.ai.OpenAiUsage.parse(root)?.let { events += it }

            // 结束事件。非流式一定补一次 Done，否则上层状态机停在 Connecting。
            events += AiStreamEvent.Done(finishReason)
            return events
        }

        /**
         * 合法的空参数 schema。
         *
         * 用在两处：工具自己没写 `parametersJson`、或写了但解析失败。
         * OpenAI 对无参函数的规范写法就是这个对象，不能省略 `parameters`
         * （缺字段会被部分网关判为「函数声明不完整」）。
         */
        private const val EMPTY_OBJECT_SCHEMA = """{"type":"object","properties":{}}"""

        /**
         * 流式必须禁用 readTimeout：模型思考几十秒很正常，
         * 设成 120s 会在长推理上误杀。用 callTimeout 兜底防永久挂死。
         */
        fun defaultClient(): OkHttpClient = OkHttpClient.Builder()
            .connectTimeout(15, TimeUnit.SECONDS)
            .readTimeout(0, TimeUnit.MILLISECONDS)
            .writeTimeout(60, TimeUnit.SECONDS)
            .callTimeout(10, TimeUnit.MINUTES)
            .retryOnConnectionFailure(true)
            .build()
    }
}

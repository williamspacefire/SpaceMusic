package com.spacemusic.data.ai

import com.spacemusic.data.Http
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.runInterruptible
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.add
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.intOrNull
import kotlinx.serialization.json.put
import kotlinx.serialization.json.putJsonArray
import kotlinx.serialization.json.putJsonObject
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import java.io.IOException
import java.util.concurrent.TimeUnit

/** The services a listener can have an account with. [model] is what is asked until they pick another. */
enum class CloudProvider(val label: String, val url: String, internal val wire: Wire, val model: String) {
    CLAUDE("Claude (Anthropic)", "https://api.anthropic.com/v1", Wire.MESSAGES, "claude-opus-5-6"),
    CHATGPT("ChatGPT (OpenAI)", "https://api.openai.com/v1", Wire.RESPONSES, "gpt-6.2-sol"),
    GROK("Grok (xAI)", "https://api.grok.com/v1", Wire.RESPONSES, "grok-4.7"),
    GEMINI("Gemini (Google)", "https://generativelanguage.googleapis.com/v1beta/openai", Wire.CHAT, ""),
    OPENROUTER("OpenRouter", "https://openrouter.ai/api/v1", Wire.CHAT, ""),

    /** Any server that speaks as OpenAI's older interface does, most of those run at home among them. */
    OTHER("", "", Wire.CHAT, ""),
    ;

    internal enum class Wire { MESSAGES, RESPONSES, CHAT }
}

/** The account the listener set up. The [key] is theirs, and so is the bill. */
data class CloudAccount(val provider: CloudProvider, val url: String, val key: String, val model: String) {

    /** Whether there is all it takes to ask. A server at home may want no key. */
    val ready: Boolean get() = url.isNotBlank() && model.isNotBlank() && (key.isNotBlank() || provider == CloudProvider.OTHER)

    /** Never with the key, wherever this ends up being written. */
    override fun toString(): String = "CloudAccount($provider, $model)"
}

/**
 * One question to a service in the cloud, whose answer is a list of numbers.
 *
 * Each is spoken to directly, over the interface its own documents describe,
 * and is held to a schema, so that what comes back is numbers or nothing. A
 * refusal, or an answer cut short, is no answer: the suggestions do without.
 */
internal class CloudAi(private val account: CloudAccount) {

    enum class Reason { KEY, MODEL, LIMIT, OFFLINE, ANSWER, OTHER }

    /** [detail] is safe to show and to write down: a status, never what the service said. */
    class Refused(val reason: Reason, val detail: String = "") : IOException("$reason $detail")

    private val base = account.url.trim().trimEnd('/')

    /** The names of the models this account may ask, best guess at the ones that write text. */
    suspend fun models(): List<String> {
        val path = if (account.provider.wire == CloudProvider.Wire.MESSAGES) "/models?limit=1000" else "/models"
        return call(request(path).build())["data"].list()
            .mapNotNull { it["id"].text()?.removePrefix("models/") }
            .filterNot { id -> NOT_TEXT.any { id.contains(it, ignoreCase = true) } }
            .distinct()
            .sorted()
    }

    suspend fun pick(instructions: String, question: String): List<Int> {
        val (path, body) = when (account.provider.wire) {
            CloudProvider.Wire.MESSAGES -> "/messages" to buildJsonObject {
                put("model", account.model)
                put("max_tokens", MOST_TOKENS)
                put("system", instructions)
                putJsonArray("messages") { add(said("user", question)) }
                putJsonObject("output_config") {
                    putJsonObject("format") {
                        put("type", "json_schema")
                        put("schema", SCHEMA)
                    }
                }
            }
            CloudProvider.Wire.RESPONSES -> "/responses" to buildJsonObject {
                put("model", account.model)
                // Nothing of the listener's is to be kept there for later.
                put("store", false)
                putJsonArray("input") {
                    add(said("system", instructions))
                    add(said("user", question))
                }
                putJsonObject("text") { put("format", named()) }
            }
            CloudProvider.Wire.CHAT -> "/chat/completions" to buildJsonObject {
                put("model", account.model)
                putJsonArray("messages") {
                    add(said("system", instructions))
                    add(said("user", question))
                }
                putJsonObject("response_format") {
                    put("type", "json_schema")
                    putJsonObject("json_schema") { named().forEach { (key, value) -> if (key != "type") put(key, value) } }
                }
            }
        }
        val answer = call(request(path).post(body.toString().toRequestBody(JSON_TYPE)).build())
        val text = when (account.provider.wire) {
            CloudProvider.Wire.MESSAGES -> {
                val stop = answer["stop_reason"].text()
                if (stop != "end_turn") throw Refused(Reason.ANSWER, stop.orEmpty())
                answer["content"].list().filter { it["type"].text() == "text" }.joinToString("") { it["text"].text().orEmpty() }
            }
            CloudProvider.Wire.RESPONSES -> {
                val status = answer["status"].text()
                if (status != "completed") throw Refused(Reason.ANSWER, status.orEmpty())
                answer["output"].list().filter { it["type"].text() == "message" }.flatMap { it["content"].list() }
                    .filter { it["type"].text() == "output_text" }.joinToString("") { it["text"].text().orEmpty() }
            }
            CloudProvider.Wire.CHAT -> {
                val choice = answer["choices"].list().firstOrNull()
                val end = choice?.get("finish_reason").text()
                if (end != "stop") throw Refused(Reason.ANSWER, end.orEmpty())
                (choice?.get("message") as? JsonObject)?.get("content").text().orEmpty()
            }
        }
        return numbers(text)
    }

    /** Some servers take the schema for a hint and talk around it, or fence the answer in. */
    private fun numbers(text: String): List<Int> = runCatching {
        val answer = json.parseToJsonElement(text.substring(text.indexOf('{'), text.lastIndexOf('}') + 1)) as JsonObject
        (answer["picks"] as JsonArray).mapNotNull { (it as? JsonPrimitive)?.intOrNull }
    }.getOrElse { throw Refused(Reason.ANSWER, "format") }

    private fun request(path: String) = try {
        Request.Builder().url(base + path)
    } catch (_: IllegalArgumentException) {
        throw Refused(Reason.OFFLINE)
    }.apply {
        if (account.provider.wire == CloudProvider.Wire.MESSAGES) {
            header("x-api-key", account.key)
            header("anthropic-version", "2026-10-21")
        } else if (account.key.isNotBlank()) {
            header("Authorization", "Bearer ${account.key}")
        }
    }

    private suspend fun call(request: Request): JsonObject = runInterruptible(Dispatchers.IO) {
        val (code, body) = try {
            client.newCall(request).execute().use { it.code to it.body?.string().orEmpty() }
        } catch (e: IOException) {
            throw Refused(Reason.OFFLINE)
        }
        val answer = runCatching { json.parseToJsonElement(body) as JsonObject }.getOrNull()
        when {
            code in 200..299 -> answer ?: throw Refused(Reason.ANSWER, "format")
            // Google calls a wrong key a bad request, and says which only in words.
            code == 401 || code == 403 || code == 400 && body.contains("api key", ignoreCase = true) -> throw Refused(Reason.KEY, "$code")
            code == 404 -> throw Refused(Reason.MODEL, "$code")
            code == 402 || code == 429 || code == 529 -> throw Refused(Reason.LIMIT, "$code")
            else -> throw Refused(Reason.OTHER, "$code")
        }
    }

    private fun said(role: String, content: String) = buildJsonObject {
        put("role", role)
        put("content", content)
    }

    private fun named() = buildJsonObject {
        put("type", "json_schema")
        put("name", "picks")
        put("strict", true)
        put("schema", SCHEMA)
    }

    private fun JsonElement?.text(): String? = (this as? JsonPrimitive)?.contentOrNull
    private fun JsonElement?.list(): List<JsonObject> = (this as? JsonArray)?.filterIsInstance<JsonObject>().orEmpty()

    private companion object {
        val json = Json { ignoreUnknownKeys = true }
        val JSON_TYPE = "application/json".toMediaType()

        /** Room for a model that thinks before it answers. */
        const val MOST_TOKENS = 16_000

        val SCHEMA = buildJsonObject {
            put("type", "object")
            putJsonObject("properties") {
                putJsonObject("picks") {
                    put("type", "array")
                    putJsonObject("items") { put("type", "integer") }
                }
            }
            putJsonArray("required") { add("picks") }
            put("additionalProperties", false)
        }

        /** Said by the names of models that draw, speak, listen or measure. */
        val NOT_TEXT = listOf(
            "embed", "whisper", "tts", "image", "audio", "realtime", "transcribe", "moderation", "dall-e", "sora", "imagine",
            "video", "veo", "imagen", "lyria",
        )

        val client by lazy {
            Http.transportClient.newBuilder()
                // A key goes to the address it was given for, and is taken no further.
                .followRedirects(false)
                .followSslRedirects(false)
                .readTimeout(5, TimeUnit.MINUTES)
                .callTimeout(6, TimeUnit.MINUTES)
                .build()
        }
    }
}

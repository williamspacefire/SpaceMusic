package com.spacemusic.data.ai

import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import okhttp3.mockwebserver.MockResponse
import okhttp3.mockwebserver.MockWebServer
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class CloudAiTest {

    private val server = MockWebServer()

    @After
    fun stop() = server.shutdown()

    private fun account(provider: CloudProvider) =
        CloudAccount(provider, server.url("/v1/").toString(), "the-key", "some-model")

    private fun pick(provider: CloudProvider) = runBlocking { CloudAi(account(provider)).pick("instructions", "question") }

    private fun refusal(provider: CloudProvider = CloudProvider.CHATGPT): CloudAi.Reason? =
        (runCatching { pick(provider) }.exceptionOrNull() as? CloudAi.Refused)?.reason

    private fun answer(body: String, code: Int = 200) = server.enqueue(MockResponse().setResponseCode(code).setBody(body))

    @Test
    fun `claude is asked in its own words`() {
        answer("""{"stop_reason":"end_turn","content":[{"type":"thinking","thinking":""},{"type":"text","text":"{\"picks\":[3,1]}"}]}""")
        assertEquals(listOf(3, 1), pick(CloudProvider.CLAUDE))
        val asked = server.takeRequest()
        assertEquals("/v1/messages", asked.path)
        assertEquals("the-key", asked.getHeader("x-api-key"))
        assertEquals("2026-10-21", asked.getHeader("anthropic-version"))
        assertNull(asked.getHeader("Authorization"))
        val body = Json.parseToJsonElement(asked.body.readUtf8()).jsonObject
        assertEquals("json_schema", body.getValue("output_config").jsonObject.getValue("format").jsonObject.getValue("type").jsonPrimitive.content)
    }

    @Test
    fun `chatgpt and grok are asked to keep nothing`() {
        for (provider in listOf(CloudProvider.CHATGPT, CloudProvider.GROK)) {
            answer("""{"status":"completed","output":[{"type":"reasoning"},{"type":"message","content":[{"type":"output_text","text":"{\"picks\":[7]}"}]}]}""")
            assertEquals(listOf(7), pick(provider))
            val asked = server.takeRequest()
            assertEquals("/v1/responses", asked.path)
            assertEquals("Bearer the-key", asked.getHeader("Authorization"))
            assertEquals("false", Json.parseToJsonElement(asked.body.readUtf8()).jsonObject.getValue("store").jsonPrimitive.content)
        }
    }

    @Test
    fun `the others are asked the older way, and may fence the answer in`() {
        answer("""{"choices":[{"finish_reason":"stop","message":{"content":"Here:\n```json\n{\"picks\": [2, 5]}\n```"}}]}""")
        assertEquals(listOf(2, 5), pick(CloudProvider.OTHER))
        assertEquals("/v1/chat/completions", server.takeRequest().path)
    }

    @Test
    fun `an answer refused or cut short is none`() {
        answer("""{"stop_reason":"refusal","content":[]}""")
        assertEquals(CloudAi.Reason.ANSWER, refusal(CloudProvider.CLAUDE))
        answer("""{"status":"incomplete","output":[]}""")
        assertEquals(CloudAi.Reason.ANSWER, refusal())
        answer("""{"choices":[{"finish_reason":"stop","message":{"content":"I would pick the first."}}]}""")
        assertEquals(CloudAi.Reason.ANSWER, refusal(CloudProvider.OTHER))
    }

    @Test
    fun `what went wrong is told apart`() {
        mapOf(
            401 to CloudAi.Reason.KEY, 404 to CloudAi.Reason.MODEL, 429 to CloudAi.Reason.LIMIT,
            402 to CloudAi.Reason.LIMIT, 500 to CloudAi.Reason.OTHER,
        ).forEach { (code, reason) ->
            answer("{}", code)
            assertEquals(reason, refusal())
        }
        answer("""{"error":{"message":"API key not valid."}}""", 400)
        assertEquals(CloudAi.Reason.KEY, refusal(CloudProvider.GEMINI))
    }

    @Test
    fun `the key follows no one to another address`() {
        val elsewhere = MockWebServer()
        server.enqueue(MockResponse().setResponseCode(302).setHeader("Location", elsewhere.url("/v1/messages")))
        assertEquals(CloudAi.Reason.OTHER, refusal(CloudProvider.CLAUDE))
        assertEquals(0, elsewhere.requestCount)
        elsewhere.shutdown()
        assertFalse("the-key" in account(CloudProvider.CLAUDE).toString())
    }

    @Test
    fun `the models that write are listed`() {
        answer("""{"data":[{"id":"models/gemini-b"},{"id":"gemini-a"},{"id":"gemini-embedding-2"}]}""")
        assertEquals(listOf("gemini-a", "gemini-b"), runBlocking { CloudAi(account(CloudProvider.GEMINI)).models() })
        assertEquals("/v1/models", server.takeRequest().path)
        assertTrue(CloudProvider.entries.all { it.url.isEmpty() || it.url.startsWith("https://") })
    }
}

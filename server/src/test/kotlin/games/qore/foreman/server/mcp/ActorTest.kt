package games.qore.foreman.server.mcp

import com.google.gson.JsonObject
import com.google.gson.JsonParser
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Assertions.assertThrows
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import java.net.URI
import java.net.http.HttpClient
import java.net.http.HttpRequest
import java.net.http.HttpResponse
import java.util.UUID
import java.util.logging.Logger

/** Agents sharing a token or a connection: the `actor` argument, sessions' names, the change ids a call returns. */
class ActorTest {
    private fun args(json: String) = JsonParser.parseString(json).asJsonObject

    @Test
    fun actorNames() {
        assertEquals("roof-builder", Call.actor(args("""{"actor": "  roof-builder "}""")))
        assertNull(Call.actor(args("""{"actor": " "}""")))
        assertNull(Call.actor(args("""{}""")))
        assertThrows(ToolError::class.java) { Call.actor(args("""{"actor": "console/roof"}""")) }
        assertThrows(ToolError::class.java) { Call.actor(args("""{"actor": "${"x".repeat(41)}"}""")) }
        assertEquals("roof", Call("roof", "client#ab12").history)
        assertEquals("client#ab12", Call(session = "client#ab12").history)
        assertEquals("claude-code#abcd", Call.sessionName("claude-code", "abcdefgh"))
        assertEquals("mcp#abcd", Call.sessionName(null, "abcdefgh"))
        assertEquals("my-client#abcd", Call.sessionName("my/client", "abcdefgh"))
    }

    /**
     * A dispatcher with `edit` (changes the world, recording [ids]), `look` (doesn't), `own` (has an `actor` argument of
     * its own) and `read` (doesn't change the world, declares the agent's actor).
     */
    private fun dispatcher(seen: MutableList<Call?>, ids: List<Long>, answer: String = "Done") = McpDispatcher(Logger.getLogger("test"), { "" }, ToolRegistry().apply {
        add(Tool("edit", "", schema { string("label", "") }, modifies = true) {
            seen += Caller.call()
            Caller.call()?.recorded?.addAll(ids)
            ToolResult.text(answer)
        })
        add(Tool("look", "", schema { string("at", "") }) { seen += Caller.call(); ToolResult.text("Seen") })
        add(Tool("own", "", schema { string("actor", "mine") }, modifies = true) { seen += Caller.call(); ToolResult.text("ok") })
        add(Tool("read", "", schema { prop("actor", Call.SCHEMA.deepCopy(), "yours", required = false) }, actor = true) { seen += Caller.call(); ToolResult.text("read") })
    }, { emptyList() }) { _, _, _, _, _, _ -> }

    private fun call(tool: String, arguments: String) =
        args("""{"jsonrpc": "2.0", "id": 1, "method": "tools/call", "params": {"name": "$tool", "arguments": $arguments}}""")

    private fun text(response: JsonObject?) = response!!.getAsJsonObject("result").getAsJsonArray("content")[0].asJsonObject.get("text").asString

    @Test
    fun toolsThatChangeTheWorldTakeAnActor() {
        val list = dispatcher(mutableListOf(), emptyList()).dispatch(args("""{"jsonrpc": "2.0", "id": 1, "method": "tools/list"}"""), null, "http")!!
        val schemas = list.getAsJsonObject("result").getAsJsonArray("tools").associate { t ->
            t.asJsonObject.get("name").asString to t.asJsonObject.getAsJsonObject("inputSchema").getAsJsonObject("properties")
        }
        assertTrue(schemas["edit"]!!.has("actor"))
        assertFalse(schemas["look"]!!.has("actor"))
        assertEquals("mine", schemas["own"]!!.getAsJsonObject("actor").get("description").asString)
    }

    @Test
    fun aCallTellsTheChangesItRecorded() {
        val seen = mutableListOf<Call?>()
        val text = text(dispatcher(seen, listOf(41L)).dispatch(call("edit", """{"label": "roof", "actor": "roofer"}"""), null, "http", "client#ab12"))
        assertEquals("roofer", seen.single()?.actor)
        assertEquals("client#ab12", seen.single()?.session)
        assertTrue(text.startsWith("Done\n"))
        assertTrue("#41" in text && "undo {changes: [41]}" in text, text)

        val two = text(dispatcher(seen, listOf(41L, 42L)).dispatch(call("edit", """{"label": "roof"}"""), null, "http"))
        assertTrue("#41, #42" in two && "[41, 42]" in two, two)

        // An answer asked as JSON stays JSON; the mod's own pages get nothing added.
        val json = text(dispatcher(seen, listOf(7L), """{"message": "ok"}""").dispatch(call("edit", "{}"), null, "http"))
        assertEquals(7, args(json).getAsJsonArray("undo_changes")[0].asInt)
        assertEquals("Done", text(dispatcher(seen, listOf(7L)).dispatch(call("edit", "{}"), null, "mod")))
        assertEquals("Seen", text(dispatcher(seen, emptyList()).dispatch(call("look", "{}"), null, "http")))
    }

    @Test
    fun aBadActorIsAnError() {
        val response = dispatcher(mutableListOf(), emptyList()).dispatch(call("edit", """{"actor": "a/b"}"""), null, "http")!!
        assertTrue(response.getAsJsonObject("result").get("isError").asBoolean)
        assertTrue("actor" in text(response))
    }

    @Test
    fun theActorIsReadOnlyWhereItNamesTheAgent() {
        val seen = mutableListOf<Call?>()
        val d = dispatcher(seen, emptyList())
        // A tool's own `actor` argument is its own: neither checked nor taken for the agent's name.
        assertEquals("ok", text(d.dispatch(call("own", """{"actor": "a/b"}"""), null, "http")))
        assertNull(seen.last()?.actor)
        assertEquals("Seen", text(d.dispatch(call("look", """{"actor": "roofer"}"""), null, "http")))
        assertNull(seen.last()?.actor)
        assertEquals("read", text(d.dispatch(call("read", """{"actor": "roofer"}"""), null, "http")))
        assertEquals("roofer", seen.last()?.actor)
    }

    @Test
    fun sessionsOfTheServerTokenAreNamed() {
        val seen = mutableListOf<Call?>()
        val player = Caller(UUID.randomUUID(), "Alex")
        val ended = mutableListOf<String>()
        val server = McpServer(Logger.getLogger("test"), "127.0.0.1", 0, false, "secret", { if (it == "alex") player else null }, { null }, dispatcher(seen, emptyList()), ended::add).apply { start() }
        val http = HttpClient.newBuilder().version(HttpClient.Version.HTTP_1_1).build()
        fun post(token: String, body: String, session: String? = null) = http.send(
            HttpRequest.newBuilder(URI.create(server.url)).header("Authorization", "Bearer $token").header("Content-Type", "application/json")
                .apply { session?.let { header("Mcp-Session-Id", it) } }.POST(HttpRequest.BodyPublishers.ofString(body)).build(),
            HttpResponse.BodyHandlers.ofString(),
        )
        val init = """{"jsonrpc": "2.0", "id": 1, "method": "initialize", "params": {"protocolVersion": "2025-06-18", "clientInfo": {"name": "agent-host"}}}"""
        val look = """{"jsonrpc": "2.0", "id": 2, "method": "tools/call", "params": {"name": "look", "arguments": {}}}"""
        try {
            val id = post("secret", init).headers().firstValue("Mcp-Session-Id").get()
            post("secret", look, id)
            assertEquals("agent-host#${id.take(4)}", seen.last()?.session)
            // A player's sessions keep the player's history.
            val theirs = post("alex", init).headers().firstValue("Mcp-Session-Id").get()
            post("alex", look, theirs)
            assertNull(seen.last()?.session)
            assertEquals(2, seen.size)

            // A session of the server's token that ends says so (its undo history can go); a player's has none.
            fun delete(token: String, session: String) = http.send(
                HttpRequest.newBuilder(URI.create(server.url)).header("Authorization", "Bearer $token").header("Mcp-Session-Id", session).DELETE().build(),
                HttpResponse.BodyHandlers.discarding(),
            )
            delete("alex", theirs)
            delete("secret", id)
            assertEquals(listOf("agent-host#${id.take(4)}"), ended)
        } finally {
            server.stop()
        }
    }
}

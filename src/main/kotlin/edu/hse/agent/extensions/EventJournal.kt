package edu.hse.agent.extensions

import edu.hse.agent.models.RunState
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import java.nio.ByteBuffer
import java.nio.channels.FileChannel
import java.nio.file.Files
import java.nio.file.Path
import java.nio.file.StandardOpenOption.APPEND
import java.nio.file.StandardOpenOption.CREATE
import java.nio.file.StandardOpenOption.WRITE
import java.time.Instant
import java.util.UUID

class EventJournal(
    private val directory: Path,
    private val secrets: List<String> = emptyList(),
    private val output: (String) -> Unit = {},
) {
    fun record(
        state: RunState,
        type: String,
        data: JsonObject,
    ) {
        val safeData = redact(data) as JsonObject
        val event =
            buildJsonObject {
                put("id", UUID.randomUUID().toString())
                put("time", Instant.now().toString())
                put("session_id", state.sessionId)
                put("run_id", state.runId)
                put("type", type)
                put("data", safeData)
            }
        Files.createDirectories(directory)
        val bytes = ByteBuffer.wrap((compactJson.encodeToString(event) + "\n").toByteArray(Charsets.UTF_8))
        synchronized(appendLock) {
            FileChannel.open(directory.resolve("events.jsonl"), CREATE, WRITE, APPEND).use { channel ->
                channel.lock().use {
                    while (bytes.hasRemaining()) channel.write(bytes)
                }
            }
        }
        val label = safeData["tool"] ?: safeData["name"] ?: safeData["status"]
        output("[$type]${label?.let { " ${it.toString().trim('"')}" }.orEmpty()}")
    }

    private fun redact(value: JsonElement): JsonElement =
        when (value) {
            is JsonObject -> {
                JsonObject(
                    value.mapValues { (key, child) ->
                        if (key.lowercase() in sensitiveKeys) JsonPrimitive("[REDACTED]") else redact(child)
                    },
                )
            }

            is JsonArray -> {
                JsonArray(value.map(::redact))
            }

            is JsonPrimitive -> {
                if (value.isString) {
                    JsonPrimitive(
                        secrets.filter { it.length >= 4 }.fold(value.content) { text, secret -> text.replace(secret, "[REDACTED]") },
                    )
                } else {
                    value
                }
            }
        }

    companion object {
        private val compactJson = Json { prettyPrint = false }
        private val appendLock = Any()
        private val sensitiveKeys = setOf("api_key", "apikey", "authorization", "password", "access_token", "secret", "token")
    }
}

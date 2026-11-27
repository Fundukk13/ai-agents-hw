package edu.hse.agent.extensions

import edu.hse.agent.serialization.json
import edu.hse.agent.serialization.string
import edu.hse.agent.tools.failure
import edu.hse.agent.tools.success
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.booleanOrNull
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.intOrNull
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.put
import java.io.BufferedReader
import java.nio.file.Path
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import java.util.concurrent.TimeoutException

class McpConnection(
    private val config: McpServerConfig,
    directory: Path,
) : AutoCloseable {
    private val process =
        ProcessBuilder(config.command)
            .directory(directory.toFile())
            .redirectError(ProcessBuilder.Redirect.DISCARD)
            .apply {
                val path = environment()["PATH"]
                environment().clear()
                path?.let { environment()["PATH"] = it }
                environment()["PYTHONIOENCODING"] = "UTF-8"
            }.start()
    private val executor = Executors.newSingleThreadExecutor { action -> Thread(action, "mcp-${config.name}").apply { isDaemon = true } }
    private val input = process.inputStream.bufferedReader(Charsets.UTF_8)
    private val output = process.outputStream.bufferedWriter(Charsets.UTF_8)
    private var requestId = 0
    private val compactJson = Json { prettyPrint = false }

    fun discover(): List<JsonObject> {
        val response =
            request(
                "initialize",
                buildJsonObject {
                    put("protocolVersion", "2025-11-25")
                    put("capabilities", buildJsonObject {})
                    put(
                        "clientInfo",
                        buildJsonObject {
                            put("name", "ai-agents")
                            put("version", "2.0.0")
                        },
                    )
                },
            )
        require(response.string("protocolVersion") in setOf("2025-11-25", "2025-06-18", "2025-03-26", "2024-11-05")) {
            "Unsupported negotiated MCP protocol version"
        }
        io {
            send(
                buildJsonObject {
                    put("jsonrpc", "2.0")
                    put("method", "notifications/initialized")
                },
            )
        }
        val tools = mutableListOf<JsonObject>()
        val cursors = mutableSetOf<String>()
        var cursor: String? = null
        do {
            val page = request("tools/list", buildJsonObject { cursor?.let { put("cursor", it) } })
            tools += page.getValue("tools").jsonArray.map { it.jsonObject }
            cursor = (page["nextCursor"] as? JsonPrimitive)?.takeIf(JsonPrimitive::isString)?.content
            require(cursor == null || (cursors.size < 32 && cursors.add(cursor))) { "MCP tools/list pagination limit or repeated cursor" }
        } while (cursor != null)
        return tools
    }

    fun call(
        name: String,
        arguments: JsonObject,
    ): String {
        val result =
            request(
                "tools/call",
                buildJsonObject {
                    put("name", name)
                    put("arguments", arguments)
                },
            )
        if (result["isError"]?.jsonPrimitive?.booleanOrNull == true) {
            val detail =
                result["content"]
                    ?.jsonArray
                    ?.firstOrNull()
                    ?.jsonObject
                    ?.get("text")
                    ?.jsonPrimitive
                    ?.content
            return failure("MCP ${config.name}/$name: ${detail ?: "tool returned isError"}")
        }
        return success("mcp_result" to result)
    }

    private fun request(
        method: String,
        params: JsonObject,
    ): JsonObject {
        val id = ++requestId
        return io {
            send(
                buildJsonObject {
                    put("jsonrpc", "2.0")
                    put("id", id)
                    put("method", method)
                    put("params", params)
                },
            )
            repeat(100) {
                val message = json.parseToJsonElement(readBoundedLine(input)).jsonObject
                require(message.string("jsonrpc") == "2.0") { "Invalid MCP JSON-RPC version" }
                if (message["method"] != null && message["id"] != null) {
                    val serverId = message.getValue("id")
                    send(
                        buildJsonObject {
                            put("jsonrpc", "2.0")
                            put("id", serverId)
                            put(
                                "error",
                                buildJsonObject {
                                    put("code", -32601)
                                    put("message", "Client method not supported")
                                },
                            )
                        },
                    )
                } else if ((message["id"] as? JsonPrimitive)?.intOrNull == id) {
                    check("error" !in message) { "MCP ${config.name} $method: ${message.getValue("error").jsonObject.string("message")}" }
                    return@io message.getValue("result").jsonObject
                }
            }
            error("Too many MCP messages without a response")
        }
    }

    private fun <T> io(operation: () -> T): T {
        val future = executor.submit<T> { operation() }
        try {
            return future.get(config.timeoutMillis, TimeUnit.MILLISECONDS)
        } catch (_: TimeoutException) {
            future.cancel(true)
            close()
            error("MCP ${config.name} timed out after ${config.timeoutMillis} ms")
        } catch (e: java.util.concurrent.ExecutionException) {
            throw e.cause as? Exception ?: e
        }
    }

    private fun send(message: JsonObject) {
        output.write(compactJson.encodeToString(message))
        output.newLine()
        output.flush()
    }

    override fun close() {
        process.destroyForcibly()
        executor.shutdownNow()
    }

    private fun readBoundedLine(reader: BufferedReader): String {
        val line = StringBuilder()
        while (line.length <= 1_048_576) {
            val next = reader.read()
            check(next != -1) { "MCP ${config.name} closed its output" }
            if (next == 10) return line.toString()
            line.append(next.toChar())
        }
        error("MCP message exceeds 1 MiB characters")
    }
}

package edu.hse.agent.web

import com.sun.net.httpserver.HttpExchange
import com.sun.net.httpserver.HttpServer
import edu.hse.agent.serialization.json
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import java.net.InetSocketAddress
import java.net.URLDecoder
import java.nio.file.Path
import java.util.UUID
import java.util.concurrent.Executors

fun main() {
    val root = Path.of(System.getenv("MY_AGENT_HOME") ?: ".").toRealPath()
    val environment: (String) -> String? = { key ->
        System.getenv(key) ?: when (key) {
            "OPENAI_BASE_URL" -> "http://127.0.0.1:11434/v1/"
            "OPENAI_API_KEY" -> "ollama".takeIf { System.getenv("OPENAI_BASE_URL") == null }
            "OPENAI_MODEL" -> "gpt-oss:20b"
            "OPENAI_REASONING_EFFORT" -> "low"
            else -> null
        }
    }
    val port = System.getenv("AGENT_WEB_PORT")?.toInt() ?: 8787
    val server = HttpServer.create(InetSocketAddress("127.0.0.1", port), 0)
    val host = "127.0.0.1:${server.address.port}"
    val origin = "http://$host"
    val token = UUID.randomUUID().toString()
    val desk = WebDesk(root, environment)
    server.executor = Executors.newFixedThreadPool(8)
    server.createContext("/") { exchange ->
        exchange.use {
            try {
                val headers = exchange.requestHeaders
                if (headers.getFirst("Host") != host || headers.getFirst("Origin")?.let { it != origin } == true) {
                    exchange.sendResponseHeaders(403, -1)
                } else if (exchange.requestMethod == "GET") {
                    val query = query(exchange.requestURI.rawQuery)
                    when (exchange.requestURI.path) {
                        "/" -> exchange.asset("index.html", "text/html")
                        "/app.js" -> exchange.asset("app.js", "text/javascript")
                        "/style.css" -> exchange.asset("style.css", "text/css")
                        "/api/bootstrap" -> exchange.reply(buildJsonObject { put("token", token) })
                        "/api/state" -> exchange.reply(desk.state(query["runId"]))
                        "/api/settings" -> exchange.reply(desk.settings())
                        "/api/report" -> exchange.reply(desk.report(query["id"].orEmpty(), query["trial"]))
                        else -> exchange.sendResponseHeaders(404, -1)
                    }
                } else if (exchange.requestMethod == "POST" && exchange.requestURI.path == "/api/action") {
                    if (headers.getFirst("Origin") != origin || headers.getFirst("X-Agent-Token") != token) {
                        exchange.sendResponseHeaders(403, -1)
                    } else {
                        val payload = exchange.requestBody.readNBytes(65_537)
                        require(payload.size <= 65_536) { "Запрос слишком большой" }
                        exchange.reply(desk.submit(json.decodeFromString<JsonObject>(payload.toString(Charsets.UTF_8))), 202)
                    }
                } else {
                    exchange.sendResponseHeaders(405, -1)
                }
            } catch (e: Exception) {
                exchange.reply(buildJsonObject { put("error", desk.clean(e.message ?: "Ошибка запроса")) }, 400)
            }
        }
    }
    server.start()
    println("Local: $origin")
}

private fun query(raw: String?): Map<String, String> =
    raw.orEmpty().split('&').filter { '=' in it }.associate {
        val parts = it.split('=', limit = 2)
        parts[0] to URLDecoder.decode(parts[1], Charsets.UTF_8)
    }

private fun HttpExchange.reply(
    value: JsonElement,
    status: Int = 200,
) = send(value.toString().toByteArray(Charsets.UTF_8), "application/json", status)

private fun HttpExchange.asset(
    file: String,
    type: String,
) {
    val bytes = requireNotNull(Thread.currentThread().contextClassLoader.getResourceAsStream("web/$file")).use { it.readAllBytes() }
    send(bytes, type, 200)
}

private fun HttpExchange.send(
    bytes: ByteArray,
    type: String,
    status: Int,
) {
    responseHeaders.set("Content-Type", "$type; charset=utf-8")
    responseHeaders.set("Cache-Control", "no-store")
    responseHeaders.set("X-Content-Type-Options", "nosniff")
    responseHeaders.set("Content-Security-Policy", "default-src 'self'; frame-ancestors 'none'; base-uri 'none'; form-action 'self'")
    sendResponseHeaders(status, bytes.size.toLong())
    responseBody.write(bytes)
}

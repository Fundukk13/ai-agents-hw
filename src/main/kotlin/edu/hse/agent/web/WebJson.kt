package edu.hse.agent.web

import edu.hse.agent.serialization.json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.contentOrNull
import java.nio.file.Files
import java.nio.file.Path

internal fun JsonObject.string(key: String): String = (get(key) as? JsonPrimitive)?.contentOrNull.orEmpty()

internal fun JsonObject.obj(key: String): JsonObject = get(key) as? JsonObject ?: JsonObject(emptyMap())

internal fun readObject(path: Path): JsonObject =
    if (Files.isRegularFile(path)) json.decodeFromString(Files.readString(path)) else JsonObject(emptyMap())

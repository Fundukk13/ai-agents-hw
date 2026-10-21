package edu.hse.agent.cli

import java.io.InputStream

class ConsoleInput(
    input: InputStream = System.`in`,
) {
    private val reader = input.bufferedReader(Charsets.UTF_8)

    fun readLine(): String? = reader.readLine()
}

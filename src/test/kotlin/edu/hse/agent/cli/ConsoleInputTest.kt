package edu.hse.agent.cli

import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Test
import java.io.ByteArrayInputStream
import java.io.FilterInputStream

class ConsoleInputTest {
    @Test
    fun `Russian task and confirmations are read unchanged`() {
        val task = "Я хочу создать новый файл на языке python, который покажет сколько сейчас времени 🕐"
        val input = ConsoleInput(ByteArrayInputStream("/plan\n$task\nда\n".toByteArray(Charsets.UTF_8)))
        assertEquals("/plan", input.readLine())
        assertEquals(task, input.readLine())
        assertEquals("да", input.readLine())
        assertNull(input.readLine())
    }

    @Test
    fun `multibyte characters can arrive one byte at a time`() {
        val task = "Время сейчас 🕐"
        val stream =
            object : FilterInputStream(ByteArrayInputStream("$task\n".toByteArray(Charsets.UTF_8))) {
                override fun read(
                    buffer: ByteArray,
                    offset: Int,
                    length: Int,
                ): Int = super.read(buffer, offset, minOf(length, 1))
            }
        val input = ConsoleInput(stream)
        assertEquals(task, input.readLine())
        assertNull(input.readLine())
    }

    @Test
    fun `EOF preserves a final line without a newline`() {
        val input = ConsoleInput(ByteArrayInputStream("Привет".toByteArray(Charsets.UTF_8)))
        assertEquals("Привет", input.readLine())
        assertNull(input.readLine())
    }
}

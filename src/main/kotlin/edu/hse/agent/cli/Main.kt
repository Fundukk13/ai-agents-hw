package edu.hse.agent.cli

import edu.hse.agent.cli.session.SessionDefaults
import edu.hse.agent.runtime.SimulatedCrash
import edu.hse.agent.texts.InteractiveTexts
import java.nio.file.Files
import java.nio.file.Path
import kotlin.system.exitProcess

fun main(args: Array<String>) {
    val renderer = ConsoleRenderer()
    val exitCode =
        try {
            require(args.isEmpty()) { InteractiveTexts["noLaunchArguments"] }
            val explicit = System.getenv("AGENT_EXTENSIONS_CONFIG")?.let(Path::of)
            val default = Path.of(System.getenv("MY_AGENT_HOME") ?: "").resolve("agent-extensions.json")
            val context = CommandContext(extensionConfig = explicit ?: default.takeIf(Files::isRegularFile))
            context.refreshMarket()
            InteractiveSession().run(SessionDefaults().create(), context)
        } catch (e: SimulatedCrash) {
            renderer.renderError(e.message, 86)
        } catch (e: Exception) {
            renderer.renderError("Error: ${e.message}", 1)
        }
    if (exitCode != 0) exitProcess(exitCode)
}

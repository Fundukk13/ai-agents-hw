package edu.hse.agent.cli

import edu.hse.agent.cli.session.SessionDefaults
import edu.hse.agent.runtime.SimulatedCrash
import edu.hse.agent.texts.InteractiveTexts
import kotlin.system.exitProcess

fun main(args: Array<String>) {
    val renderer = ConsoleRenderer()
    val exitCode =
        try {
            require(args.isEmpty()) { InteractiveTexts["noLaunchArguments"] }
            InteractiveSession().run(SessionDefaults().create(), CommandContext())
        } catch (e: SimulatedCrash) {
            renderer.renderError(e.message, 86)
        } catch (e: Exception) {
            renderer.renderError("Error: ${e.message}", 1)
        }
    if (exitCode != 0) exitProcess(exitCode)
}

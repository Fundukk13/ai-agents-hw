package edu.hse.agent.cli.session

import edu.hse.agent.cli.commands.Command
import edu.hse.agent.cli.commands.StartCommand
import java.nio.file.Path

sealed interface SessionAction {
    data class Configure(
        val options: StartCommand,
        val message: String,
    ) : SessionAction

    data class Execute(
        val command: Command,
        val directory: Path,
    ) : SessionAction

    data class Inspect(
        val command: Command,
    ) : SessionAction

    data class Display(
        val text: String,
    ) : SessionAction

    data object NewTask : SessionAction

    data object Exit : SessionAction
}

package edu.hse.agent.cli.commands

import edu.hse.agent.cli.CommandContext
import edu.hse.agent.cli.CommandResult
import java.nio.file.Path

data class RecoverCommand(
    val runId: String,
    val stateDirectory: Path,
    val choice: String,
    val reason: String,
    val crashAfter: String?,
    val requireSafeMode: Boolean = false,
) : Command {
    override fun execute(context: CommandContext): CommandResult {
        val runtime = context.createRuntime(stateDirectory, crashAfter, requireSafeMode)
        return CommandResult.State(runtime.recover(runId, choice, reason))
    }
}

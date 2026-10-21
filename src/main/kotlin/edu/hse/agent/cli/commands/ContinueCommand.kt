package edu.hse.agent.cli.commands

import edu.hse.agent.cli.CommandContext
import edu.hse.agent.cli.CommandResult
import edu.hse.agent.models.Mode
import java.nio.file.Path

data class ContinueCommand(
    val runId: String,
    val stateDirectory: Path,
    val task: String,
    val mode: Mode,
    val plan: Boolean,
    val tasksEnabled: Boolean,
    val crashAfter: String?,
) : Command {
    override fun execute(context: CommandContext): CommandResult =
        CommandResult.State(context.createRuntime(stateDirectory, crashAfter).continueRun(runId, task, mode, plan, tasksEnabled))
}

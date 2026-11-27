package edu.hse.agent.cli

import edu.hse.agent.cli.commands.Command
import edu.hse.agent.cli.commands.ResumeCommand
import edu.hse.agent.cli.commands.StartCommand
import edu.hse.agent.cli.session.SessionAction
import edu.hse.agent.cli.session.SessionCommandParser
import edu.hse.agent.cli.session.SessionRun
import edu.hse.agent.models.Phase
import edu.hse.agent.models.RunStatus
import edu.hse.agent.runtime.SimulatedCrash
import edu.hse.agent.texts.InteractiveTexts
import java.nio.file.Path

class InteractiveSession(
    private val input: () -> String? = ConsoleInput()::readLine,
    private val output: (String) -> Unit = ::println,
    private val renderer: ConsoleRenderer = ConsoleRenderer(output = output),
    private val execute: (Command, CommandContext) -> CommandResult = { command, context -> command.execute(context) },
) {
    fun run(
        start: StartCommand,
        context: CommandContext,
    ): Int {
        val parser = SessionCommandParser()
        var options = start
        var current: SessionRun? = null
        var exitCode = 0
        output(InteractiveTexts["welcome"])
        output(InteractiveTexts.format("modeStatus", "mode" to options.mode.name.lowercase()))
        output(InteractiveTexts[if (options.plan || options.tasksEnabled) "planOn" else "planOff"])
        while (true) {
            val line = readInput(current) ?: return leave(current, exitCode)
            if (line.isBlank()) continue
            try {
                if (context.extensionCommand(line, current?.directory ?: options.stateDirectory, current?.state?.sessionId)) continue
                when (val action = parser.parse(line, options, current)) {
                    is SessionAction.Configure -> {
                        options = action.options
                        output(action.message)
                    }

                    is SessionAction.Display -> {
                        output(action.text)
                    }

                    is SessionAction.Inspect -> {
                        renderer.render(execute(action.command, context))
                    }

                    is SessionAction.Execute -> {
                        val result = execute(action.command, context) as CommandResult.State
                        current = SessionRun(result.state, action.directory)
                        if (action.command is ResumeCommand) {
                            options =
                                options.copy(
                                    mode = result.state.mode,
                                    plan = result.state.planningEnabled || result.state.phase == Phase.PLAN || result.state.plan != null,
                                    tasksEnabled = result.state.tasksEnabled,
                                    workspace = Path.of(result.state.workspace),
                                    policy = Path.of(result.state.policyPath),
                                    stateDirectory = action.directory,
                                )
                        }
                        exitCode = renderer.render(result)
                    }

                    SessionAction.NewTask -> {
                        current?.takeIf { pending(it) }?.let { saved(it) }
                        current = null
                        output(InteractiveTexts["newTask"])
                    }

                    SessionAction.Exit -> {
                        return leave(current, exitCode)
                    }
                }
            } catch (e: SimulatedCrash) {
                throw e
            } catch (e: Exception) {
                output(InteractiveTexts.format("commandError", "message" to e.message.orEmpty()))
            }
        }
    }

    private fun readInput(current: SessionRun?): String? {
        val prompt =
            when (current?.state?.status) {
                RunStatus.WAITING_ACTION -> "action"
                RunStatus.WAITING_PLAN -> "plan"
                RunStatus.NEEDS_RECOVERY -> "recovery"
                RunStatus.RUNNING -> "resume"
                else -> "task"
            }
        output(InteractiveTexts[prompt])
        return input()?.trim()
    }

    private fun leave(
        current: SessionRun?,
        exitCode: Int,
    ): Int {
        if (current != null && pending(current)) {
            saved(current)
            return 0
        }
        return exitCode
    }

    private fun saved(run: SessionRun) {
        output(InteractiveTexts["saved"])
        output("/resume ${run.state.runId}")
    }

    private fun pending(run: SessionRun): Boolean =
        run.state.status in
            setOf(
                RunStatus.WAITING_ACTION,
                RunStatus.WAITING_PLAN,
                RunStatus.NEEDS_RECOVERY,
                RunStatus.RUNNING,
            )
}

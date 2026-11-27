package edu.hse.agent.cli.session

import edu.hse.agent.cli.BudgetRenderer
import edu.hse.agent.cli.commands.ActionDecisionCommand
import edu.hse.agent.cli.commands.BudgetCommand
import edu.hse.agent.cli.commands.ContinueCommand
import edu.hse.agent.cli.commands.PlanDecisionCommand
import edu.hse.agent.cli.commands.RecoverCommand
import edu.hse.agent.cli.commands.ResumeCommand
import edu.hse.agent.cli.commands.ShowCommand
import edu.hse.agent.cli.commands.StartCommand
import edu.hse.agent.cli.commands.TasksCommand
import edu.hse.agent.models.BudgetLimits
import edu.hse.agent.models.BudgetState
import edu.hse.agent.models.Mode
import edu.hse.agent.models.PolicyConfig
import edu.hse.agent.models.RunStatus
import edu.hse.agent.serialization.json
import edu.hse.agent.texts.InteractiveTexts
import edu.hse.agent.tools.ToolRegistry
import java.nio.file.Files
import java.nio.file.Path

class SessionCommandParser {
    fun parse(
        line: String,
        options: StartCommand,
        current: SessionRun?,
    ): SessionAction {
        val parts = line.trim().split(Regex("\\s+"), limit = 2)
        val name = parts.first()
        val argument = parts.getOrNull(1).orEmpty().trim()
        if (!name.startsWith("/")) return response(line, options, current)
        return when (name) {
            "/exit" -> {
                require(argument.isEmpty()) { InteractiveTexts["unknownCommand"] }
                SessionAction.Exit
            }

            "/new" -> {
                SessionAction.NewTask
            }

            "/help" -> {
                SessionAction.Display(InteractiveTexts["help"])
            }

            "/mode" -> {
                mode(argument, options)
            }

            "/plan" -> {
                plan(argument, options)
            }

            "/tasks" -> {
                tasks(argument, options, current)
            }

            "/budget" -> {
                budget(argument, options, current)
            }

            "/workspace", "/policy", "/state-dir" -> {
                path(name, argument, options)
            }

            "/debug" -> {
                val tool = argument.removePrefix("crash-after ")
                if (argument == "off") {
                    SessionAction.Configure(options.copy(crashAfter = null), InteractiveTexts["debugOff"])
                } else {
                    require(argument.startsWith("crash-after ")) { InteractiveTexts["invalidDebug"] }
                    ToolRegistry.find(tool)
                    SessionAction.Configure(options.copy(crashAfter = tool), InteractiveTexts.format("debugOn", "tool" to tool))
                }
            }

            "/status" -> {
                SessionAction.Display(status(options, current))
            }

            "/show" -> {
                reference(argument, options, current).let { SessionAction.Inspect(ShowCommand(it.first, it.second)) }
            }

            "/resume" -> {
                reference(argument, options, current).let {
                    SessionAction.Execute(
                        ResumeCommand(it.first, it.second, options.crashAfter, requireSafeMode = options.mode == Mode.SAFE),
                        it.second,
                    )
                }
            }

            "/approve", "/reject", "/approve-plan", "/reject-plan" -> {
                decision(name, argument, options, current)
            }

            "/recover" -> {
                recover(argument, options, current)
            }

            else -> {
                error(InteractiveTexts["unknownCommand"])
            }
        }
    }

    private fun mode(
        argument: String,
        options: StartCommand,
    ): SessionAction {
        if (argument.isEmpty()) return SessionAction.Display(InteractiveTexts.format("modeStatus", "mode" to options.mode.name.lowercase()))
        val mode =
            when (argument.lowercase()) {
                "safe" -> Mode.SAFE
                "auto" -> Mode.AUTO
                else -> error(InteractiveTexts["invalidMode"])
            }
        return SessionAction.Configure(options.copy(mode = mode), InteractiveTexts.format("modeChanged", "mode" to mode.name.lowercase()))
    }

    private fun plan(
        argument: String,
        options: StartCommand,
    ): SessionAction {
        val enabled = toggle(argument, options.plan || options.tasksEnabled)
        return SessionAction.Configure(
            options.copy(plan = enabled, tasksEnabled = options.tasksEnabled && enabled),
            InteractiveTexts[if (enabled) "planOn" else "planOff"],
        )
    }

    private fun tasks(
        argument: String,
        options: StartCommand,
        current: SessionRun?,
    ): SessionAction {
        if (argument == "show" || argument.startsWith("show ")) {
            return reference(argument.removePrefix("show").trim(), options, current).let {
                SessionAction.Inspect(TasksCommand(it.first, it.second))
            }
        }
        val enabled = toggle(argument, options.tasksEnabled)
        return SessionAction.Configure(
            options.copy(tasksEnabled = enabled, plan = if (enabled) true else options.plan),
            InteractiveTexts[if (enabled) "tasksOn" else "tasksOff"],
        )
    }

    private fun budget(
        argument: String,
        options: StartCommand,
        current: SessionRun?,
    ): SessionAction {
        if (argument == "default") return SessionAction.Configure(options.copy(budgetFile = null), InteractiveTexts["budgetDefault"])
        if (argument.startsWith("load ")) {
            val file = parsePath(argument.removePrefix("load "))
            json.decodeFromString<BudgetLimits>(Files.readString(file))
            return SessionAction.Configure(
                options.copy(budgetFile = file),
                InteractiveTexts.format(
                    "budgetLoaded",
                    "path" to file.toString(),
                ),
            )
        }
        if (argument.isEmpty() && current == null) {
            val limits = options.budgetFile?.let { json.decodeFromString<BudgetLimits>(Files.readString(it)) } ?: BudgetLimits()
            return SessionAction.Display(BudgetRenderer().render(BudgetState(limits)))
        }
        require(argument.isEmpty() || argument == "show" || argument.startsWith("show ")) { InteractiveTexts["invalidBudget"] }
        val id = if (argument.startsWith("show")) argument.removePrefix("show").trim() else ""
        return reference(id, options, current).let { SessionAction.Inspect(BudgetCommand(it.first, it.second)) }
    }

    private fun path(
        name: String,
        argument: String,
        options: StartCommand,
    ): SessionAction {
        if (argument.isEmpty()) {
            val path =
                when (name) {
                    "/workspace" -> options.workspace
                    "/policy" -> options.policy
                    else -> options.stateDirectory
                }
            return SessionAction.Display(
                InteractiveTexts.format(
                    "pathStatus",
                    "setting" to name,
                    "path" to path.toAbsolutePath().normalize().toString(),
                ),
            )
        }
        val path = parsePath(argument)
        val updated =
            when (name) {
                "/workspace" -> {
                    require(Files.isDirectory(path)) { InteractiveTexts["invalidDirectory"] }
                    options.copy(workspace = path)
                }

                "/policy" -> {
                    json.decodeFromString<PolicyConfig>(Files.readString(path))
                    options.copy(policy = path)
                }

                else -> {
                    options.copy(stateDirectory = path)
                }
            }
        return SessionAction.Configure(updated, InteractiveTexts.format("pathChanged", "setting" to name, "path" to path.toString()))
    }

    private fun response(
        line: String,
        options: StartCommand,
        current: SessionRun?,
    ): SessionAction {
        val answer = line.trim().lowercase()
        return when (current?.state?.status) {
            RunStatus.WAITING_ACTION, RunStatus.WAITING_PLAN -> {
                val approved =
                    when (answer) {
                        "y", "yes", "д", "да" -> true
                        "n", "no", "н", "нет" -> false
                        else -> error(InteractiveTexts["invalidDecision"])
                    }
                decision(if (approved) "/approve" else "/reject", "", options, current)
            }

            RunStatus.NEEDS_RECOVERY -> {
                recover(answer, options, current)
            }

            RunStatus.RUNNING -> {
                when (answer) {
                    "y", "yes", "д", "да" -> {
                        SessionAction.Execute(
                            ResumeCommand(
                                current.state.runId,
                                current.directory,
                                options.crashAfter,
                                requireSafeMode = options.mode == Mode.SAFE,
                            ),
                            current.directory,
                        )
                    }

                    "n", "no", "н", "нет" -> {
                        SessionAction.Exit
                    }

                    else -> {
                        error(InteractiveTexts["invalidDecision"])
                    }
                }
            }

            RunStatus.COMPLETED, RunStatus.FAILED -> {
                requireNotNull(current)
                SessionAction.Execute(
                    ContinueCommand(
                        current.state.runId,
                        current.directory,
                        line,
                        options.mode,
                        options.plan,
                        options.tasksEnabled,
                        options.crashAfter,
                    ),
                    current.directory,
                )
            }

            RunStatus.BUDGET_EXHAUSTED -> {
                SessionAction.Display(InteractiveTexts["conversationBudgetExhausted"])
            }

            else -> {
                SessionAction.Execute(options.copy(task = line), options.stateDirectory)
            }
        }
    }

    private fun decision(
        name: String,
        reason: String,
        options: StartCommand,
        current: SessionRun?,
    ): SessionAction {
        val run = requireNotNull(current) { InteractiveTexts["noRun"] }
        val plan = run.state.status == RunStatus.WAITING_PLAN
        require(plan || run.state.status == RunStatus.WAITING_ACTION) { InteractiveTexts["notWaiting"] }
        require(!name.endsWith("-plan") || plan) { InteractiveTexts["notWaitingPlan"] }
        val approved = name == "/approve" || name == "/approve-plan"
        val explanation = reason.ifBlank { InteractiveTexts[if (approved) "approvedReason" else "rejectedReason"] }
        val command =
            if (plan) {
                PlanDecisionCommand(
                    run.state.runId,
                    run.directory,
                    approved,
                    explanation,
                    options.crashAfter,
                    requireSafeMode = options.mode == Mode.SAFE,
                )
            } else {
                ActionDecisionCommand(
                    run.state.runId,
                    run.directory,
                    approved,
                    explanation,
                    options.crashAfter,
                    requireSafeMode = options.mode == Mode.SAFE,
                )
            }
        return SessionAction.Execute(command, run.directory)
    }

    private fun recover(
        argument: String,
        options: StartCommand,
        current: SessionRun?,
    ): SessionAction {
        val parts = argument.split(Regex("\\s+"), limit = 2)
        val choice = parts.first()
        require(choice in setOf("retry", "fail", "abort")) { InteractiveTexts["invalidRecovery"] }
        val reference = reference(parts.getOrNull(1).orEmpty(), options, current)
        return SessionAction.Execute(
            RecoverCommand(
                reference.first,
                reference.second,
                choice,
                InteractiveTexts["recoveryReason"],
                options.crashAfter,
                requireSafeMode = options.mode == Mode.SAFE,
            ),
            reference.second,
        )
    }

    private fun reference(
        argument: String,
        options: StartCommand,
        current: SessionRun?,
    ): Pair<String, Path> {
        if (argument.isEmpty()) {
            val run = requireNotNull(current) { InteractiveTexts["noRun"] }
            return run.state.runId to run.directory
        }
        require(argument.none { it.isWhitespace() }) { InteractiveTexts["invalidRunId"] }
        return argument to options.stateDirectory
    }

    private fun toggle(
        argument: String,
        enabled: Boolean,
    ): Boolean =
        when (argument.lowercase()) {
            "" -> !enabled
            "on" -> true
            "off" -> false
            else -> error(InteractiveTexts["invalidToggle"])
        }

    private fun parsePath(argument: String): Path {
        val path =
            argument.trim().let {
                if (it.length >= 2 &&
                    ((it.first() == '"' && it.last() == '"') || (it.first() == '\'' && it.last() == '\''))
                ) {
                    it.substring(1, it.lastIndex)
                } else {
                    it
                }
            }
        require(path.isNotBlank()) { InteractiveTexts["emptyPath"] }
        return Path.of(path).toAbsolutePath().normalize()
    }

    private fun status(
        options: StartCommand,
        current: SessionRun?,
    ): String =
        buildString {
            appendLine(InteractiveTexts.format("modeStatus", "mode" to options.mode.name.lowercase()))
            appendLine(InteractiveTexts[if (options.plan || options.tasksEnabled) "planOn" else "planOff"])
            appendLine(InteractiveTexts[if (options.tasksEnabled) "tasksOn" else "tasksOff"])
            appendLine(
                InteractiveTexts.format(
                    "pathStatus",
                    "setting" to "/workspace",
                    "path" to
                        options.workspace
                            .toAbsolutePath()
                            .normalize()
                            .toString(),
                ),
            )
            appendLine(
                InteractiveTexts.format(
                    "pathStatus",
                    "setting" to "/policy",
                    "path" to
                        options.policy
                            .toAbsolutePath()
                            .normalize()
                            .toString(),
                ),
            )
            appendLine(
                InteractiveTexts.format(
                    "pathStatus",
                    "setting" to "/state-dir",
                    "path" to
                        options.stateDirectory
                            .toAbsolutePath()
                            .normalize()
                            .toString(),
                ),
            )
            if (current !=
                null
            ) {
                append(
                    InteractiveTexts.format(
                        "runStatus",
                        "id" to current.state.runId,
                        "status" to current.state.status.name,
                        "mode" to
                            current.state.mode.name
                                .lowercase(),
                    ),
                )
            }
        }.trimEnd()
}

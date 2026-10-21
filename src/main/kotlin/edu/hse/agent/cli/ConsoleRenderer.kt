package edu.hse.agent.cli

import edu.hse.agent.models.RunState
import edu.hse.agent.models.RunStatus

class ConsoleRenderer(
    private val output: (String) -> Unit = ::println,
    private val errorOutput: (String?) -> Unit = { System.err.println(it) },
) {
    fun render(result: CommandResult): Int =
        when (result) {
            is CommandResult.Text -> {
                output(result.text)
                0
            }

            is CommandResult.State -> {
                renderState(result.state)
            }
        }

    fun renderError(
        message: String?,
        exitCode: Int,
    ): Int {
        errorOutput(message)
        return exitCode
    }

    private fun renderState(state: RunState): Int {
        output("run_id=${state.runId} status=${state.status} phase=${state.phase}")
        output(BudgetRenderer().render(state.budget))
        if (state.tasks.isNotEmpty()) output(TaskRenderer().render(state.tasks))
        when (state.status) {
            RunStatus.WAITING_ACTION -> {
                val call = state.batch[state.batchIndex]
                output("Confirmation required: ${call.id} ${call.name} ${call.arguments}")
            }

            RunStatus.WAITING_PLAN -> {
                output(PlanRenderer().render(state.plan))
            }

            RunStatus.NEEDS_RECOVERY -> {
                output(
                    "Uncertain call: ${state.batch[state.batchIndex].id} ${state.batch[state.batchIndex].name} ${state.batch[state.batchIndex].arguments}",
                )
            }

            RunStatus.COMPLETED -> {
                output(
                    state.messages
                        .lastOrNull { it.role == "assistant" }
                        ?.content
                        .orEmpty(),
                )
            }

            else -> {
                Unit
            }
        }
        state.error?.let {
            errorOutput(it)
            return 1
        }
        if (state.status == RunStatus.FAILED) return 1
        return 0
    }
}

package edu.hse.agent.cli.session

import edu.hse.agent.cli.commands.StartCommand
import edu.hse.agent.models.Mode
import java.nio.file.Path

class SessionDefaults(
    private val environment: (String) -> String? = System::getenv,
) {
    fun create(): StartCommand {
        val root = Path.of(environment("MY_AGENT_HOME") ?: "").toAbsolutePath().normalize()
        return StartCommand(
            workspace = root.resolve("workspace"),
            policy = root.resolve("policy.json"),
            stateDirectory = root.resolve(".runs"),
            mode = Mode.SAFE,
            task = "",
            plan = false,
            crashAfter = null,
        )
    }
}

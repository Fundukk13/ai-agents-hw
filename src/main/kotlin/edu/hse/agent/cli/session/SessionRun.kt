package edu.hse.agent.cli.session

import edu.hse.agent.models.RunState
import java.nio.file.Path

data class SessionRun(
    val state: RunState,
    val directory: Path,
)

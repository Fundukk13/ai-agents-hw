from datetime import datetime
from zoneinfo import ZoneInfo
from unittest.mock import patch
import json
import os
from pathlib import Path
import sqlite3
import subprocess
import tempfile

from test_model_server import APP, PROJECT, digest, mock_model_server


def main():
    report = [
        "# Проверка исчерпания бюджета результатов",
        "",
        "Время: " + datetime.now(ZoneInfo("Europe/Moscow")).isoformat(),
        "Команда: python3 scripts/verify_result_budget.py",
        "Условия: тестовая модель по HTTP, настоящие JVM, read_file и SQLite, временный workspace.",
        "Конфигурация: budget.json проекта; resultBytes=1000.",
        "",
    ]
    requests = []

    def reply(messages):
        requests.append(messages)
        if len(requests) == 1:
            name = "read_file"
            arguments = {"path": "large.txt"}
            call_id = "read-large"
        else:
            name = "write_file"
            arguments = {"path": "must-not-exist.txt", "content": "Must not execute"}
            call_id = "blocked-write"
        return {"role": "assistant", "content": None, "tool_calls": [{
            "id": call_id, "type": "function",
            "function": {"name": name, "arguments": json.dumps(arguments)},
        }]}

    with tempfile.TemporaryDirectory(prefix="agent-result-budget-") as temporary, mock_model_server() as url:
        root = Path(temporary)
        workspace = root / "workspace"
        workspace.mkdir()
        source = workspace / "large.txt"
        source.write_text("Проверяем UTF-8 бюджет. " * 1000, encoding="utf-8")
        source_hash = digest(source)
        (root / "policy.json").write_text((PROJECT / "policy.json").read_text())
        environment = dict(os.environ, MY_AGENT_HOME=str(root), OPENAI_BASE_URL=url,
                           OPENAI_API_KEY="test", OPENAI_MODEL="scripted")
        budget = PROJECT / "budget.json"
        assert json.loads(budget.read_text())["resultBytes"] == 1000

        def invoke(stdin):
            result = subprocess.run([str(APP)], cwd=root, input=stdin, text=True,
                                    capture_output=True, timeout=30, env=environment)
            report.extend(["```text", "ai-agents", "stdin=" + repr(stdin),
                           "exit_code=" + str(result.returncode), result.stdout.strip(),
                           result.stderr.strip(), "```", ""])
            assert result.returncode == 1, result.stderr
            with sqlite3.connect(root / ".runs/agent.db") as connection:
                rows = connection.execute("SELECT state_json FROM runs").fetchall()
            assert len(rows) == 1
            return json.loads(rows[0][0])

        with patch("test_model_server.scripted_reply", side_effect=reply):
            saved = invoke("/budget load " + str(budget) + "\n/mode auto\nПрочитай large.txt, затем создай файл.\n/budget\nЕщё раз\n/exit\n")
            assert saved["status"] == "BUDGET_EXHAUSTED", saved
            assert "result bytes" in saved["error"]
            used = saved["budget"]["used"]
            assert used["modelRequests"] == 2 and used["toolCalls"] == 1
            assert used["sideEffects"] == 0
            assert 983 <= used["resultBytes"] <= 1000
            assert saved["budget"]["limits"]["resultBytes"] == 1000
            assert len(saved["calls"]) == 1
            record = saved["calls"]["read-large"]
            assert record["status"] == "DONE" and record["attempts"] == 1
            assert json.loads(record["result"])["truncated"] is True
            measured = sum(len(item["result"].encode("utf-8")) for item in saved["calls"].values())
            assert measured == used["resultBytes"]
            assert any(message["role"] == "tool" and message["tool_call_id"] == "read-large"
                       for message in requests[1])
            assert not (workspace / "must-not-exist.txt").exists()
            assert digest(source) == source_hash
            resumed = invoke("/resume " + saved["runId"] + "\n/budget\n/exit\n")
            assert resumed["budget"] == saved["budget"]
            assert resumed["calls"] == saved["calls"]
            assert len(requests) == 2

        report.extend([
            "run_id=" + saved["runId"],
            "status=" + saved["status"],
            "error=" + saved["error"],
            "Сохранённые UTF-8 байты результатов: " + str(measured) + "/1000.",
            "Запросы к модели: 2; учтённые tool calls: 1; побочные эффекты: 0.",
            "PASS: read_file обрезан с truncated=true; сумма UTF-8 байт совпадает со счётчиком и не превышает лимит.",
            "PASS: следующая пачка write_file остановлена до исполнения из-за нехватки бюджета результатов; файл не создан.",
            "PASS: после нового сообщения и /resume в новой JVM бюджет не сброшен; новых запросов и действий нет.",
        ])
    target = PROJECT / "build/reports/result-budget-verification.md"
    target.parent.mkdir(parents=True, exist_ok=True)
    target.write_text("\n".join(report) + "\n")
    print("PASS: result byte exhaustion, no write, persisted budget on resume.")
    print("Report:", target)


if __name__ == "__main__":
    main()

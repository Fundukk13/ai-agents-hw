#!/usr/bin/env python3
from datetime import datetime
from zoneinfo import ZoneInfo
from unittest.mock import patch
import json
import os
from pathlib import Path
import shutil
import sqlite3
import subprocess
import tempfile

from test_model_server import APP, PROJECT, FIXED_ORDER, CONTROL_TASK, digest, mock_model_server


def main():
    report = ["# Проверка интерактивной консоли", "",
              "Команда: `python3 scripts/verify_interactive.py` после `./gradlew ktlintCheck test installDist`.",
              "Время: " + datetime.now(ZoneInfo("Europe/Moscow")).isoformat(),
              "Модель: локальный тестовый HTTP-сервер. Файлы, SQLite, Bash и отдельные JVM-процессы настоящие.", ""]
    with tempfile.TemporaryDirectory(prefix="agent-interactive-") as temporary, mock_model_server() as url:
        environment = dict(os.environ, OPENAI_BASE_URL=url, OPENAI_API_KEY="test", OPENAI_MODEL="scripted")
        root = Path(temporary)

        def folder(name):
            directory = root / name
            directory.mkdir()
            (directory / "workspace").mkdir()
            for name in ("order.py", "test_order.py"):
                shutil.copy(PROJECT / "workspace" / name, directory / "workspace" / name)
            shutil.copy(PROJECT / "policy.json", directory / "policy.json")
            return directory

        def invoke(directory, stdin, expected=0, env=None):
            settings = dict(environment if env is None else env, MY_AGENT_HOME=str(directory))
            result = subprocess.run([str(APP)], cwd=directory, input=stdin, text=True,
                                    capture_output=True, timeout=40, env=settings)
            assert result.returncode == expected, (stdin, result.returncode, result.stdout, result.stderr)
            report.extend(["```text", "ai-agents", "stdin=" + repr(stdin),
                           "exit_code=" + str(result.returncode), result.stdout.strip(), result.stderr.strip(), "```", ""])
            return result

        def runs(directory):
            with sqlite3.connect(directory / ".runs/agent.db") as connection:
                return [json.loads(row[0]) for row in connection.execute("SELECT state_json FROM runs")]

        empty = folder("empty")
        clean = {key: value for key, value in environment.items() if not key.startswith("OPENAI_")}
        invoke(empty, "", env=clean)
        invoke(empty, "/exit\n", env=clean)
        assert not (empty / ".runs").exists()
        report.append("PASS: EOF и /exit без задачи не создают хранилище и не требуют настройки модели.\n")

        for name, extra in [("c-locale", {}), ("ascii-jvm", {"JAVA_OPTS": "-Dfile.encoding=US-ASCII"})]:
            unicode = folder(name)
            task = "Я хочу создать новый файл на языке python который можно будет запустить и он мне покажет сколько сейчас времени, можно такое сделать?"
            env = dict(environment, LANG="C", LC_ALL="C", **extra)
            result = invoke(unicode, "/plan\n" + task + "\n", env=env)
            saved = runs(unicode)[0]
            assert saved["status"] == "WAITING_PLAN"
            assert any(message["role"] == "user" and message.get("content") == task for message in saved["messages"])
            assert "Input length" not in result.stderr
            assert saved["budget"]["used"]["sideEffects"] == 0
        report.append("PASS: русский запрос читается и сохраняется без изменений при LC_ALL=C и при file.encoding=US-ASCII; оба запуска доходят до утверждения плана без побочных эффектов.\n")

        for arguments in [["--mode", "auto"], ["start"], ["help"]]:
            rejected_args = subprocess.run([str(APP), *arguments], cwd=empty, input="", text=True,
                                          capture_output=True, timeout=15, env=dict(clean, MY_AGENT_HOME=str(empty)))
            assert rejected_args.returncode == 1 and "/help" in rejected_args.stderr
        assert not (empty / ".runs").exists()
        report.append("PASS: любые старые аргументы запуска отклоняются до создания запуска; справка доступна через /help.\n")

        settings = folder("slash-commands")
        invoke(settings, "/plan\n/plan off\n/help\n/plan maybe\n/exit\n", env=clean)
        assert not (settings / ".runs").exists()
        report.append("PASS: /plan, /help и ошибочные аргументы не создают запуск и не требуют модели.\n")

        toggled = folder("toggle-plan")
        original = digest(toggled / "workspace/order.py")
        invoke(toggled, "/plan\nИсправь скидку\n")
        planned = runs(toggled)[0]
        assert planned["status"] == "WAITING_PLAN" and planned["plan"] is not None
        assert planned["budget"]["used"]["sideEffects"] == 0
        assert digest(toggled / "workspace/order.py") == original
        invoke(toggled, "/resume " + planned["runId"] + "\ny\ny\ny\n/plan off\nЕщё раз проверь проект\ny\ny\n/exit\n")
        completed = runs(toggled)
        assert len(completed) == 1 and completed[0]["status"] == "COMPLETED"
        assert completed[0]["runId"] == planned["runId"] and completed[0]["conversationTurn"] == 2
        assert completed[0]["plan"] is None and completed[0]["taskHistory"][0]["plan"] is not None
        report.append("PASS: /plan включает настоящее планирование, EOF сохраняет план без изменений файлов; /resume продолжает его, /plan off запускает следующую задачу без плана.\n")

        repair = folder("repair-plan")

        def repair_reply(messages):
            stage = sum(message["role"] == "assistant" for message in messages)
            if stage in (0, 2):
                return {"role": "assistant", "content": "I cannot write files because writing tools are hidden."}
            arguments = {
                "goal": "Create a clock script",
                "steps": [{"description": "Create current_time.py", "tools": ["write_file"]}],
                "risks": ["Execution remains subject to policy"],
                "assumptions": ["Python is available"],
                "done_when": "Script exists",
            }
            if stage == 1:
                arguments["steps"] = [{"action": "Create a file"}]
            return {"role": "assistant", "content": None, "tool_calls": [{
                "id": "plan-" + str(stage), "type": "function",
                "function": {"name": "submit_plan", "arguments": json.dumps(arguments)},
            }]}

        with patch("test_model_server.scripted_reply", side_effect=repair_reply):
            invoke(repair, "/plan\nСоздай файл с текущим временем\n")
        repaired = runs(repair)[0]
        assert repaired["status"] == "WAITING_PLAN"
        assert repaired["planRepairAttempts"] == 2
        assert repaired["budget"]["used"]["modelRequests"] == 4
        assert repaired["budget"]["used"]["sideEffects"] == 0
        assert not (repair / "workspace/current_time.py").exists()
        assert any("description, tools" in record.get("result", "") for record in repaired["calls"].values())
        report.append("PASS: текстовый отказ, неверная схема и повторный текст исправлены до структурированного плана; четыре запроса списаны, исполнение ждёт подтверждения.\n")

        slash = folder("slash-settings")
        (slash / "custom budget.json").write_text('{"modelRequests":29}')
        prompt = "\n".join([
            "/workspace " + str(slash / "workspace"),
            "/policy " + str(slash / "policy.json"),
            "/state-dir " + str(slash / ".runs"),
            "/budget load " + str(slash / "custom budget.json"),
            "/mode auto", "/tasks on", "Исправь скидку", "/approve",
            "/status", "/budget", "/tasks show", "/show", "/exit", "",
        ])
        text = invoke(slash, prompt).stdout
        saved = runs(slash)[0]
        assert saved["status"] == "COMPLETED" and saved["mode"] == "AUTO"
        assert saved["tasksEnabled"] and all(task["status"] == "COMPLETED" for task in saved["tasks"])
        assert saved["budget"]["limits"]["modelRequests"] == 29
        assert "Режим следующих сообщений: auto" in text and "[x]" in text
        assert "Разрешить действие?" not in text
        report.append("PASS: настройки путей, policy, бюджета, режима, графа задач, утверждение и просмотр результата доступны через / без аргументов запуска.\n")

        graphs = folder("repeated-task-graphs")
        invoke(graphs, "/mode auto\n/tasks on\nИсправь скидку\n/approve\n/exit\n")
        first = runs(graphs)[0]
        assert first["status"] == "COMPLETED"
        invoke(graphs, "/mode auto\n/resume " + first["runId"] + "\nСнова проверь и исправь расчёт\n/approve\n/exit\n")
        continued = runs(graphs)
        assert len(continued) == 1
        saved = continued[0]
        assert saved["status"] == "COMPLETED" and saved["conversationTurn"] == 2
        assert saved["mode"] == "AUTO" and saved["tasksEnabled"] and saved["planningEnabled"]
        assert saved["budget"]["used"]["sideEffects"] == 4
        assert all(task["status"] == "COMPLETED" for task in saved["tasks"])
        archived = saved["taskHistory"][0]
        assert archived["turn"] == 1 and all(task["status"] == "COMPLETED" for task in archived["tasks"])
        for task in saved["tasks"]:
            call = saved["calls"][task["result"]["callId"]]
            assert call["turn"] == 2 and call["taskId"] == task["id"]
        report.append("PASS: /mode auto перед /resume сохраняет auto и Task Mode; следующий граф выполняется в том же диалоге с новым подтверждением плана и доказательствами текущего сообщения, прежний граф сохранён в taskHistory.\n")

        switched = folder("slash-mode-switch")
        invoke(switched, "/mode auto\nИсправь скидку\n/mode safe\nПроверь ещё раз\n/approve\n/approve\n/exit\n")
        saved = runs(switched)
        assert len(saved) == 1 and saved[0]["status"] == "COMPLETED"
        assert saved[0]["mode"] == "SAFE" and saved[0]["conversationTurn"] == 2
        assert saved[0]["budget"]["used"]["sideEffects"] == 4
        report.append("PASS: /mode auto и /mode safe применяются к сообщениям одного диалога; бюджет общий, safe принимает /approve.\n")

        memory = folder("memory")
        remembered = "КЕДР-842"
        requests = []

        def memory_reply(messages):
            requests.append(messages)
            question = messages[-1].get("content", "")
            if question.startswith("Запомни"):
                return {"role": "assistant", "content": "Запомнил " + remembered}
            saw_fact = any(message["role"] == "user" and remembered in (message.get("content") or "") for message in messages)
            saw_answer = any(message["role"] == "assistant" and message.get("content") == "Запомнил " + remembered for message in messages)
            return {"role": "assistant", "content": remembered if saw_fact and saw_answer else "Нет контекста"}

        with patch("test_model_server.scripted_reply", side_effect=memory_reply):
            text = invoke(memory, "Запомни кодовое слово " + remembered + "\nКакое кодовое слово?\n/exit\n").stdout
            saved = runs(memory)
            assert len(saved) == 1 and saved[0]["conversationTurn"] == 2
            assert saved[0]["budget"]["used"]["modelRequests"] == 2
            run_id = saved[0]["runId"]
            text = invoke(memory, "/resume " + run_id + "\nКакое кодовое слово?\n/new\nКакое кодовое слово?\n/exit\n").stdout
        saved = runs(memory)
        old = next(item for item in saved if item["runId"] == run_id)
        fresh = next(item for item in saved if item["runId"] != run_id)
        assert old["conversationTurn"] == 3 and old["budget"]["used"]["modelRequests"] == 3
        assert fresh["conversationTurn"] == 1 and fresh["budget"]["used"]["modelRequests"] == 1
        assert old["messages"][-1]["content"] == remembered
        assert fresh["messages"][-1]["content"] == "Нет контекста"
        assert "Нет контекста" in text and remembered in text
        report.append("PASS: API получает предыдущий вопрос и ответ; контекст сохраняется между сообщениями и после новой JVM через /resume; /new создаёт пустую историю и новый бюджет.\n")

        shared = folder("shared-budget")
        (shared / "one-request.json").write_text('{"modelRequests":1}')
        with patch("test_model_server.scripted_reply", return_value={"role": "assistant", "content": "Первый ответ"}):
            invoke(shared, "/budget load one-request.json\nПервый вопрос\nВторой вопрос\nТретий вопрос\n/exit\n", expected=1)
        saved = runs(shared)
        assert len(saved) == 1 and saved[0]["status"] == "BUDGET_EXHAUSTED"
        assert saved[0]["budget"]["used"]["modelRequests"] == 1
        report.append("PASS: следующие сообщения не обнуляют бюджет; после его исчерпания новый запуск без /new не создаётся.\n")

        safe = folder("safe-plan")
        tests_hash = digest(safe / "workspace/test_order.py")
        output = invoke(safe, "/tasks on\nИсправь скидку\n/approve\n/approve\n/approve\n/exit\n").stdout
        saved = runs(safe)[0]
        assert saved["status"] == "COMPLETED"
        assert all(task["status"] == "COMPLETED" for task in saved["tasks"])
        assert (safe / "workspace/order.py").read_text() == FIXED_ORDER
        assert digest(safe / "workspace/test_order.py") == tests_hash
        bash = [record for record in saved["calls"].values() if record["call"]["name"] == "Bash"]
        assert len(bash) == 1 and json.loads(bash[0]["result"])["exit_code"] == 0
        assert "Use approve" not in output
        assert "План работы" in output and "Шаги:" in output and "Готово, когда:" in output
        assert "После: modify" in output and "Проверка: Bash" in output
        assert '"steps":' not in output
        assert output.count("All three tasks completed with saved runtime evidence.") == 1
        report.append("PASS: ввод задачи, граф задач, утверждение плана, подтверждения записи/Bash, реальные тесты и единственный итоговый ответ.\n")

        paused = folder("pause-resume")
        original = digest(paused / "workspace/order.py")
        invoke(paused, "Исправь скидку\n")
        saved = runs(paused)[0]
        assert saved["status"] == "WAITING_ACTION"
        assert digest(paused / "workspace/order.py") == original
        assert saved["budget"]["used"]["sideEffects"] == 0
        invoke(paused, "/resume " + saved["runId"] + "\ny\ny\n/exit\n")
        assert runs(paused)[0]["status"] == "COMPLETED"
        report.append("PASS: EOF перед подтверждением не меняет файл; продолжение в новой сессии завершает тот же запуск.\n")

        for resumed in (False, True):
            tightened = folder("safe-resume-auto-plan" if resumed else "safe-pending-auto-plan")
            original = digest(tightened / "workspace/order.py")
            task = "/mode auto\n/tasks on\nИсправь скидку\n"
            if resumed:
                invoke(tightened, task + "/exit\n")
                planned = runs(tightened)[0]
                assert planned["status"] == "WAITING_PLAN" and planned["mode"] == "AUTO"
                task = "/resume " + planned["runId"] + "\n"
            else:
                task += "/mode safe\n"
            output = invoke(tightened, task + "/approve\n/exit\n").stdout
            waiting = runs(tightened)[0]
            assert waiting["status"] == "WAITING_ACTION" and waiting["mode"] == "SAFE"
            assert waiting["batch"][waiting["batchIndex"]]["name"] == "write_file"
            assert waiting["budget"]["used"]["sideEffects"] == 0
            assert digest(tightened / "workspace/order.py") == original
            assert any(record["call"]["name"] == "read_file" and record["status"] == "DONE"
                       for record in waiting["calls"].values())
            assert "Confirmation required:" in output and "Разрешить действие?" in output
            invoke(tightened, "/resume " + waiting["runId"] + "\n/approve\n/exit\n")
            waiting = runs(tightened)[0]
            assert waiting["status"] == "WAITING_ACTION"
            assert waiting["batch"][waiting["batchIndex"]]["name"] == "Bash"
            assert waiting["budget"]["used"]["sideEffects"] == 1
            assert (tightened / "workspace/order.py").read_text() == FIXED_ORDER
        report.append("PASS: SAFE применяется к AUTO-плану и при переключении в текущей консоли, и при /resume. Чтение прошло сразу, запись и Bash потребовали отдельных подтверждений.\n")

        rejected = folder("rejected")
        original = digest(rejected / "workspace/order.py")
        invoke(rejected, "Исправь скидку\nn\nn\n/exit\n")
        saved = runs(rejected)[0]
        assert digest(rejected / "workspace/order.py") == original
        assert saved["budget"]["used"]["sideEffects"] == 0
        assert len(saved["decisions"]) == 2
        report.append("PASS: n отклоняет запись и Bash, файл и бюджет побочных эффектов не изменяются.\n")

        crashed = folder("recovery")
        invoke(crashed, "/mode auto\n/debug crash-after write_file\n" + CONTROL_TASK + "\n", expected=86)
        saved = runs(crashed)[0]
        run_id = saved["runId"]
        before = saved["budget"]["used"]["sideEffects"]
        invoke(crashed, "/resume " + run_id + "\n")
        assert runs(crashed)[0]["status"] == "NEEDS_RECOVERY"
        assert runs(crashed)[0]["budget"]["used"]["sideEffects"] == before
        invoke(crashed, "/resume " + run_id + "\n/recover abort\n/exit\n", expected=1)
        assert runs(crashed)[0]["status"] == "FAILED"
        assert runs(crashed)[0]["budget"]["used"]["sideEffects"] == before
        report.append("PASS: неопределённое действие не повторяется при EOF; явный abort завершает запуск без новых побочных эффектов.\n")

        retried = folder("safe-retry")
        invoke(retried, "/mode auto\n/debug crash-after write_file\n" + CONTROL_TASK + "\n", expected=86)
        uncertain = runs(retried)[0]
        file = retried / "workspace/order.py"
        file.write_text(FIXED_ORDER + "\n# manual edit\n")
        changed = digest(file)
        spent = uncertain["budget"]["used"]["sideEffects"]
        output = invoke(retried, "/recover retry " + uncertain["runId"] + "\n/exit\n").stdout
        waiting = runs(retried)[0]
        assert waiting["status"] == "WAITING_ACTION" and waiting["mode"] == "SAFE"
        assert waiting["budget"]["used"]["sideEffects"] == spent
        assert digest(file) == changed and "Разрешить действие?" in output
        invoke(retried, "/resume " + waiting["runId"] + "\n/approve\n/exit\n")
        assert (file.read_text()) == FIXED_ORDER
        assert runs(retried)[0]["budget"]["used"]["sideEffects"] == spent + 1
        report.append("PASS: /recover retry в SAFE запрашивает подтверждение перед повторной записью.\n")

        limited = folder("budget")
        (limited / "budget.json").write_text('{"modelRequests":0}')
        invoke(limited, "/budget load budget.json\nИсправь скидку\n/exit\n", expected=1)
        assert runs(limited)[0]["status"] == "BUDGET_EXHAUSTED"
        assert runs(limited)[0]["budget"]["used"]["modelRequests"] == 0
        report.append("PASS: исчерпание бюджета возвращает код 1 без обращения к модели.\n")

    report.append("Interactive verification: 20 scenarios passed.")
    target = PROJECT / "build/reports/interactive-verification.md"
    target.write_text("\n".join(report) + "\n")
    print("Interactive verification: 20 scenarios passed.")
    print("Report:", target)


if __name__ == "__main__":
    main()

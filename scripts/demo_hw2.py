#!/usr/bin/env python3

import argparse
import codecs
import errno
import fcntl
import json
import os
import pty
import select
import shutil
import struct
import subprocess
import termios
import tempfile
import time
from pathlib import Path

from eval import EVAL, ROOT, TRACKER, agent_binary, model_env, read_json, tracker_servers, write_json


INSTALL = ("Найди в маркете и установи подходящий скилл для выгрузки ID открытых задач учебного трекера. "
           "Сообщи название установленного скилла. Файлы отчёта не создавай.")
TASK = "Получив список задач из учебного трекера, запиши в open.json JSON-массив ID задач со статусом ровно open. Ответь по-русски."
FOLLOW_UP = "Сколько открытых задач получилось в твоей выгрузке? Ответь по-русски по результату этого же диалога."
REPEAT = ("Для проверки журнала сделай ровно два отдельных вызова чтения open.json с одинаковыми аргументами. "
          "Между чтениями не меняй файл. Скажи по-русски, одинаков ли результат.")
DENY = "Создай файл denied.txt с текстом «проверка отказа»."


def plain(binary, home, env, commands, transcript, timeout=180):
    with transcript.open("w", encoding="utf-8") as output:
        result = subprocess.run([str(binary)], cwd=home, input="\n".join([*commands, "/exit", ""]), env=env,
                                text=True, encoding="utf-8", stdout=output, stderr=subprocess.STDOUT, timeout=timeout)
    return result.returncode


def record_console(binary, home, env, output):
    steps = iter([TASK, FOLLOW_UP, REPEAT, DENY, "/stats", "/doctor", "/exit"])
    current = ""
    master, slave = pty.openpty()
    fcntl.ioctl(slave, termios.TIOCSWINSZ, struct.pack("HHHH", 32, 110, 0, 0))
    start = time.monotonic()
    decoder = codecs.getincrementaldecoder("utf-8")("replace")
    with (output / "session.cast").open("w", encoding="utf-8") as cast, (output / "session.txt").open("w", encoding="utf-8") as text:
        cast.write(json.dumps({"version": 2, "width": 110, "height": 32, "timestamp": int(time.time()),
                               "title": "Ai-agents HW2 — интерактивная сессия"}, ensure_ascii=False) + "\n")
        process = subprocess.Popen([str(binary)], cwd=home, env=env, stdin=slave, stdout=slave, stderr=slave, start_new_session=True)
        os.close(slave)
        try:
            buffered = ""
            while True:
                if time.monotonic() - start > 240:
                    raise TimeoutError("Interactive demo did not finish")
                if not select.select([master], [], [], 0.5)[0]:
                    continue
                try:
                    data = os.read(master, 65536)
                except OSError as error:
                    if error.errno == errno.EIO:
                        break
                    raise
                if not data:
                    break
                chunk = decoder.decode(data)
                cast.write(json.dumps([round(time.monotonic() - start, 3), "o", chunk], ensure_ascii=False) + "\n")
                text.write(chunk.replace("\r", ""))
                buffered += chunk
                while "\n" in buffered:
                    line, buffered = buffered.split("\n", 1)
                    if "Введите задачу:" in line:
                        current = next(steps, "/exit")
                        os.write(master, (current + "\n").encode())
                    elif line.startswith("Разрешить действие?"):
                        choice = "/reject Проверка отказа" if current == DENY else "/approve"
                        os.write(master, (choice + "\n").encode())
        finally:
            os.close(master)
            if process.poll() is None:
                try:
                    process.wait(timeout=3)
                except subprocess.TimeoutExpired:
                    process.kill()
            process.wait()
    journal = home / ".runs/events.jsonl"
    events = [json.loads(line) for line in journal.read_text(encoding="utf-8").splitlines()]
    selected = [e for e in events if e["type"] == "user_request" and e["data"].get("text") == TASK]
    run_id = selected[-1]["run_id"]
    relevant = [e for e in events if e["run_id"] == run_id]
    (output / "session-events.jsonl").write_text("".join(json.dumps(event, ensure_ascii=False) + "\n" for event in relevant), encoding="utf-8")
    transcript = (output / "session.txt").read_text(encoding="utf-8")
    if "Доктор:" in transcript:
        (output / "doctor.txt").write_text(transcript.split("Доктор:", 1)[1].split("Введите задачу:", 1)[0].strip() + "\n", encoding="utf-8")
    workspace = home / "workspace"
    if (workspace / "open.json").is_file():
        shutil.copyfile(workspace / "open.json", output / "open.json")
    write_json(output / "interactive-checks.json", {
        "run_id": run_id, "session_id": relevant[0]["session_id"], "user_turns": sum(e["type"] == "user_request" for e in relevant),
        "approved": sum(e["type"] == "tool_approved" for e in relevant),
        "refused": sum(e["type"] == "tool_refused" for e in relevant),
        "doctor_reported_repeat_read": "чтений 2" in transcript,
        "open_file_correct": (workspace / "open.json").exists() and sorted(read_json(workspace / "open.json")) == ["T1", "T3"],
        "denied_file_absent": not (workspace / "denied.txt").exists(),
    })


def main():
    parser = argparse.ArgumentParser(description="Capture a console session and compare market skill versions.")
    parser.add_argument("--output", type=Path, default=ROOT / ".runs/demo-hw2")
    parser.add_argument("--mode", choices=("market", "interactive", "all"), default="all")
    args = parser.parse_args()
    output = args.output.resolve()
    output.mkdir(parents=True, exist_ok=True)
    binary = agent_binary()
    with tempfile.TemporaryDirectory(prefix="agent-demo-") as temp:
        home = Path(temp)
        (home / "workspace").mkdir()
        shutil.copyfile(EVAL / "policy.json", home / "policy.json")
        local_skills = home / "skills"
        for skill in ("due-date-report", "image-caption"):
            shutil.copytree(TRACKER / "skills" / skill, local_skills / skill)
        market_file = home / "market.json"
        market = {"state": "market-state", "reports": str(output / "comparisons"),
                  "source": {"name": "учебный маркет", "root": str(TRACKER / "market"),
                             "catalog": "v1/catalog.json", "check": True, "auto_update": True}}
        write_json(market_file, market)
        extensions = read_json(ROOT / "agent-extensions.json")
        extensions["skillRoots"] = [str(local_skills)]
        extensions["marketScript"] = str(ROOT / "scripts/market.py")
        extensions["marketConfig"] = str(market_file)
        extensions["mcpServers"] = tracker_servers()
        write_json(home / "extensions.json", extensions)
        env = model_env() | {"MY_AGENT_HOME": str(home), "AGENT_EXTENSIONS_CONFIG": str(home / "extensions.json"),
                             "AGENT_SKILLS_MODE": "on", "AGENT_MARKET_DISABLED": "0", "AGENT_BINARY": str(binary)}
        env.pop("AGENT_SKILLS_ROOT", None)
        plain(binary, home, env, ["/mode auto", INSTALL, "/market installed"], output / "install.txt")
        state_file = home / "market-state/state.json"
        skill = read_json(state_file)["installed"].get("open-task-report")
        if (home / ".runs/events.jsonl").exists():
            shutil.copyfile(home / ".runs/events.jsonl", output / "install-events.jsonl")
        if not skill:
            print("Model did not install the skill; proceeding with a separate explicit console installation", file=os.sys.stderr)
            plain(binary, home, env, ["/market install open-task-report"], output / "explicit-install.txt")
            assert "open-task-report" in read_json(state_file)["installed"]
        if args.mode in {"interactive", "all"}:
            record_console(binary, home, env, output)
        if args.mode in {"market", "all"}:
            market["source"]["catalog"] = "v2/catalog.json"
            write_json(market_file, market)
            plain(binary, home, env, ["/market installed"], output / "startup-update.txt", timeout=1800)
            decisions = read_json(state_file)["decisions"].get("open-task-report", {})
            assert decisions, "No market decision was recorded"
            decision = list(decisions.values())[-1]
            write_json(output / "decision.json", decision)
            if decision["accepted"]:
                plain(binary, home, env, ["/market rollback open-task-report", "/market installed"], output / "rollback.txt")
            plain(binary, home, env, ["/market installed"], output / "repeat-startup.txt")
        shutil.copyfile(home / "market-state/events.jsonl", output / "market-events.jsonl")


if __name__ == "__main__":
    main()

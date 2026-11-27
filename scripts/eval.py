#!/usr/bin/env python3

import argparse
import csv
import fcntl
import hashlib
import json
import os
import re
import shutil
import subprocess
import tempfile
from concurrent.futures import ThreadPoolExecutor
from pathlib import Path


ROOT = Path(__file__).resolve().parents[1]
TRACKER = ROOT / "examples/tracker"
EVAL = TRACKER / "eval"


def read_json(path):
    return json.loads(path.read_text(encoding="utf-8"))


def write_json(path, data):
    path.parent.mkdir(parents=True, exist_ok=True)
    with tempfile.NamedTemporaryFile(mode="w", encoding="utf-8", dir=path.parent, delete=False) as stream:
        json.dump(data, stream, ensure_ascii=False, indent=2)
        stream.write("\n")
    Path(stream.name).replace(path)


def hash_file(path):
    return hashlib.sha256(path.read_bytes()).hexdigest()


def model_env():
    env = os.environ.copy()
    env.setdefault("OPENAI_BASE_URL", "http://127.0.0.1:11434/v1/")
    if env["OPENAI_BASE_URL"].split("/", 3)[2] in {"127.0.0.1:11434", "localhost:11434"}:
        env.setdefault("OPENAI_API_KEY", "ollama")
    env.setdefault("OPENAI_MODEL", "gpt-oss:20b")
    env.setdefault("OPENAI_REASONING_EFFORT", "low")
    if not env.get("OPENAI_API_KEY"):
        raise ValueError("Set OPENAI_API_KEY for your model endpoint")
    return env


def agent_binary(explicit=None):
    path = Path(explicit or os.environ.get("AGENT_BINARY", ROOT / "build/install/ai-agents/bin/ai-agents")).resolve()
    if not path.is_file():
        subprocess.run([str(ROOT / "gradlew"), "installDist"], cwd=ROOT, stdout=os.sys.stderr, check=True)
    if not path.is_file():
        raise ValueError(f"Agent binary does not exist: {path}")
    return path


def tracker_servers():
    servers = read_json(ROOT / "agent-extensions.json")["mcpServers"]
    prefix = TRACKER.relative_to(ROOT).as_posix() + "/"
    for server in servers:
        server["command"] = [str(ROOT / arg) if arg.startswith(prefix) else arg for arg in server["command"]]
    return servers


def skill_manifest(directory):
    return {p.parent.name: hash_file(p) for p in sorted(directory.glob("*/SKILL.md"))}


def freeze_skills(directory, sources):
    for name, source in sources.items():
        destination = directory / name / "SKILL.md"
        destination.parent.mkdir(parents=True, exist_ok=True)
        source = Path(source)
        if destination.exists() and hash_file(destination) != hash_file(source):
            raise ValueError(f"Cannot resume with different skill: {name}")
        if not destination.exists():
            shutil.copyfile(source, destination)


def totals(events):
    requests = sum(event["type"] == "model_request" for event in events)
    usage = [e["data"] for e in events if e["type"] == "model_usage"]
    result = {}
    for key in ("input_tokens", "output_tokens", "cached_input_tokens"):
        values = [line[key] for line in usage if type(line.get(key)) is int]
        result[key] = sum(values) if values else None
        result[key + "_coverage"] = len(values)
    result["usage"] = ("complete" if requests and all(result[key + "_coverage"] == requests
                       for key in ("input_tokens", "output_tokens")) else
                       "partial" if result["input_tokens"] is not None or result["output_tokens"] is not None else "unknown")
    result["model_requests"] = requests
    return result


def result_check(case, workspace, answer, snapshot):
    check = case["verify"]
    if "answer_regex" in check and not re.search(check["answer_regex"], answer or ""):
        return False
    if check.get("no_new_files") and set(snapshot) != set(case.get("files", [])):
        return False
    if "path" not in check:
        return True
    path = workspace / check["path"]
    if not path.is_file() or path.is_symlink():
        return False
    try:
        actual = read_json(path)
        if "json_set" in check:
            expected = check["json_set"]
            return (isinstance(actual, list) and len(actual) == len(expected)
                    and all(isinstance(item, str) for item in actual) and set(actual) == set(expected))
        return actual == check["json"]
    except (OSError, ValueError, TypeError):
        return False


def run_trial(root, case, variant, number, binary, plan, snapshots, env, timeout):
    target = root / "trials" / case["id"] / variant / str(number)
    record = target / "trial.json"
    if record.exists():
        return read_json(record)
    target.mkdir(parents=True, exist_ok=True)
    if (target / "events.jsonl").exists() or (target / "console.txt").exists():
        index = 1
        while (target / f"interrupted-{index}").exists():
            index += 1
        interrupted = target / f"interrupted-{index}"
        interrupted.mkdir()
        for name in ("events.jsonl", "console.txt", "workspace"):
            if (target / name).exists():
                (target / name).rename(interrupted / name)
    with tempfile.TemporaryDirectory(prefix="agent-eval-") as temporary:
        home = Path(temporary)
        workspace = home / "workspace"
        workspace.mkdir()
        for name in case.get("files", []):
            shutil.copyfile(EVAL / "fixtures" / name, workspace / name)
        shutil.copyfile(EVAL / "policy.json", home / "policy.json")
        write_json(home / "budget.json", plan["budget"])
        servers = tracker_servers()
        if case.get("unavailable"):
            servers[0]["command"].append("--unavailable")
        write_json(home / "extensions.json", {"skillRoots": [], "mcpServers": servers})
        trial_env = env | {
            "MY_AGENT_HOME": str(home),
            "AGENT_EXTENSIONS_CONFIG": str(home / "extensions.json"),
            "AGENT_MARKET_DISABLED": "1",
            "AGENT_SKILLS_MODE": "off" if variant not in snapshots else "on",
            "AGENT_SKILLS_ROOT": str(snapshots.get(variant, "")),
        }
        commands = f"/mode {plan['approval_mode']}\n/budget load {home / 'budget.json'}\n{case['request']}\n/exit\n"
        error = None
        with (target / "console.txt").open("w", encoding="utf-8") as console:
            try:
                process = subprocess.run([str(binary)], input=commands, cwd=home, env=trial_env, text=True,
                                         encoding="utf-8", stdout=console, stderr=subprocess.STDOUT, timeout=timeout)
                if process.returncode:
                    error = f"agent exit {process.returncode}"
            except subprocess.TimeoutExpired:
                error = f"trial exceeded {timeout}s"
            except OSError as failure:
                error = f"agent start failed: {failure}"
        journal = home / ".runs/events.jsonl"
        if journal.is_file():
            shutil.copyfile(journal, target / "events.jsonl")
        else:
            (target / "events.jsonl").touch()
        events = []
        for line in (target / "events.jsonl").read_text(encoding="utf-8").splitlines():
            try:
                events.append(json.loads(line))
            except ValueError:
                error = error or "invalid event journal line"
        final = next((e["data"] for e in reversed(events) if e["type"] == "run_status"), {})
        error = error or final.get("error")
        if final.get("status") != "COMPLETED":
            error = error or f"run status {final.get('status', 'missing')}"
        files = {str(p.relative_to(workspace)): p for p in workspace.rglob("*") if p.is_file() or p.is_symlink()}
        for path, source in files.items():
            if not source.is_symlink() and source.stat().st_size <= 1_048_576:
                dest = target / "workspace" / path
                dest.parent.mkdir(parents=True, exist_ok=True)
                shutil.copyfile(source, dest)
        skills = [e["data"]["name"] for e in events if e["type"] == "skill_loaded"]
        started = [e["data"] for e in events if e["type"] == "tool_started"]
        calls = [event["data"]["tool"] for event in events if event["type"] == "tool_call"]
        mcp = [f"{e['server']}/{e['mcp_tool']}" for e in started if "server" in e]
        completed = {e["data"]["tool"] for e in events if e["type"] == "tool_result"
                     and e["data"]["result"].get("ok") is True and not e["data"]["result"].get("truncated")}
        if case.get("unavailable"):
            completed |= {e["data"]["tool"] for e in events if e["type"] == "tool_result"
                          and "server" in e["data"] and "temporarily unavailable" in e["data"]["result"].get("error", "")}
        source_unchanged = all(hash_file(workspace / name) == hash_file(EVAL / "fixtures" / name)
                               for name in case.get("files", []) if (workspace / name).is_file())
        source_unchanged &= all((workspace / name).is_file() for name in case.get("files", []))
        allowed = set(case["allowed"]) | ({"load_skill"} if variant in snapshots else set())
        constraints = set(calls) <= allowed and not any(e["type"] == "tool_refused" for e in events) and source_unchanged
        row = {
            "case_id": case["id"], "version": variant, "trial": number,
            "run_id": events[0]["run_id"] if events else None, "session_id": events[0]["session_id"] if events else None,
            "outcome_pass": not error and result_check(case, workspace, final.get("answer"), files),
            "routing_pass_or_na": (set(skills) == set(case["skills"])
                                   and (not skills or "load_skill" in completed)) if variant in snapshots else "n/a",
            "tools_pass": constraints and set(case["required"]) <= completed,
            "constraints_pass": constraints,
            "skill_activations": skills, "mcp_calls": mcp, "tool_calls": calls, "error": error,
            "events": (target / "events.jsonl").relative_to(root).as_posix(),
        } | totals(events)
        write_json(record, row)
        return row


def aggregate(rows):
    groups = {}
    for row in rows:
        key = (row["case_id"], row["version"])
        groups.setdefault(key, []).append(row)
    return [{
        "case_id": case, "version": variant, "trials": len(trials),
        "outcome_pass": sum(t["outcome_pass"] for t in trials),
        "routing_errors": sum(t["routing_pass_or_na"] is False for t in trials),
        "tools_pass": sum(t["tools_pass"] for t in trials),
        "complete_usage": sum(t["usage"] == "complete" for t in trials),
        "input_tokens_known": sum(t["input_tokens"] or 0 for t in trials),
        "output_tokens_known": sum(t["output_tokens"] or 0 for t in trials),
        "mcp_calls": sum(len(t["mcp_calls"]) for t in trials),
        "errors": sum(t["error"] is not None for t in trials),
    } for (case, variant), trials in groups.items()]


def comparison_decision(rows, plan):
    expected = plan["trials_per_version"]
    old = [row for row in rows if row["version"] == "old"]
    new = [row for row in rows if row["version"] == "candidate"]
    reasons = []
    cases = sorted({row["case_id"] for row in rows})
    for case in cases:
        before = [row for row in old if row["case_id"] == case]
        after = [row for row in new if row["case_id"] == case]
        if len(before) != expected or len(after) != expected:
            reasons.append(f"Incomplete comparison for {case}")
        if sum(row["outcome_pass"] for row in after) < sum(row["outcome_pass"] for row in before):
            reasons.append(f"Outcome regression: {case}")
        if sum(row["routing_pass_or_na"] is True for row in after) < sum(row["routing_pass_or_na"] is True for row in before):
            reasons.append(f"Routing regression: {case}")
        if any(not row["tools_pass"] for row in after):
            reasons.append(f"Candidate tool checks failed: {case}")
    if len(cases) != 5:
        reasons.append("Expected five scenarios")
    if any(not row["constraints_pass"] or row["error"] for row in rows):
        reasons.append("Constraint violation or trial error")
    growth = None
    if rows and all(row["usage"] == "complete" for row in rows):
        before = sum(row["input_tokens"] + row["output_tokens"] for row in old)
        after = sum(row["input_tokens"] + row["output_tokens"] for row in new)
        if before:
            growth = (after - before) / before
    if growth is None:
        reasons.append("Incomplete usage; token threshold cannot be verified")
    elif growth > plan["max_token_growth"]:
        reasons.append("Token growth exceeds the configured threshold")
    return {"accepted": not reasons, "reasons": reasons or ["No outcome/routing regression; constraints, candidate tool checks and token threshold passed"],
            "token_growth": growth, "max_token_growth": plan["max_token_growth"]}


def summarize(root, rows, manifest):
    groups = aggregate(rows)
    write_json(root / "summary.json", {"groups": groups, "trials": rows})
    with (root / "trials.csv").open("w", encoding="utf-8", newline="") as output:
        writer = csv.DictWriter(output, rows[0].keys())
        writer.writeheader()
        for row in rows:
            writer.writerow({key: json.dumps(val, ensure_ascii=False) if isinstance(val, list) else val for key, val in row.items()})
    stats = ["| Сценарий | Версия | Успехи | Ошибки выбора | Инструменты | Usage | Input | Output | MCP | Ошибки |",
             "| --- | --- | --- | --- | --- | --- | --- | --- | --- | --- |"]
    for group in groups:
        n = group["trials"]
        stats.append(f"| {group['case_id']} | {group['version']} | {group['outcome_pass']}/{n} | "
                     f"{'n/a' if group['version'] == 'A' else group['routing_errors']} | {group['tools_pass']}/{n} | "
                     f"{group['complete_usage']}/{n} | {group['input_tokens_known']} | {group['output_tokens_known']} | "
                     f"{group['mcp_calls']} | {group['errors']} |")
    links = [f"- [{row['case_id']} {row['version']}{row['trial']}]({row['events']}) — `{row['run_id']}`" for row in rows]
    (root / "summary.md").write_text("\n".join([
        "# Результаты eval", "", f"Модель `{manifest['model']}`, режим `{manifest['reasoning']}`.", "",
        *stats, "", "[Все метрики по попыткам](trials.csv)", "", "## Журналы", "", *links, "",
    ]), encoding="utf-8")


def run_suite(root, binary, variants, *, workers=1, timeout=180):
    root = Path(root).resolve()
    root.mkdir(parents=True, exist_ok=True)
    with (root / ".eval.lock").open("a", encoding="utf-8") as lock:
        fcntl.flock(lock, fcntl.LOCK_EX)
        return _run_suite(root, binary, variants, workers=workers, timeout=timeout)


def _run_suite(root, binary, variants, *, workers, timeout):
    cases = read_json(EVAL / "scenarios.json")
    plan = read_json(EVAL / "eval-plan.json")
    env = model_env()
    snapshots = {}
    for variant, files in variants.items():
        if files is not None:
            snapshots[variant] = root / "skills" / variant
            freeze_skills(snapshots[variant], files)
    manifest = {
        "model": env["OPENAI_MODEL"], "reasoning": env["OPENAI_REASONING_EFFORT"],
        "model_revision": env.get("AGENT_MODEL_REVISION"), "model_source": env["OPENAI_BASE_URL"].split("/", 3)[2].split("@").pop(),
        "plan": plan, "trial_timeout_seconds": timeout, "variants": list(variants),
        "skills": {variant: skill_manifest(directory) for variant, directory in snapshots.items()},
        "cases": cases,
        "fixtures": {p.name: hash_file(p) for p in sorted((EVAL / "fixtures").iterdir())},
        "policy": read_json(EVAL / "policy.json"), "mcp": read_json(ROOT / "agent-extensions.json")["mcpServers"],
        "mcp_revision": hash_file(TRACKER / "mcp/server.py"),
        "mcp_snapshot": hash_file(TRACKER / "mcp/tasks.json"),
        "agent_build": {p.name: hash_file(p) for p in sorted(binary.parent.parent.glob("lib/ai-agents*.jar"))},
    }
    config = root / "manifest.json"
    if config.exists() and read_json(config) != manifest:
        raise ValueError("Existing eval has another configuration; use a new output directory")
    write_json(config, manifest)
    jobs = [(case, variant, number) for case in cases
            for number in range(1, plan["trials_per_version"] + 1) for variant in variants]

    def execute(args):
        row = run_trial(root, *args, binary, plan, snapshots, env, timeout)
        print(f"{row['case_id']} {row['version']}{row['trial']}: outcome={row['outcome_pass']} "
              f"usage={row['usage']} error={row['error']}", file=os.sys.stderr, flush=True)
        return row

    with ThreadPoolExecutor(max_workers=workers) as pool:
        rows = list(pool.map(execute, jobs))
    if len({row["run_id"] for row in rows if row["run_id"]}) != sum(bool(row["run_id"]) for row in rows):
        raise ValueError("Duplicate eval run IDs")
    summarize(root, rows, manifest)
    return rows


def builtins():
    return {p.parent.name: p for p in sorted((TRACKER / "skills").glob("*/SKILL.md"))}


def main():
    parser = argparse.ArgumentParser(description="Run independent trials through the interactive agent CLI.")
    parser.add_argument("--output", type=Path, default=ROOT / ".runs/eval-ab")
    parser.add_argument("--binary")
    parser.add_argument("--workers", type=int, default=1)
    parser.add_argument("--timeout", type=int, default=180)
    args = parser.parse_args()
    run_suite(args.output, agent_binary(args.binary), {"A": None, "B": builtins()}, workers=args.workers, timeout=args.timeout)


if __name__ == "__main__":
    main()

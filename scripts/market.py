#!/usr/bin/env python3

import argparse
import fcntl
import hashlib
import json
import re
import sys
import tempfile
import uuid
from contextlib import contextmanager
from datetime import datetime, timezone
from pathlib import Path

from eval import EVAL, agent_binary, builtins, comparison_decision, read_json, run_suite, write_json


NAME = re.compile(r"[a-z0-9]+(?:-[a-z0-9]+)*\Z")
SHA256 = re.compile(r"[0-9a-f]{64}\Z")


def check_name(name):
    if not isinstance(name, str) or len(name) > 64 or not NAME.fullmatch(name):
        raise ValueError("Invalid skill name")
    return name


def relative_to_root(root, address):
    relative = Path(address)
    if relative.is_absolute() or ".." in relative.parts:
        raise ValueError("Market addresses must stay inside the configured registry")
    full = root / relative
    if full.resolve() != full:
        raise ValueError("Market addresses cannot traverse symlinks")
    return full


def validate_skill(content, name):
    lines = content.decode("utf-8").splitlines()
    if not lines or lines[0] != "---" or "---" not in lines[1:]:
        raise ValueError("Skill has no valid frontmatter")
    end = lines.index("---", 1)
    names = [line[5:].strip().strip("\"'") for line in lines[1:end] if line.startswith("name:")]
    descriptions = [i for i in range(1, end) if lines[i].startswith("description:")]
    if names != [name] or len(descriptions) != 1 or not any(line.strip() for line in lines[end + 1:]):
        raise ValueError("Skill must have a matching name, one description and instructions")
    i = descriptions[0]
    value = lines[i][12:].strip().strip("\"'")
    if value in {">", ">-", "|", "|-"}:
        block = []
        for line in lines[i + 1:end]:
            if line and not line.startswith(" "):
                break
            block.append(line.strip())
        value = " ".join(block).strip()
    if not 1 <= len(value) <= 1024:
        raise ValueError("Skill description is empty or too long")


class Market:
    def __init__(self, config_file, evaluator=None):
        config_file = Path(config_file).resolve()
        settings = read_json(config_file)
        self.home = (config_file.parent / settings["state"]).resolve()
        self.source = settings["source"]
        self.root = (config_file.parent / self.source["root"]).resolve()
        self.reports = (config_file.parent / settings.get("reports", str(self.home / "evals"))).resolve()
        self.evaluator = evaluator or self.evaluate
        self.home.mkdir(parents=True, exist_ok=True)

    @contextmanager
    def lock(self, name="state"):
        with (self.home / f"{name}.lock").open("a", encoding="utf-8") as lock:
            fcntl.flock(lock, fcntl.LOCK_EX)
            yield

    def state(self):
        path = self.home / "state.json"
        return read_json(path) if path.exists() else {"installed": {}, "seen": {}, "catalog": [], "decisions": {}}

    def save(self, state):
        write_json(self.home / "state.json", state)

    def event(self, kind, **data):
        event = {"id": str(uuid.uuid4()), "time": datetime.now(timezone.utc).isoformat(), "type": kind, "data": data}
        with self.lock("events"), (self.home / "events.jsonl").open("a", encoding="utf-8") as stream:
            stream.write(json.dumps(event, ensure_ascii=False) + "\n")
        return event

    def catalog(self):
        catalog_path = relative_to_root(self.root, self.source["catalog"])
        data = read_json(catalog_path)
        entries = []
        seen = set()
        for entry in data["skills"]:
            name = check_name(entry["name"])
            if name in seen or not SHA256.fullmatch(entry["revision"]):
                raise ValueError("Duplicate skill or invalid catalog revision")
            if not 1 <= len(entry["description"]) <= 1024 or not 1 <= len(entry["version"]) <= 64:
                raise ValueError("Invalid catalog description or version")
            relative_to_root(self.root, entry["address"])
            entries.append({key: entry[key] for key in ("name", "description", "version", "revision", "address")}
                           | {"source": self.source["name"]})
            seen.add(name)
        return entries

    def package(self, entry):
        name, revision = check_name(entry["name"]), entry["revision"]
        if not SHA256.fullmatch(revision):
            raise ValueError("Invalid package SHA-256")
        with relative_to_root(self.root, entry["address"]).open("rb") as stream:
            content = stream.read(262_145)
        if len(content) > 262_144 or hashlib.sha256(content).hexdigest() != revision:
            raise ValueError("Skill package exceeds the size limit or checksum differs")
        validate_skill(content, name)
        path = self.home / "packages" / name / revision / "SKILL.md"
        path.parent.mkdir(parents=True, exist_ok=True)
        if path.exists():
            if path.read_bytes() != content:
                raise ValueError("Stored immutable skill package differs")
        else:
            with tempfile.NamedTemporaryFile(dir=path.parent, delete=False) as stream:
                stream.write(content)
            Path(stream.name).replace(path)
        return entry | {"path": str(path)}

    def search(self, query):
        query = query.strip().casefold()
        if not query or len(query) > 256:
            raise ValueError("Search query must contain 1–256 characters")
        with self.lock():
            state = self.state()
            terms = set(re.findall(r"[\w-]+", query))
            matches = []
            for entry in state["catalog"]:
                if entry["name"] in state["installed"]:
                    continue
                text = (entry["name"] + " " + entry["description"]).casefold()
                score = sum(term in text for term in terms)
                if score:
                    matches.append((score, entry))
            matches.sort(key=lambda item: (-item[0], item[1]["name"]))
            return {"items": [entry for _, entry in matches[:20]]}

    def installed(self):
        with self.lock():
            return {"items": [value["active"] for value in self.state()["installed"].values()]}

    def install(self, name):
        check_name(name)
        with self.lock():
            state = self.state()
            if name in state["installed"]:
                return {"status": "already_installed", "skill": state["installed"][name]["active"]}
            entry = next((entry for entry in state["catalog"] if entry["name"] == name), None)
            if entry is None:
                raise ValueError("Skill is not in the checked registry catalog")
            try:
                active = self.package(entry)
            except (ValueError, OSError) as error:
                self.event("install_error", name=name, revision=entry["revision"], error=str(error))
                raise
            state["installed"][name] = {"active": active, "history": []}
            self.save(state)
            self.event("installed", name=name, source=active["source"], version=active["version"], revision=active["revision"])
            return {"status": "installed", "skill": active}

    def refresh(self, force=False, evaluate=False):
        if not self.source["check"] and not force:
            return {"status": "check_disabled"}
        with self.lock("refresh"):
            try:
                catalog = self.catalog()
            except (ValueError, KeyError, OSError, TypeError) as error:
                self.event("check_error", source=self.source["name"], error=str(error))
                return {"status": "check_error", "error": str(error)}
            with self.lock():
                state = self.state()
                novelties = [entry["name"] for entry in catalog if entry["name"] not in state["seen"]]
                state["catalog"] = catalog
                state["seen"].update({entry["name"]: entry["revision"] for entry in catalog})
                self.save(state)
            self.event("checked", source=self.source["name"], new_skills=novelties, count=len(catalog))
            updates = [self.update(entry, evaluate) for entry in catalog]
            return {"status": "checked", "new_skills": novelties, "updates": [update for update in updates if update is not None]}

    def update(self, entry, evaluate=False):
        name, revision = entry["name"], entry["revision"]
        with self.lock():
            state = self.state()
            record = state["installed"].get(name)
            if record is None or record["active"]["revision"] == revision:
                return None
            old = record["active"]
            previous = state["decisions"].get(name, {}).get(revision)
            if previous is not None or any(package["revision"] == revision for package in record["history"]):
                return None
            detail = {"name": name, "source": entry["source"], "old_revision": old["revision"], "new_revision": revision,
                      "old_version": old["version"], "new_version": entry["version"]}
            self.event("update_detected", **detail)
            if not self.source["auto_update"] and not evaluate:
                return {"status": "auto_update_disabled"} | detail
            try:
                candidate = self.package(entry)
            except (ValueError, OSError) as error:
                self.event("candidate_error", **detail, error=str(error))
                return {"status": "invalid_candidate", "error": str(error)} | detail
        report = self.reports / f"{name}-{old['revision'][:12]}-{revision[:12]}"
        self.event("candidate_ready", **detail, report=report.name)
        try:
            decision = self.evaluator(old, candidate, report)
        except (ValueError, OSError, RuntimeError) as error:
            self.event("evaluation_error", **detail, error=str(error), report=report.name)
            return {"status": "evaluation_error", "error": str(error)} | detail
        with self.lock():
            state = self.state()
            record = state["installed"][name]
            if record["active"]["revision"] != old["revision"]:
                self.event("comparison_stale", **detail, report=report.name)
                return {"status": "stale"} | detail
            if decision["accepted"]:
                record["history"].append(old)
                record["active"] = candidate
            status = "applied" if decision["accepted"] else "rejected"
            decision = decision | detail | {"status": status, "report": report.name}
            write_json(report / "decision.json", decision)
            state["decisions"].setdefault(name, {})[revision] = decision
            self.save(state)
            self.event("update_" + status, **decision)
            return decision

    def evaluate(self, old, candidate, report):
        common = builtins() | {entry["name"]: Path(entry["path"]) for entry in self.installed()["items"]}
        versions = {"old": common | {old["name"]: Path(old["path"])},
                    "candidate": common | {candidate["name"]: Path(candidate["path"])}}
        rows = run_suite(report, agent_binary(), versions)
        return comparison_decision(rows, read_json(EVAL / "eval-plan.json"))

    def rollback(self, name):
        check_name(name)
        with self.lock():
            state = self.state()
            record = state["installed"].get(name)
            if not record or not record["history"]:
                raise ValueError("No previous accepted version to restore")
            old, previous = record["active"], record["history"][-1]
            if hashlib.sha256(Path(previous["path"]).read_bytes()).hexdigest() != previous["revision"]:
                raise ValueError("Previous package checksum differs")
            record["history"].pop()
            record["active"] = previous
            new = {"name": name, "old_revision": old["revision"], "new_revision": previous["revision"], "status": "rolled_back"}
            self.save(state)
            self.event("rolled_back", **new)
            return new


def main():
    parser = argparse.ArgumentParser(description="Manage versions of skills in the local market.")
    parser.add_argument("--config", type=Path, required=True)
    parser.add_argument("command", choices=("refresh", "search", "install", "installed", "rollback"))
    parser.add_argument("value", nargs="?")
    parser.add_argument("--force", action="store_true")
    parser.add_argument("--evaluate", action="store_true", help="Explicitly evaluate available updates")
    args = parser.parse_args()
    try:
        market = Market(args.config)
        if args.command in {"search", "install", "rollback"}:
            if args.value is None:
                raise ValueError(f"{args.command} requires an argument")
            result = getattr(market, args.command)(args.value)
        elif args.command == "refresh":
            result = market.refresh(args.force, args.evaluate)
        else:
            result = market.installed()
        print(json.dumps(result, ensure_ascii=False))
    except (ValueError, KeyError, OSError, TypeError) as error:
        print(json.dumps({"error": str(error)}, ensure_ascii=False))
        return 1
    return 0


if __name__ == "__main__":
    sys.exit(main())

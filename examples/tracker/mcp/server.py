import json
import sys
from pathlib import Path


TOOLS = [
    {
        "name": "list_tasks",
        "description": "Read current tasks from the authoritative educational tracker (учебный трекер).",
        "inputSchema": {"type": "object", "properties": {}, "additionalProperties": False},
    },
    {
        "name": "get_task",
        "description": "Read an individual task by ID.",
        "inputSchema": {
            "type": "object",
            "properties": {"id": {"type": "string"}},
            "required": ["id"],
            "additionalProperties": False,
        },
    },
]


def response(request, tasks, unavailable):
    if request.get("jsonrpc") != "2.0":
        raise ValueError("Unsupported JSON-RPC version")
    method, params = request.get("method"), request.get("params", {})
    if method == "initialize":
        return {
            "protocolVersion": "2025-11-25",
            "capabilities": {"tools": {}},
            "serverInfo": {"name": "tracker", "version": "1.0.0"},
        }
    if method == "ping":
        return {}
    if method == "tools/list":
        return {"tools": TOOLS}
    if method != "tools/call":
        raise ValueError("Method not available")
    name, arguments = params.get("name"), params.get("arguments", {})
    if name == "list_tasks" and arguments == {}:
        data = {"tasks": tasks}
    elif name == "get_task" and isinstance(arguments, dict) and set(arguments) == {"id"} and isinstance(arguments["id"], str):
        data = {"task": next((task for task in tasks if task["id"] == arguments["id"]), None)}
    else:
        raise ValueError("Invalid tool or arguments")
    if unavailable:
        return {"isError": True, "content": [{"type": "text", "text": "Tracker temporarily unavailable"}]}
    return {"content": [{"type": "text", "text": json.dumps(data, ensure_ascii=False)}], "structuredContent": data}


def main():
    if len(sys.argv) not in (2, 3) or (len(sys.argv) == 3 and sys.argv[2] != "--unavailable"):
        raise SystemExit("Usage: server.py SNAPSHOT [--unavailable]")
    tasks = json.loads(Path(sys.argv[1]).read_text(encoding="utf-8"))
    for line in sys.stdin:
        envelope = {"jsonrpc": "2.0", "id": None}
        try:
            request = json.loads(line)
            if "id" not in request:
                continue
            envelope["id"] = request["id"]
            envelope["result"] = response(request, tasks, len(sys.argv) == 3)
        except (ValueError, TypeError, KeyError) as error:
            envelope["error"] = {"code": -32602, "message": str(error)}
        print(json.dumps(envelope, ensure_ascii=False), flush=True)


if __name__ == "__main__":
    main()

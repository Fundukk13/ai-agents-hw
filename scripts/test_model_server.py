from contextlib import contextmanager
from http.server import BaseHTTPRequestHandler, ThreadingHTTPServer
from threading import Thread
import hashlib
import json
from pathlib import Path

PROJECT = Path(__file__).resolve().parents[1]
APP = PROJECT / "build/install/ai-agents/bin/ai-agents"


FIXED_ORDER = """def calculate_total(prices: list[float], discount_percent: float) -> float:
    if not 0 <= discount_percent <= 100:
        raise ValueError("discount_percent must be between 0 and 100")
    return sum(prices) * (1 - discount_percent / 100)
"""


def scripted_reply(messages):
    absolute_stage = sum(message['role'] == 'assistant' for message in messages)
    boundaries = [index for index, message in enumerate(messages)
                  if message['role'] == 'system' and 'A new user turn begins in the same conversation.' in (message.get('content') or '')]
    if boundaries:
        messages = messages[boundaries[-1]:]
    stage = sum(message['role'] == 'assistant' for message in messages)

    def call(name, arguments):
        return {'id': f"scripted-{absolute_stage}-{name}-{arguments.get('path', '')}", 'type': 'function',
                'function': {'name': name, 'arguments': json.dumps(arguments)}}

    task_mode = any(message['role'] == 'system' and 'Task Mode:' in (message.get('content') or '') for message in messages)
    if task_mode and any(message.get('content', '').startswith('All tasks completed with runtime evidence.') for message in messages if message.get('content')):
        return {'role': 'assistant', 'content': 'All three tasks completed with saved runtime evidence.'}
    approved = any(message['role'] == 'user' and message.get('content') == 'Plan approved. Execute it now.' for message in messages)
    if 'Start in Plan Mode' in messages[0]['content'] and not approved:
        if stage == 0:
            calls = [call('read_file', {'path': 'order.py'})]
        else:
            calls = [call('submit_plan', {
                'goal': 'Fix order',
                'steps': [
                    {'description': 'Read source and tests', 'tools': ['read_file']},
                    {'description': 'Fix calculation', 'tools': ['write_file']},
                    {'description': 'Run tests', 'tools': ['Bash']},
                ],
                'risks': ['Bash has user permissions'],
                'assumptions': ['Python is available'],
                'done_when': 'Tests pass without editing test_order.py',
            })]
    elif task_mode:
        current_index = max(index for index, message in enumerate(messages) if (message.get('content') or '').startswith('Current task: '))
        task, _ = json.JSONDecoder().raw_decode(messages[current_index]['content'][len('Current task: '):])
        current = messages[current_index:]
        completed = {message.get('tool_call_id') for message in current if message['role'] == 'tool'}
        evidence = [item for message in current for item in message.get('tool_calls', [])
                    if item['id'] in completed and item['function']['name'] == task['verificationTool']]
        if evidence:
            calls = [call('complete_task', {'task_id': task['id'], 'call_id': evidence[-1]['id']})]
        elif task['id'] == 'inspect':
            calls = [call('read_file', {'path': 'order.py'})]
        elif task['id'] == 'modify':
            calls = [call('write_file', {'path': 'order.py', 'content': FIXED_ORDER})]
        else:
            calls = [call('Bash', {'command': 'python3 -B -m unittest -v', 'cwd': '.'})]
    else:
        completed = {message.get('tool_call_id') for message in messages if message['role'] == 'tool'}
        done = {item['function']['name'] for message in messages for item in message.get('tool_calls', []) if item['id'] in completed}
        if 'Bash' in done:
            return {'role': 'assistant', 'content': 'Scripted control task finished. Inspect the actual Bash result.'}
        if 'write_file' in done:
            calls = [call('Bash', {'command': 'python3 -B -m unittest -v', 'cwd': '.'})]
        elif 'list_files' in done:
            calls = [call('write_file', {'path': 'order.py', 'content': FIXED_ORDER})]
        else:
            calls = [call('list_files', {'path': '.'}), call('read_file', {'path': 'order.py'}),
                     call('read_file', {'path': 'test_order.py'})]
    if task_mode and calls[0]['function']['name'] == 'submit_plan':
        plan = json.loads(calls[0]['function']['arguments'])
        for step, task_id, dependency in zip(plan['steps'], ['inspect', 'modify', 'test'], [[], ['inspect'], ['modify']]):
            step.update(id=task_id, depends_on=dependency, verification_tool=step['tools'][0])
        calls[0]['function']['arguments'] = json.dumps(plan)
    return {'role': 'assistant', 'content': None, 'tool_calls': calls}


@contextmanager
def mock_model_server():
    class Handler(BaseHTTPRequestHandler):
        def do_POST(self):
            if self.path != '/v1/chat/completions':
                self.send_error(404)
                return
            payload = json.loads(self.rfile.read(int(self.headers['Content-Length'])))
            body = json.dumps({'choices': [{'message': scripted_reply(payload['messages'])}]}).encode()
            self.send_response(200)
            self.send_header('Content-Type', 'application/json')
            self.send_header('Content-Length', str(len(body)))
            self.end_headers()
            self.wfile.write(body)

        def log_message(self, *args):
            pass

    server = ThreadingHTTPServer(('127.0.0.1', 0), Handler)
    thread = Thread(target=server.serve_forever, daemon=True)
    thread.start()
    try:
        yield f'http://127.0.0.1:{server.server_port}/v1/'
    finally:
        server.shutdown()
        server.server_close()
        thread.join()


def digest(path):
    return hashlib.sha256(path.read_bytes()).hexdigest()


CONTROL_TASK = (PROJECT / "src/test/resources/tasks/fix-order.txt").read_text().strip()

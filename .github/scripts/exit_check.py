"""Exercise the generated exit-check inbound against a disposable loopback exit."""
import json
import os
import subprocess
from contextlib import contextmanager
from http.server import BaseHTTPRequestHandler, HTTPServer
from pathlib import Path
from threading import Thread
from zipfile import ZipFile

from verify import aar, configs, core, download, geo, resources, temp

archive = temp / 'linux-core.zip'
download('LINUX_ZIP', archive)
resources.mkdir(exist_ok=True)
with ZipFile(archive) as z:
    core.write_bytes(z.read('xray'))
core.chmod(0o755)
with ZipFile(aar) as z:
    for name in geo:
        (resources / name).write_bytes(z.read('assets/' + name))
configs()


class Target(BaseHTTPRequestHandler):
    def do_GET(self):
        self.send_response(204)
        self.end_headers()


@contextmanager
def running(name, config):
    path = temp / name
    path.write_text(json.dumps(config))
    proc = subprocess.Popen([core, 'run', '-c', path], stdout=subprocess.DEVNULL,
                            env=dict(os.environ, XRAY_LOCATION_ASSET=str(resources)))
    try:
        yield proc
    finally:
        proc.terminate()
        proc.wait(timeout=10)


host = '127.0.0.1'
client = json.loads((Path(os.environ['VOLTA_CONFIG_DUMP']) / 'socks.json').read_text())
proxy = next(o for o in client['outbounds'] if o['tag'] == 'proxy')
peer, = proxy['settings']['servers']
peer.update(address=host, port=19081)
exit_config = {'inbounds': [{'listen': host, 'port': 19081, 'protocol': 'socks',
                'settings': {'auth': 'password', 'accounts': peer['users']}}],
               'outbounds': [{'protocol': 'freedom'}]}
with HTTPServer((host, 10809), Target) as occupied, HTTPServer((host, 0), Target) as target, running('client.json', client) as process:
    Thread(target=target.serve_forever, daemon=True).start()
    request = ['curl', '-s', '--max-time', '3', '--noproxy', '', '--socks5-hostname', host + ':10807',
               '-o', os.devnull, '-w', '%{http_code}', f'http://{host}:{target.server_port}/generate_204']
    with running('exit.json', exit_config):
        result = subprocess.run(request + ['--retry', '3', '--retry-connrefused', '--retry-all-errors'],
                                capture_output=True, timeout=25)
        if result.returncode or not result.stdout.endswith(b'204'):
            raise SystemExit('No HTTP 204 through the local SOCKS exit')
    if subprocess.run(request, capture_output=True, timeout=5).returncode == 0 or process.poll() is not None:
        raise SystemExit('Exit isolation failed or client stopped')
    print('Local exchange passed; stopping the upstream prevented the request')
    process.terminate()
    process.wait(timeout=5)
    for attempt in range(3):
        with running('restart.json', client) as restarted, running('exit.json', exit_config):
            result = subprocess.run(request + ['--retry', '3', '--retry-connrefused', '--retry-all-errors'],
                                    capture_output=True, timeout=25)
            if restarted.poll() is not None or result.returncode or not result.stdout.endswith(b'204'):
                raise SystemExit(f'Local restart {attempt + 1} failed with 10809 occupied')
    print('Three restarts passed with port 10809 occupied')

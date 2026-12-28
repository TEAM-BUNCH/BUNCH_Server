#!/usr/bin/env python3
"""Docker integration: python3 deploy/blue-green/smoke_test.py (stdlib only).

Uses an isolated Compose project, fake .env and loopback-only ephemeral HTTP port.
Exercises the real Deployment and shipped Compose/Nginx assets. The application
is a Python HTTP stub; this does not validate Spring, migrations or WebSockets.
"""
from concurrent.futures import ThreadPoolExecutor
import importlib.util
import json
import os
from pathlib import Path
import shutil
import subprocess
import tempfile
import threading
import time
import unittest
import urllib.error
import urllib.request
import uuid
from unittest.mock import patch


ROOT = Path(__file__).resolve().parent
SPEC = importlib.util.spec_from_file_location('blue_green_smoke_deploy', ROOT / 'deploy.py')
deploy = importlib.util.module_from_spec(SPEC)
SPEC.loader.exec_module(deploy)
# Both sources are Docker Official Images. Prefer the existing ECR mirror,
# but retry/fall back only for transient registry limits, not bad tags or auth.
REGISTRIES = ('public.ecr.aws/docker/library/', 'docker.io/library/')
TRANSIENT_PULL_ERRORS = ('data limit exceeded', 'toomanyrequests',
                         'too many requests', '429 too many requests',
                         'rate limit', '503 service unavailable',
                         '502 bad gateway', '504 gateway timeout')


def pull_fixture_image(name, env):
    images = [registry + name for registry in REGISTRIES]
    for round_number in range(2):
        for image in images:
            result = subprocess.run(['docker', 'pull', image], env=env,
                                    stdout=subprocess.PIPE, stderr=subprocess.STDOUT, text=True)
            print(result.stdout, end='', flush=True)
            if result.returncode == 0:
                return image
            if not any(error in result.stdout.lower() for error in TRANSIENT_PULL_ERRORS):
                result.check_returncode()
            print(f'Transient fixture pull failure for {image}.', flush=True)
        if round_number == 0:
            time.sleep(5)
    raise RuntimeError(f'All official registry attempts failed for {name}.')


class FixturePullTest(unittest.TestCase):
    def call(self, results):
        with patch.object(subprocess, 'run', side_effect=results) as run, \
                patch.object(time, 'sleep') as sleep:
            image = pull_fixture_image('python:3.12-alpine', {'DOCKER_CONFIG': '/isolated'})
        return image, run, sleep

    def test_primary_success(self):
        image, run, sleep = self.call([subprocess.CompletedProcess([], 0, stdout='pulled')])
        self.assertEqual(image, 'public.ecr.aws/docker/library/python:3.12-alpine')
        self.assertEqual(run.call_count, 1)
        self.assertEqual(run.call_args.kwargs['env'], {'DOCKER_CONFIG': '/isolated'})
        sleep.assert_not_called()

    def test_rate_limit_falls_back_to_official_docker_hub(self):
        image, run, sleep = self.call([
            subprocess.CompletedProcess([], 1, stdout='Error: Data limit exceeded'),
            subprocess.CompletedProcess([], 0, stdout='pulled'),
        ])
        self.assertEqual(image, 'docker.io/library/python:3.12-alpine')
        self.assertEqual(run.call_count, 2)
        sleep.assert_not_called()

    def test_both_registries_rate_limited_retry_once(self):
        image, run, sleep = self.call([
            subprocess.CompletedProcess([], 1, stdout='Data limit exceeded'),
            subprocess.CompletedProcess([], 1, stdout='toomanyrequests'),
            subprocess.CompletedProcess([], 0, stdout='pulled'),
        ])
        self.assertEqual(image, 'public.ecr.aws/docker/library/python:3.12-alpine')
        self.assertEqual(run.call_count, 3)
        sleep.assert_called_once_with(5)

    def test_invalid_image_is_not_retried(self):
        with patch.object(subprocess, 'run', return_value=subprocess.CompletedProcess(
                [], 1, stdout='manifest unknown')) as run, patch.object(time, 'sleep') as sleep:
            with self.assertRaises(subprocess.CalledProcessError):
                pull_fixture_image('python:invalid', {})
        self.assertEqual(run.call_count, 1)
        sleep.assert_not_called()

    def test_exhaustion_fails(self):
        with patch.object(subprocess, 'run', return_value=subprocess.CompletedProcess(
                [], 1, stdout='Data limit exceeded')) as run, patch.object(time, 'sleep') as sleep:
            with self.assertRaisesRegex(RuntimeError, 'All official registry attempts failed'):
                pull_fixture_image('python:3.12-alpine', {})
        self.assertEqual(run.call_count, 4)
        sleep.assert_called_once_with(5)



# Files are mounted into the official Python image; no package installation,
# custom registry, privileged containers or application build is required.
SERVER = r'''
from http.server import BaseHTTPRequestHandler, ThreadingHTTPServer
from pathlib import Path
import socket
import signal
import sys
import threading
import time
import urllib.request

if '--health' in sys.argv:
    urllib.request.urlopen('http://127.0.0.1:8081/actuator/health', timeout=1).close()
    sys.exit(0)

signal.signal(signal.SIGTERM, lambda *_: sys.exit(0))
slot = socket.gethostname()
startup_delay = Path('/control/startup-delay-' + slot)
if startup_delay.exists():
    time.sleep(float(startup_delay.read_text()))
class Handler(BaseHTTPRequestHandler):
    def do_GET(self):
        # Match Tomcat's rejection of Docker service names such as app_green as Host.
        if '_' in self.headers.get('Host', ''):
            self.send_error(400)
            return
        if self.path == '/slow':
            Path('/control/slow-started').write_text(slot)
            deadline = time.monotonic() + 20
            while not Path('/control/slow-release').exists():
                if time.monotonic() > deadline:
                    self.send_error(504)
                    return
                time.sleep(0.01)
        failed = self.server.server_port == 8081 and Path('/control/fail-' + slot).exists()
        body = ('unhealthy' if failed else slot).encode()
        self.send_response(503 if failed else 200)
        self.send_header('Content-Length', str(len(body)))
        self.end_headers()
        self.wfile.write(body)
    def log_message(self, *_):
        pass

for port in (8080, 8081):
    server = ThreadingHTTPServer(('0.0.0.0', port), Handler)
    threading.Thread(target=server.serve_forever, daemon=True).start()
threading.Event().wait()
'''

# deploy.py uses curl in its app image. Emulate only its HTTP command-line
# interface using urllib; Docker, Compose, Nginx, DNS and requests remain real.
CURL = r'''#!/usr/local/bin/python3
import sys
import urllib.error
import urllib.request
args = sys.argv[1:]
url = next(arg for arg in args if arg.startswith('http://'))
timeout = float(args[args.index('--max-time') + 1]) if '--max-time' in args else 5
try:
    response = urllib.request.urlopen(url, timeout=timeout)
except urllib.error.HTTPError as error:
    response = error
except Exception:
    sys.exit(7)
if '--fail' in args and response.code >= 400:
    sys.exit(22)
if '-D' in args:
    print('HTTP/1.1', response.code)
    print(response.headers)
if '--write-out' in args:
    print(response.code, end='')
response.close()
'''


class DockerSmokeTest(unittest.TestCase):
    def setUp(self):
        info = subprocess.run(['docker', 'info', '--format', '{{json .ClientInfo.Plugins}}'], check=True,
                              stdout=subprocess.PIPE, stderr=subprocess.PIPE, text=True)
        plugins = json.loads(info.stdout)
        temporary = tempfile.TemporaryDirectory(prefix='bunch-blue-green-smoke-')
        self.addCleanup(temporary.cleanup)
        self.directory = Path(temporary.name)
        self.control = self.directory / 'control'
        self.control.mkdir()
        (self.control / 'startup-delay-blue').write_text('3')
        self.assets = self.directory / 'assets'
        self.assets.mkdir()
        shutil.copy2(ROOT / 'compose.yaml', self.assets / 'compose.yaml')
        shutil.copytree(ROOT / 'nginx', self.assets / 'nginx')
        nginx_config = self.assets / 'nginx/nginx.conf'
        nginx_config.write_text(nginx_config.read_text().replace('worker_shutdown_timeout 30s;',
                                                               'worker_shutdown_timeout 3s;'))
        (self.directory / 'server.py').write_text(SERVER)
        curl = self.directory / 'curl'
        curl.write_text(CURL)
        curl.chmod(0o755)
        # No real env file is read. This also tests service inheritance from
        # the server base instead of defining app_green in a replacement overlay.
        (self.directory / '.env').write_text('SMOKE_ENV=isolated\n')
        project = 'bunch-bg-smoke-' + uuid.uuid4().hex[:12]
        (self.directory / 'compose.yaml').write_text(f'''name: {project}
services:
  app:
    image: ${{APP_IMAGE}}
    env_file: .env
    command: ["python3", "-u", "/test/server.py"]
    volumes:
      - ./server.py:/test/server.py:ro
      - ./curl:/usr/local/bin/curl:ro
      - ./control:/control
    healthcheck:
      test: ["CMD", "python3", "/test/server.py", "--health"]
      interval: 1s
      timeout: 2s
      retries: 1
      start_period: 1s
''')
        # Only test-specific hostnames and a dynamically allocated loopback
        # listener are added; the production overlay and Nginx config are used.
        test_overlay = self.directory / 'test.yaml'
        test_overlay.write_text('''services:
  app:
    hostname: blue
  app_green:
    hostname: green
  nginx:
    image: ${SMOKE_NGINX_IMAGE}
    ports:
      - "127.0.0.1::8080"
''')
        for name, value in (('ASSETS', self.assets), ('DRAIN_SECONDS', 4)):
            patcher = patch.object(deploy, name, value)
            patcher.start()
            self.addCleanup(patcher.stop)
        self.deployment = deploy.Deployment(self.directory, health_timeout=30)
        # Public test images must not prompt via a desktop credential helper.
        # Keep the caller's chosen daemon while isolating registry credentials.
        docker_config = self.directory / 'docker-config'
        docker_config.mkdir()
        plugin_dirs = sorted({str(Path(plugin['Path']).parent) for plugin in plugins
                              if plugin['Name'] == 'compose'})
        (docker_config / 'config.json').write_text(json.dumps({'auths': {}, 'cliPluginsExtraDirs': plugin_dirs}))
        endpoint = os.environ.get('DOCKER_HOST') or subprocess.run(
            ['docker', 'context', 'inspect', '--format', '{{.Endpoints.docker.Host}}'],
            check=True, capture_output=True, text=True).stdout.strip()
        self.deployment.env.update(DOCKER_CONFIG=str(docker_config), DOCKER_HOST=endpoint)
        self.deployment.env.pop('DOCKER_CONTEXT', None)
        # Resolve both fixtures before starting any containers. Subsequent deploys
        # keep the selected image and the real Compose pull path.
        image = pull_fixture_image('python:3.12-alpine', self.deployment.env)
        nginx_image = pull_fixture_image('nginx:stable-alpine', self.deployment.env)
        patcher = patch.object(deploy, 'IMAGE', image)
        patcher.start()
        self.addCleanup(patcher.stop)
        self.deployment.image = image
        self.deployment.env.update(APP_IMAGE=image, SMOKE_NGINX_IMAGE=nginx_image)
        self.deployment.compose.extend(['-f', str(test_overlay)])
        # Registered before startup so assertion, setup and command failures
        # clean up exactly this random project, never any unrelated resources.
        self.addCleanup(self.cleanup_project)
        # Only the pre-existing blue lacks Docker HEALTHCHECK. The persistent
        # base retains its healthcheck for every newly deployed candidate.
        legacy_overlay = self.directory / 'legacy-init.yaml'
        legacy_overlay.write_text('services:\n  app:\n    healthcheck:\n      disable: true\n')
        self.deployment.run(*self.deployment.compose, '-f', str(legacy_overlay),
                            'up', '-d', '--no-deps', 'app')
        self.deployment.execute('init')
        address = self.deployment.dc('port', 'nginx', '8080', capture=True)
        self.assertTrue(address.startswith('127.0.0.1:'), address)
        self.url = 'http://' + address
        self.assertEqual(self.request(), 'blue')
        self.stop_traffic = threading.Event()
        self.responses = []
        self.failures = []
        self.traffic = threading.Thread(target=self.send_traffic, daemon=True)
        self.traffic.start()
        self.addCleanup(self.finish_traffic)

    def cleanup_project(self):
        self.deployment.dc('down', '--volumes', '--remove-orphans', '--timeout', '5')

    def finish_traffic(self):
        self.stop_traffic.set()
        self.traffic.join(timeout=10)
        self.assertFalse(self.traffic.is_alive(), 'HTTP traffic thread failed to stop')

    def request(self, path='/'):
        with urllib.request.urlopen(self.url + path, timeout=25 if path == '/slow' else 3) as response:
            self.assertEqual(response.status, 200)
            return response.read().decode()

    def send_traffic(self):
        while not self.stop_traffic.is_set():
            try:
                self.responses.append(self.request())
            except Exception as error:
                self.failures.append(repr(error))
            self.stop_traffic.wait(0.03)

    def container_state(self, slot):
        container = self.deployment.container(slot)
        state = json.loads(self.deployment.run('docker', 'inspect', '--format', '{{json .State}}',
                                               container, capture=True))
        return container, state['Running']

    def wait_until(self, predicate, description):
        deadline = time.monotonic() + 20
        while not predicate():
            if time.monotonic() > deadline:
                self.fail('Timed out waiting for ' + description)
            time.sleep(0.02)

    def test_transitions_rollback_and_failed_candidate_with_continuous_http(self):
        original_blue, running = self.container_state('app')
        self.assertTrue(running)
        self.assertEqual(self.deployment.run('docker', 'inspect', '--format',
                                             '{{if .State.Health}}present{{else}}missing{{end}}',
                                             original_blue, capture=True), 'missing')
        # Keep a request open in the old worker until Nginx confirms the new
        # workers. Release during drain, below the copied config's 3s bound.
        with ThreadPoolExecutor(max_workers=2) as executor:
            slow = executor.submit(self.request, '/slow')
            self.wait_until(lambda: (self.control / 'slow-started').exists(), 'old-slot request start')
            self.assertEqual((self.control / 'slow-started').read_text(), 'blue')
            original_proxy = self.deployment.proxy

            def confirm_and_release(expected, probe_slot):
                original_proxy(expected, probe_slot)
                if expected == 'app_green':
                    (self.control / 'slow-release').touch()

            with patch.object(self.deployment, 'proxy', side_effect=confirm_and_release):
                self.deployment.execute('deploy')
            self.assertEqual(slow.result(timeout=5), 'blue', 'In-flight request must finish on old slot')
        self.assertEqual(self.deployment.active(), 'app_green')
        self.assertEqual(self.request(), 'green')
        self.assertEqual(self.container_state('app'), (original_blue, False))
        retained_green, running = self.container_state('app_green')
        self.assertTrue(running)

        # Restart the retained legacy container, including its delayed HTTP
        # readiness. No Docker health metadata or new container is introduced.
        self.deployment.execute('rollback')
        self.assertEqual(self.deployment.active(), 'app')
        self.assertEqual(self.request(), 'blue')
        self.assertEqual(self.container_state('app'), (original_blue, True))
        self.assertEqual(self.container_state('app_green'), (retained_green, False))
        self.assertEqual(self.deployment.run('docker', 'inspect', '--format',
                                             '{{if .State.Health}}present{{else}}missing{{end}}',
                                             original_blue, capture=True), 'missing')
        self.deployment.execute('rollback')
        self.assertEqual(self.request(), 'green')
        self.assertEqual(self.container_state('app'), (original_blue, False))
        self.assertEqual(self.container_state('app_green'), (retained_green, True))
        (self.control / 'startup-delay-blue').unlink()

        self.deployment.execute('deploy')
        self.assertEqual(self.deployment.active(), 'app')
        self.assertEqual(self.request(), 'blue')
        replacement_blue, running = self.container_state('app')
        self.assertTrue(running)
        self.assertNotEqual(replacement_blue, original_blue)
        self.assertEqual(self.deployment.run('docker', 'inspect', '--format', '{{.State.Health.Status}}',
                                             replacement_blue, capture=True), 'healthy')
        self.assertEqual(self.container_state('app_green'), (retained_green, False))

        self.deployment.execute('rollback')
        self.assertEqual(self.deployment.active(), 'app_green')
        self.assertEqual(self.request(), 'green')
        self.assertEqual(self.container_state('app_green'), (retained_green, True))
        self.assertEqual(self.container_state('app'), (replacement_blue, False))

        # Docker health fails while API 8080 still responds, proving that the
        # candidate health gate is real rather than just an HTTP body check.
        original_active = self.deployment.active_file.read_bytes()
        (self.control / 'fail-blue').touch()
        self.deployment.health_timeout = 4
        with self.assertRaises((subprocess.CalledProcessError, RuntimeError)) as failed:
            self.deployment.execute('deploy')
        if isinstance(failed.exception, subprocess.CalledProcessError):
            self.assertIn('--wait', failed.exception.cmd)
            self.assertIn('--wait-timeout', failed.exception.cmd)
        else:
            self.assertEqual(str(failed.exception),
                             f'app did not become healthy within {self.deployment.health_timeout}s.')
        self.assertEqual(self.deployment.active_file.read_bytes(), original_active)
        self.assertEqual(self.container_state('app_green'), (retained_green, True))
        self.assertFalse(self.container_state('app')[1])
        self.assertEqual(self.request(), 'green')
        self.finish_traffic()
        self.assertGreater(len(self.responses), 20, 'Insufficient requests during deployment')
        self.assertEqual(set(self.responses), {'blue', 'green'})
        self.assertEqual(self.failures, [], f'HTTP failures across deployment: {self.failures[:10]}')
        print(f'Continuous HTTP: {len(self.responses)} successful requests, zero failures; '
              'in-flight old-slot request completed.', flush=True)


if __name__ == '__main__':
    unittest.main(verbosity=2)

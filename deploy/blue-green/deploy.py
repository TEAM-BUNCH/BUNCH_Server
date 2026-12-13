#!/usr/bin/env python3
"""Opt-in blue/green deployment over an existing server Compose project."""
import argparse
import fcntl
import json
import os
from pathlib import Path
import re
import signal
import subprocess
import sys
import time

IMAGE = 'ghcr.io/team-bunch/bunch_server:latest'
SLOTS = ('app', 'app_green')
ASSETS = Path(__file__).resolve().parent
DRAIN_SECONDS = 35  # Must exceed nginx worker_shutdown_timeout (30 seconds).


class Deployment:
    def __init__(self, directory, health_timeout=180, image=None):
        self.directory = directory.resolve()
        self.state = self.directory / '.blue-green'
        self.active_file = self.state / 'active.conf'
        self.health_timeout = health_timeout
        self.image = image or IMAGE
        self.env = dict(os.environ, APP_IMAGE=self.image,
                        BLUE_GREEN_BASE=str(self.directory / 'compose.yaml'),
                        BLUE_GREEN_ASSETS=str(ASSETS), BLUE_GREEN_STATE=str(self.state))
        self.compose = ['docker', 'compose', '--project-directory', str(self.directory),
                        '--env-file', str(self.directory / '.env'),
                        '-f', str(self.directory / 'compose.yaml'), '-f', str(ASSETS / 'compose.yaml')]

    def run(self, *args, capture=False):
        result = subprocess.run(args, env=self.env, check=True, text=True,
                                stdout=subprocess.PIPE if capture else None,
                                stderr=subprocess.PIPE if capture else None)
        return result.stdout.strip() if capture else ''

    def dc(self, *args, capture=False):
        return self.run(*self.compose, *args, capture=capture)

    def active(self):
        text = self.active_file.read_text()
        match = re.fullmatch(r'map "" \$active_app \{ default (app|app_green); \}\n', text)
        if not match:
            raise RuntimeError('Invalid active.conf; inspect and recover it before deploying.')
        return match[1]

    def write_active(self, slot):
        temporary = self.state / 'active.conf.tmp'
        temporary.write_text(f'map "" $active_app {{ default {slot}; }}\n')
        temporary.replace(self.active_file)

    def container(self, slot):
        value = self.dc('ps', '-a', '-q', slot, capture=True)
        if not value or '\n' in value:
            raise RuntimeError(f'Expected exactly one existing {slot} container.')
        return value

    def healthy(self, slot, allow_legacy=False):
        container = self.container(slot)
        deadline = time.monotonic() + self.health_timeout
        while True:
            status = self.run('docker', 'inspect', '--format',
                              '{{.State.Status}} {{if .State.Health}}{{.State.Health.Status}}{{else}}missing{{end}}',
                              container, capture=True)
            if status == 'running healthy':
                break
            if status == 'running missing' and allow_legacy and slot == 'app':
                # Adopt the already-running original blue without recreating it.
                try:
                    self.dc('exec', '-T', slot, 'curl', '--fail', '--silent', '--show-error',
                            '--max-time', '5', '--output', '/dev/null',
                            'http://127.0.0.1:8081/actuator/health', capture=True)
                    break
                except subprocess.CalledProcessError:
                    if time.monotonic() >= deadline:
                        raise RuntimeError(f'{slot} legacy HTTP health did not become ready within '
                                           f'{self.health_timeout}s.') from None
                    time.sleep(2)
                    continue
            if status.endswith('missing') or status.split()[0] in ('exited', 'dead'):
                raise RuntimeError(f'{slot}: {status}; Docker HEALTHCHECK is required.')
            if time.monotonic() >= deadline:
                raise RuntimeError(f'{slot} did not become healthy within {self.health_timeout}s.')
            time.sleep(2)
        # Check that the API port responds too, without writing data or exposing its body.
        code = self.dc('exec', '-T', slot, 'curl', '--silent', '--show-error', '--max-time', '5',
                       '--output', '/dev/null', '--write-out', '%{http_code}',
                       'http://127.0.0.1:8080/', capture=True)
        if code not in ('200', '401', '403', '404'):
            raise RuntimeError(f'{slot}: unexpected API root HTTP status {code}.')

    def proxy(self, expected, probe_slot):
        # A successful reload command only sends HUP; verify the new workers separately.
        deadline = time.monotonic() + 15
        while True:
            try:
                headers = self.dc('exec', '-T', probe_slot, 'curl', '--fail', '--silent',
                                  '--show-error', '--max-time', '3', '-D', '-', '--output', '/dev/null',
                                  'http://nginx:8081/__deployment', capture=True)
                slots = [value.strip() for line in headers.splitlines()
                         for key, separator, value in [line.partition(':')]
                         if separator and key.strip().lower() == 'x-bunch-slot']
                if slots == [expected]:
                    return
            except subprocess.CalledProcessError:
                pass
            if time.monotonic() >= deadline:
                raise RuntimeError(f'Proxy did not confirm healthy {expected}.')
            time.sleep(1)

    def switch(self, old, candidate, restore_after_confirmation=True):
        confirmed = False
        try:
            self.write_active(candidate)
            self.dc('exec', '-T', 'nginx', 'nginx', '-t')
            self.dc('exec', '-T', 'nginx', 'nginx', '-s', 'reload')
            self.proxy(candidate, candidate)
            confirmed = True
            print(f'Active slot: {candidate}. Draining {old} for {DRAIN_SECONDS}s.', flush=True)
            deadline = time.monotonic() + DRAIN_SECONDS
            while time.monotonic() < deadline:
                self.proxy(candidate, candidate)
                time.sleep(min(2, max(0, deadline - time.monotonic())))
        except BaseException:
            if confirmed and not restore_after_confirmation:
                print(f'Keeping confirmed {candidate}; previous {old} was not verified healthy. '
                      'Both containers retained; inspect before continuing.', flush=True)
                raise
            print(f'Restoring proxy to {old}; keeping both containers for diagnosis.', flush=True)
            self.write_active(old)
            self.dc('exec', '-T', 'nginx', 'nginx', '-t')
            self.dc('exec', '-T', 'nginx', 'nginx', '-s', 'reload')
            self.proxy(old, candidate)
            raise
        self.dc('stop', old)
        print(f'Deployment complete: {candidate}; retained stopped {old} for rollback.', flush=True)

    def execute(self, action):
        self.state.mkdir(mode=0o700, exist_ok=True)
        with (self.state / 'deploy.lock').open('a') as lock:
            try:
                fcntl.flock(lock, fcntl.LOCK_EX | fcntl.LOCK_NB)
            except BlockingIOError:
                raise RuntimeError('Another deployment holds this environment lock.') from None
            # Optional monitoring must not create image-less services in app-only dev projects.
            services = self.run(*self.compose[:-2], 'config', '--services', capture=True).splitlines()
            if {'prometheus', 'alloy'}.issubset(services):
                self.compose += ['-f', str(ASSETS / 'monitoring.compose.yaml')]
            # Validate silently: rendered Compose includes secrets and must not be printed.
            self.dc('config', '--quiet')
            model = json.loads(self.dc('config', '--format', 'json', capture=True))
            if model['services']['app_green']['image'] != self.image:
                raise RuntimeError('The server app image must use ${APP_IMAGE}; expected the requested image.')
            if action == 'init':
                if self.active_file.exists():
                    raise RuntimeError('Already initialized; use deploy or rollback.')
                self.healthy('app', allow_legacy=True)
                self.write_active('app')
                try:
                    self.dc('up', '-d', '--no-deps', 'nginx')
                    self.proxy('app', 'app')
                except BaseException:
                    print('Init incomplete. Existing app was not changed; inspect nginx before retry.', flush=True)
                    raise
                print('Nginx ready. Change the Tunnel API service to http://nginx:8080 separately.')
                return
            old = self.active()
            if action == 'deploy':
                self.healthy(old, allow_legacy=True)
                self.proxy(old, old)
            candidate = next(slot for slot in SLOTS if slot != old)
            replace_candidate = action == 'deploy' or self.image != IMAGE
            if replace_candidate:
                self.dc('pull', candidate)
            # A previous interrupted drain may have left old workers using this slot.
            running = self.run('docker', 'inspect', '--format', '{{.State.Running}}',
                               self.container(candidate), capture=True) if self.dc(
                                   'ps', '-a', '-q', candidate, capture=True) else 'false'
            if running == 'true':
                print(f'Waiting {DRAIN_SECONDS}s before reusing running {candidate}.', flush=True)
                time.sleep(DRAIN_SECONDS)
            try:
                if replace_candidate:
                    self.dc('up', '-d', '--no-deps', '--pull', 'never', '--force-recreate',
                            '--wait', '--wait-timeout', str(self.health_timeout), candidate)
                else:
                    # Never recreate the previous container from a now-moved latest tag.
                    self.container(candidate)
                    self.dc('start', candidate)
                if replace_candidate:
                    self.healthy(candidate)
                else:
                    self.healthy(candidate, allow_legacy=True)
            except BaseException:
                # This slot receives no new requests; stop failed startup/worker side effects.
                self.dc('stop', candidate)
                raise
            self.switch(old, candidate, restore_after_confirmation=action == 'deploy')


def main():
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument('action', choices=('init', 'deploy', 'rollback'))
    parser.add_argument('--directory', type=Path, default=Path.cwd(), help='Existing server Compose directory')
    parser.add_argument('--health-timeout', type=int, default=180)
    parser.add_argument('--sha', help='Full published commit SHA to deploy or restore')
    args = parser.parse_args()
    if args.health_timeout < 1:
        parser.error('--health-timeout must be positive')
    image = None
    if args.sha is not None:
        if args.action not in ('deploy', 'rollback') or not re.fullmatch(r'[0-9a-f]{40}', args.sha):
            parser.error('--sha requires deploy or rollback and a full lowercase 40-character commit SHA')
        image = IMAGE.rsplit(':', 1)[0] + ':' + args.sha
    signal.signal(signal.SIGTERM, lambda *_: sys.exit(143))
    try:
        Deployment(args.directory, args.health_timeout, image=image).execute(args.action)
    except (RuntimeError, OSError, subprocess.CalledProcessError) as exc:
        # Captured command output is intentionally omitted: it can contain environment values.
        print(f'Deployment failed: {exc}', file=sys.stderr)
        return 1
    return 0


if __name__ == '__main__':
    sys.exit(main())

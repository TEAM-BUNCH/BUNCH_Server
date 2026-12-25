"""Exercise the CI-to-server deployment handoff without network or credentials."""
import json
import os
from pathlib import Path
import re
import shutil
import stat
import subprocess
import sys
import tarfile
import tempfile
import textwrap
import unittest

ROOT = Path(__file__).resolve().parents[3]
IMAGE = "ghcr.io/team-bunch/bunch_server:latest"
SCRIPT = ROOT / '.github/scripts/deploy_blue_green.sh'
RUNTIME_FILES = (
    'deploy/blue-green/deploy.py',
    'deploy/blue-green/compose.yaml',
    'deploy/blue-green/monitoring.compose.yaml',
    'deploy/blue-green/nginx/nginx.conf',
    'deploy/monitoring/config.alloy',
    'deploy/monitoring/prometheus.yaml',
)


def workflow_text():
    return (ROOT / '.github/workflows/ci.yml').read_text()


def workflow_job(name):
    workflow = workflow_text()
    marker = f'\n  {name}:\n'
    if marker not in workflow:
        raise AssertionError(f'Missing job {name!r}')
    after = workflow.split(marker, 1)[1]
    match = re.search(r'(?m)^  [a-zA-Z0-9_-]+:\n', after)
    return after[:match.start()] if match else after


def workflow_step(containing):
    """Find a step by executable/id rather than its editable display name."""
    matches = [step for step in re.split(r'(?m)^      - ', workflow_text())[1:]
               if containing in step]
    if len(matches) != 1:
        raise AssertionError(f'Expected one step containing {containing!r}, got {len(matches)}')
    return matches[0]


def workflow_field(step, name):
    match = re.search(r'(?m)^          ' + name + r': ([^\n]+)\n', step)
    if match is None:
        raise AssertionError(f'Missing {name} field')
    if match[1].strip() != '|':
        return match[1]
    lines = []
    for line in step[match.end():].splitlines():
        if line.strip() and not line.startswith('            '):
            break
        lines.append(line.strip())
    return '\n'.join(lines)


class ParallelBuildTest(unittest.TestCase):
    def test_build_waits_for_both_checks_and_propagates_failures(self):
        step = workflow_step('./gradlew build')
        self.assertIn("needs.changes.result != 'success' || needs.changes.outputs.monitoring != 'false'", step)
        script = textwrap.dedent(step.split('        run: |\n', 1)[1])
        for monitoring, gradle, grafana, blue_green in (
                ('false', 0, 1, 0), ('true', 0, 0, 0), ('true', 1, 0, 0),
                ('true', 0, 1, 0), ('false', 0, 0, 1), ('true', 1, 0, 1)):
            with self.subTest(case=(monitoring, gradle, grafana, blue_green)), tempfile.TemporaryDirectory() as tmp:
                root = Path(tmp)
                # Each side must observe the other starting before it can finish.
                for name, code in [('gradle', gradle), ('monitoring', grafana), ('blue-green', blue_green)]:
                    if name == 'gradle':
                        stub = root / 'gradlew'
                        here, other = 'gradle', 'smoke'
                    else:
                        stub = root / 'deploy' / name / 'smoke_test.py'
                        stub.parent.mkdir(parents=True)
                        here, other = 'smoke', 'gradle'
                    stub.write_text(textwrap.dedent(f"""\
                        #!/usr/bin/env python3
                        from pathlib import Path
                        import time
                        Path('{here}-start').touch()
                        deadline = time.monotonic() + 3
                        while not Path('{other}-start').exists():
                            if time.monotonic() > deadline:
                                raise SystemExit(124)
                            time.sleep(0.02)
                        Path('{name}').touch()
                        raise SystemExit({code})
                    """))
                    stub.chmod(0o755)
                result = subprocess.run(['bash', '-e', '-o', 'pipefail', '-c', script], cwd=root,
                                        env=dict(os.environ, CHECK_MONITORING=monitoring),
                                        capture_output=True, text=True, timeout=10)
                self.assertTrue((root / 'gradle').exists(), result.stderr)
                self.assertEqual((root / 'monitoring').exists(), monitoring == 'true')
                self.assertEqual((root / 'blue-green').exists(), not (monitoring == 'true' and grafana))
                self.assertEqual(result.returncode, gradle or (monitoring == 'true' and grafana) or blue_green)


class LatestImageTest(unittest.TestCase):
    def test_app_publish_keeps_latest_and_sha_tag_and_revision(self):
        step = workflow_step('id: publish')
        self.assertIn('uses: docker/build-push-action@v6', step)
        self.assertIn('push: true', step)
        self.assertEqual({IMAGE, IMAGE.removesuffix('latest') + '${{ github.sha }}'},
                         set(workflow_field(step, 'tags').splitlines()))
        self.assertIn('org.opencontainers.image.revision=${{ github.sha }}',
                      workflow_field(step, 'labels').splitlines())
        self.assertIn("github.event_name == 'push'", step)
        self.assertIn("github.ref == 'refs/heads/main'", step)
        self.assertIn("github.ref == 'refs/heads/dev'", step)
        self.assertIn("needs.changes.outputs.app == 'true'", step)
        self.assertNotIn('needs.changes.outputs.deployment', step)

    def test_only_dev_and_main_app_pushes_authenticate_and_publish(self):
        for step in (workflow_step('id: publish'), workflow_step('uses: docker/login-action@v3')):
            condition = re.search(r'(?m)^        if: (.+)$', step)[1]
            condition = condition.removeprefix('${{').removesuffix('}}').strip()
            for event, ref, app, expected in (
                    ('push', 'dev', 'true', True),
                    ('push', 'main', 'true', True),
                    ('pull_request', 'dev', 'true', False),
                    ('pull_request', 'main', 'true', False),
                    ('push', 'feature', 'true', False),
                    ('push', 'dev', 'false', False),
                    ('push', 'main', 'false', False)):
                with self.subTest(step=step.splitlines()[0], event=event, ref=ref, app=app):
                    expression = condition
                    values = {'github.event_name': event, 'github.ref': 'refs/heads/' + ref,
                              'needs.changes.result': 'success', 'needs.changes.outputs.app': app}
                    for key, value in values.items():
                        expression = expression.replace(key, repr(value))
                    result = subprocess.run(
                        [shutil.which('bash'), '-c', '[[ ' + expression + ' ]]'],
                        cwd=ROOT, text=True, capture_output=True, timeout=5)
                    self.assertIn(result.returncode, (0, 1), result.stderr)
                    self.assertEqual(expected, result.returncode == 0, condition)

    def test_deploy_job_runs_in_environment_with_tailscale_ssh_and_least_privilege(self):
        build_job = workflow_job('build')
        self.assertIn("published: ${{ steps.publish.outcome == 'success' }}", build_job)
        self.assertNotIn('deploy_blue_green.sh', build_job)
        self.assertIn('bash deploy/validate_compose.sh', build_job)

        deploy_job = workflow_job('deploy')
        self.assertIn('needs: [changes, build]', deploy_job)
        self.assertIn("needs.build.outputs.published == 'true'", deploy_job)
        self.assertIn("github.event_name == 'push'", deploy_job)
        self.assertIn("github.ref == 'refs/heads/dev'", deploy_job)
        self.assertIn("github.ref == 'refs/heads/main'", deploy_job)
        self.assertIn('contents: read', deploy_job)
        self.assertIn('packages: read', deploy_job)
        self.assertNotIn('packages: write', deploy_job)
        self.assertIn("name: ${{ github.ref == 'refs/heads/main' && 'prod' || 'dev' }}", deploy_job)

        ts_step = workflow_step('uses: tailscale/github-action@v4')
        self.assertIn('oauth-client-id: ${{ secrets.TS_OAUTH_CLIENT_ID }}', ts_step)
        self.assertIn('oauth-secret: ${{ secrets.TS_OAUTH_SECRET }}', ts_step)
        self.assertIn("tags: ${{ github.ref == 'refs/heads/main' && 'tag:bunch-ci-prod' || 'tag:bunch-ci-dev' }}", ts_step)
        self.assertIn('ping: ${{ secrets.SSH_HOST }}', ts_step)

        deploy_step = workflow_step('bash .github/scripts/deploy_blue_green.sh')
        self.assertIn('APP_IMAGE: ' + IMAGE.removesuffix('latest') + '${{ github.sha }}', deploy_step)
        for name in ('SSH_HOST', 'SSH_USER', 'SSH_PRIVATE_KEY', 'SSH_KNOWN_HOSTS'):
            self.assertIn(name + ': ${{ secrets.' + name + ' }}', deploy_step)
        self.assertIn("SSH_PORT: ${{ vars.SSH_PORT || '22' }}", deploy_step)
        self.assertIn("docker pull '$APP_IMAGE'", SCRIPT.read_text())
        self.assertNotIn('docker image inspect', SCRIPT.read_text())

    def test_password_auth_and_accept_new_are_completely_removed(self):
        for content in (workflow_text(), SCRIPT.read_text()):
            self.assertNotIn('sshpass', content)
            self.assertNotIn('SSH_PASSWORD', content)
            self.assertNotIn('accept-new', content)

    def test_build_includes_deployment_only_changes(self):
        workflow = workflow_text()
        build = workflow.split('\n  build:\n', 1)[1].split('\n    runs-on:', 1)[0]
        self.assertIn("needs.changes.outputs.deployment != 'false'", build)
        self.assertIn('deployment: ${{ steps.paths.outputs.deployment }}', workflow)


class ChangeDetectionTest(unittest.TestCase):
    def setUp(self):
        temporary = tempfile.TemporaryDirectory(prefix='bunch-ci-paths-')
        self.addCleanup(temporary.cleanup)
        self.directory = Path(temporary.name)
        self.repo = self.directory / 'repo'
        self.repo.mkdir()
        self.git('init', '--quiet')
        (self.repo / 'fixture').write_text('base\n')
        self.commit()

    def git(self, *args):
        return subprocess.check_output(
            [shutil.which('git'), '-C', str(self.repo), *args],
            cwd=ROOT, text=True, stderr=subprocess.PIPE)

    def commit(self):
        self.git('add', '--force', '.')
        self.git('-c', 'user.name=Fixture', '-c', 'user.email=fixture@example.invalid',
                 '-c', 'core.hooksPath=/dev/null', 'commit', '--quiet', '-m', 'Fixture change')
        return self.git('rev-parse', 'HEAD').strip()

    def classify(self, paths, event='push', initial_push=False):
        base = self.git('rev-parse', 'HEAD').strip()
        for name in paths:
            path = self.repo / name
            path.parent.mkdir(parents=True, exist_ok=True)
            with path.open('a') as stream:
                stream.write('changed\n')
        head = self.commit()
        step = workflow_step('id: paths')
        lines = []
        for line in step.split('        run: |\n', 1)[1].splitlines():
            if line.strip() and not line.startswith('          '):
                break
            lines.append(line)
        block = textwrap.dedent('\n'.join(lines))
        output = self.directory / 'outputs'
        output.write_text('')
        # Run from the isolated checkout, then explicitly cd only into this
        # test's own temporary Git fixture for the actual diff implementation.
        env = dict(os.environ, BASE='0' * 40 if initial_push else base,
                   HEAD=head, EVENT_NAME=event, GITHUB_OUTPUT=str(output),
                   FIXTURE_REPO=str(self.repo), TMPDIR=str(self.directory))
        result = subprocess.run([shutil.which('bash'), '-c', 'cd "$FIXTURE_REPO"\n' + block],
                                cwd=ROOT, env=env, capture_output=True, text=True, timeout=10)
        self.assertEqual(0, result.returncode, result.stderr)
        return dict(line.split('=', 1) for line in output.read_text().splitlines())

    def test_changed_paths_select_only_required_jobs(self):
        all_false = dict(app='false', monitoring='false', deployment='false')
        cases = [
            (['docs/deployment.md'], all_false),
            (['deploy/blue-green/README.md'], all_false),
            (['deploy/monitoring/README.md'], all_false),
            (['src/README.md'], all_false),
            (['deploy/blue-green/deploy.py'], dict(all_false, deployment='true')),
            (['deploy/blue-green/compose.yaml'], dict(all_false, deployment='true')),
            (['deploy/blue-green/monitoring.compose.yaml'], dict(all_false, deployment='true')),
            (['deploy/blue-green/nginx/nginx.conf'], dict(all_false, deployment='true')),
            (['deploy/blue-green/test_deploy.py'], dict(all_false, deployment='true')),
            (['deploy/db/compose.yaml'], dict(all_false, deployment='true')),
            (['deploy/db/.env.example'], dict(all_false, deployment='true')),
            (['deploy/db/pg_hba.conf.example'], dict(all_false, deployment='true')),
            (['deploy/dev/compose.yaml'], dict(all_false, deployment='true')),
            (['deploy/dev/.env.example'], dict(all_false, deployment='true')),
            (['deploy/validate_compose.sh'], dict(all_false, deployment='true')),
            (['.github/scripts/deploy_blue_green.sh'], dict(all_false, deployment='true')),
            (['.github/scripts/tests/test_deploy_image.py'], dict(all_false, deployment='true')),
            (['src/main/kotlin/com/bunch/Example.kt'], dict(all_false, app='true')),
            (['Dockerfile'], dict(all_false, app='true')),
            (['deploy/monitoring/config.alloy'], dict(all_false, monitoring='true')),
            (['deploy/monitoring/prometheus.yaml'], dict(all_false, monitoring='true')),
            (['.github/workflows/ci.yml'], dict.fromkeys(all_false, 'true')),
            (['deploy/compose.yaml'], dict.fromkeys(all_false, 'true')),
            (['deploy/.env.example'], dict.fromkeys(all_false, 'true')),
        ]
        for paths, expected in cases:
            with self.subTest(paths=paths):
                self.assertEqual(expected, self.classify(paths))

    def test_combined_changes_keep_each_relevant_job(self):
        self.assertEqual(dict(app='true', monitoring='true', deployment='true'),
                         self.classify(['Dockerfile', 'deploy/blue-green/deploy.py',
                                        'deploy/monitoring/config.alloy']))

    def test_pull_request_diff_runs_the_same_path_classifier(self):
        self.assertEqual(dict(app='false', monitoring='false', deployment='true'),
                         self.classify(['deploy/blue-green/deploy.py'], event='pull_request'))

    def test_initial_push_requires_all_jobs(self):
        self.assertEqual(dict(app='true', monitoring='true', deployment='true'),
                         self.classify(['docs/README.md'], initial_push=True))


# Use the real interpreter directly, including for the python3 fake. Git archives
# an actual temporary commit; SSH runs the unmodified remote body in a fake HOME.
FAKE_COMMAND = r'''
import json
import os
from pathlib import Path
import shutil
import stat
import subprocess
import sys
import tarfile

name = Path(sys.argv[0]).name
args = sys.argv[1:]
home = Path(os.environ['REMOTE_HOME'])
failure = os.environ.get('FAIL_STAGE', '')

def record(event, **details):
    with open(os.environ['EVENT_LOG'], 'a') as stream:
        stream.write(json.dumps({'event': event, **details}) + '\n')

def assert_ssh_auth_options(argv):
    assert '-i' in argv, argv
    key_path = Path(argv[argv.index('-i') + 1])
    assert key_path.is_file(), key_path
    assert stat.S_IMODE(key_path.stat().st_mode) == 0o600, oct(key_path.stat().st_mode)
    key_text = key_path.read_text()
    assert key_text.endswith('\n'), key_text
    assert key_text == os.environ['SSH_PRIVATE_KEY'].rstrip('\n') + '\n'

    options = [argv[i + 1] for i, token in enumerate(argv) if token == '-o' and i + 1 < len(argv)]
    for required in (
        'IdentitiesOnly=yes',
        'BatchMode=yes',
        'PasswordAuthentication=no',
        'KbdInteractiveAuthentication=no',
        'StrictHostKeyChecking=yes',
        'ConnectTimeout=15',
    ):
        assert required in options, options
    known_hosts_opt = next((opt for opt in options if opt.startswith('UserKnownHostsFile=')), None)
    assert known_hosts_opt is not None, options
    known_hosts_path = Path(known_hosts_opt.split('=', 1)[1])
    assert known_hosts_path.is_file(), known_hosts_path
    assert known_hosts_path.read_text() == os.environ['SSH_KNOWN_HOSTS'].rstrip('\n') + '\n'

if name == 'git':
    assert args[:1] == ['archive'], args
    os.execv(os.environ['REAL_GIT'],
             [os.environ['REAL_GIT'], '-C', os.environ['FIXTURE_REPO'], *args])
elif name == 'scp':
    assert_ssh_auth_options(args)
    assert args[args.index('-P') + 1] == os.environ['SSH_PORT'], args
    record('upload')
    if failure == 'upload':
        sys.exit(31)
    source, destination = args[-2:]
    assert destination.startswith('fixture@100.64.0.10:'), destination
    with tarfile.open(source) as archive:
        members = archive.getnames()
        files = {member.name for member in archive.getmembers() if not member.isdir()}
        assert files == set(json.loads(os.environ['RUNTIME_CONTENTS'])), members
    shutil.copyfile(source, home / destination.split(':', 1)[1])
elif name == 'ssh':
    assert_ssh_auth_options(args)
    assert args[args.index('-p') + 1] == os.environ['SSH_PORT'], args
    assert args[-2] == 'fixture@100.64.0.10', args
    record('ssh')
    env = dict(os.environ, HOME=str(home))
    result = subprocess.run([os.environ['REAL_BASH'], '-c', args[-1]], env=env)
    sys.exit(result.returncode)
elif name == 'docker':
    config = Path(os.environ['DOCKER_CONFIG'])
    assert config.is_dir(), config
    if args[:1] == ['login']:
        assert args == ['login', 'ghcr.io', '-u', 'fixture-bot', '--password-stdin'], args
        assert sys.stdin.read() == 'fixture-ghcr-token'
        record('login', config=str(config))
        if failure == 'login':
            sys.exit(32)
        (config / 'config.json').write_text('fixture authenticated session')
    elif args[:1] == ['pull']:
        expected_image = 'ghcr.io/team-bunch/bunch_server:' + os.environ['GITHUB_SHA']
        assert args == ['pull', expected_image], args
        assert (config / 'config.json').read_text() == 'fixture authenticated session'
        record('pull', config=str(config))
        if failure == 'pull':
            sys.exit(33)
    else:
        raise AssertionError('Unexpected app operation: ' + repr(args))
elif name == 'python3':
    release = home / 'bunch-deploy/releases' / os.environ['GITHUB_SHA']
    target = home / ('dev' if os.environ['GITHUB_REF_NAME'] == 'dev' else 'prod')
    assert args == [str(release / 'deploy/blue-green/deploy.py'),
                    'deploy', '--sha', os.environ['GITHUB_SHA'], '--directory', str(target)], args
    expected = json.loads(os.environ['RUNTIME_CONTENTS'])
    assert {str(p.relative_to(release)) for p in release.rglob('*') if p.is_file()} == set(expected)
    for name, content in expected.items():
        assert (release / name).read_text() == content, name
    config = Path(os.environ['DOCKER_CONFIG'])
    assert (config / 'config.json').read_text() == 'fixture authenticated session'
    record('deploy', config=str(config), argv=args)
    if failure == 'deploy':
        sys.exit(34)
else:
    raise AssertionError('Unexpected fake command: ' + name)
'''


class DeploymentHandoffTest(unittest.TestCase):
    def setUp(self):
        self.temporary = tempfile.TemporaryDirectory(prefix='bunch-ci-deploy-')
        self.addCleanup(self.temporary.cleanup)
        self.directory = Path(self.temporary.name)
        self.remote = self.directory / 'remote'
        self.prod = self.remote / 'prod'
        self.dev = self.remote / 'dev'
        for role in (self.prod, self.dev):
            (role / '.blue-green').mkdir(parents=True)
            (role / 'compose.yaml').write_text(f'existing {role.name} compose\n')
            (role / '.env').write_text(f'EXISTING_SERVER_SETTING=preserve-{role.name}\n')
            (role / '.blue-green/active.conf').write_text(f'existing {role.name} active app\n')
            (role / '.blue-green/tunnel-ready').write_text('routing verified\n')
        self.original_server_files = self.server_files()
        self.tmp = self.directory / 'tmp'
        self.tmp.mkdir()
        self.log = self.directory / 'events.jsonl'

        self.repo = self.directory / 'repo'
        self.contents = {name: f'committed {name}\n' for name in RUNTIME_FILES}
        for name, content in self.contents.items():
            path = self.repo / name
            path.parent.mkdir(parents=True, exist_ok=True)
            path.write_text(content)
        for name in ('.env', 'deploy/.env', 'deploy/blue-green/.env',
                     'deploy/blue-green/.blue-green/active.conf',
                     'deploy/blue-green/README.md', 'deploy/blue-green/test_deploy.py',
                     'deploy/blue-green/smoke_test.py', 'deploy/monitoring/README.md',
                     'deploy/monitoring/smoke_test.py', 'docs/deployment.md'):
            path = self.repo / name
            path.parent.mkdir(parents=True, exist_ok=True)
            path.write_text('DO_NOT_ARCHIVE=fixture\n')
        real_git = shutil.which('git')
        self.git(real_git, 'init', '--quiet')
        self.git(real_git, 'add', '--force', '.')
        self.git(real_git, '-c', 'user.name=Fixture', '-c', 'user.email=fixture@example.invalid',
                 '-c', 'core.hooksPath=/dev/null', 'commit', '--quiet', '-m', 'Fixture assets')
        sha = self.git(real_git, 'rev-parse', 'HEAD').strip()
        # Both HEAD and the working tree differ from the published commit, so
        # accidentally archiving either instead of GITHUB_SHA is observable.
        for name in self.contents:
            (self.repo / name).write_text('newer committed wrong asset\n')
        self.git(real_git, 'add', '.')
        self.git(real_git, '-c', 'user.name=Fixture', '-c', 'user.email=fixture@example.invalid',
                 '-c', 'core.hooksPath=/dev/null', 'commit', '--quiet', '-m', 'Newer assets')
        for name in self.contents:
            (self.repo / name).write_text('uncommitted wrong asset\n')

        commands = self.directory / 'bin'
        commands.mkdir()
        for name in ('git', 'scp', 'ssh', 'docker', 'python3'):
            command = commands / name
            command.write_text(f'#!{sys.executable}\n' + textwrap.dedent(FAKE_COMMAND))
            command.chmod(0o755)
        self.env = dict(os.environ, PATH=str(commands) + os.pathsep + os.defpath,
                        TMPDIR=str(self.tmp), REMOTE_HOME=str(self.remote),
                        EVENT_LOG=str(self.log), FIXTURE_REPO=str(self.repo),
                        RUNTIME_CONTENTS=json.dumps(self.contents),
                        REAL_GIT=real_git, REAL_BASH=shutil.which('bash'),
                        APP_IMAGE=IMAGE.removesuffix('latest') + sha,
                        GITHUB_REF_NAME='main', SSH_HOST='100.64.0.10', SSH_USER='fixture',
                        SSH_PRIVATE_KEY='-----BEGIN OPENSSH PRIVATE KEY-----\nfixture-private-key-body\n-----END OPENSSH PRIVATE KEY-----',
                        SSH_KNOWN_HOSTS='100.64.0.10 ssh-ed25519 AAAAC3NzaC1lZDI1NTE5AAAAIFixtureHostKey',
                        SSH_PORT='2222',
                        GITHUB_TOKEN='fixture-ghcr-token', GITHUB_ACTOR='fixture-bot',
                        GITHUB_SHA=sha, GITHUB_RUN_ID='12345', GITHUB_RUN_ATTEMPT='2',
                        FAIL_STAGE='')

    def git(self, executable, *args):
        return subprocess.check_output([executable, '-C', str(self.repo), *args],
                                       cwd=ROOT, text=True, stderr=subprocess.PIPE)

    def server_files(self):
        return {str(path.relative_to(self.remote)): path.read_bytes()
                for role in (self.prod, self.dev)
                for path in role.rglob('*') if path.is_file()}

    def run_handoff(self, failure=''):
        self.log.write_text('')
        result = subprocess.run([self.env['REAL_BASH'], str(SCRIPT)], cwd=ROOT,
                                env=dict(self.env, FAIL_STAGE=failure),
                                text=True, capture_output=True, timeout=20)
        events = ([json.loads(line) for line in self.log.read_text().splitlines()]
                  if self.log.exists() else [])
        # Failure paths must remove temporary key/known_hosts, uploaded archives and Docker credentials.
        self.assertEqual([], list(self.tmp.iterdir()), result.stderr)
        self.assertEqual([], list(self.remote.glob('.bunch-blue-green-*.tar.gz')))
        self.assertEqual(self.original_server_files, self.server_files())
        for event in events:
            if 'config' in event:
                self.assertFalse(Path(event['config']).exists())
        self.assertNotIn(self.env['GITHUB_TOKEN'], result.stdout + result.stderr)
        self.assertNotIn('fixture-private-key-body', result.stdout + result.stderr)
        return result, events

    def test_main_deploys_committed_sha_after_pull_and_preserves_dev(self):
        result, events = self.run_handoff()
        self.assertEqual(0, result.returncode, result.stderr)
        self.assertEqual(['upload', 'ssh', 'login', 'pull', 'deploy'],
                         [event['event'] for event in events])
        self.assertEqual(1, len({event['config'] for event in events if 'config' in event}))
        release = self.remote / 'bunch-deploy/releases' / self.env['GITHUB_SHA']
        self.assertEqual(set(RUNTIME_FILES),
                         {str(path.relative_to(release)) for path in release.rglob('*')
                          if path.is_file()})
        for name, content in self.contents.items():
            self.assertEqual(content, (release / name).read_text())

    def test_dev_deploys_committed_sha_to_dev_and_preserves_prod(self):
        self.env['GITHUB_REF_NAME'] = 'dev'
        result, events = self.run_handoff()
        self.assertEqual(0, result.returncode, result.stderr)
        self.assertEqual(['upload', 'ssh', 'login', 'pull', 'deploy'],
                         [event['event'] for event in events])
        self.assertEqual(['deploy', '--sha', self.env['GITHUB_SHA'],
                          '--directory', str(self.dev)], events[-1]['argv'][1:])

    def test_invalid_ref_is_rejected_before_upload(self):
        for ref in ('feature', 'prod', 'refs/heads/dev', '', '../prod', 'dev; echo unexpected'):
            with self.subTest(ref=ref):
                self.env['GITHUB_REF_NAME'] = ref
                result, events = self.run_handoff()
                self.assertNotEqual(0, result.returncode)
                self.assertEqual([], events)
                self.assertFalse((self.remote / 'bunch-deploy').exists())

    def test_invalid_ssh_inputs_are_rejected_before_upload(self):
        invalid_cases = [
            ('SSH_HOST', '-oProxyCommand=bad'),
            ('SSH_HOST', 'host with space'),
            ('SSH_USER', 'user name'),
            ('SSH_USER', '-bad'),
            ('SSH_PORT', '0'),
            ('SSH_PORT', '70000'),
            ('SSH_PORT', 'abc'),
            ('SSH_PRIVATE_KEY', '   \n\t '),
            ('SSH_KNOWN_HOSTS', '   \n '),
        ]
        for key, value in invalid_cases:
            with self.subTest(key=key, value=value):
                original = self.env[key]
                try:
                    self.env[key] = value
                    result, events = self.run_handoff()
                    self.assertNotEqual(0, result.returncode)
                    self.assertEqual([], events)
                    self.assertFalse((self.remote / 'bunch-deploy').exists())
                finally:
                    self.env[key] = original

    def test_image_not_matching_commit_is_rejected_before_upload(self):
        for tag in ('latest', '0' * 40):
            with self.subTest(tag=tag):
                self.env['APP_IMAGE'] = IMAGE.removesuffix('latest') + tag
                result, events = self.run_handoff()
                self.assertNotEqual(0, result.returncode)
                self.assertEqual([], events)
                self.assertFalse((self.remote / 'bunch-deploy').exists())

    def test_failed_upload_never_opens_auth_session_or_deploys(self):
        result, events = self.run_handoff('upload')
        self.assertEqual(31, result.returncode, result.stderr)
        self.assertEqual(['upload'], [event['event'] for event in events])

    def test_failed_login_never_pulls_or_deploys(self):
        result, events = self.run_handoff('login')
        self.assertEqual(32, result.returncode, result.stderr)
        self.assertEqual(['upload', 'ssh', 'login'], [event['event'] for event in events])

    def test_failed_pull_never_deploys(self):
        result, events = self.run_handoff('pull')
        self.assertEqual(33, result.returncode, result.stderr)
        self.assertEqual(['upload', 'ssh', 'login', 'pull'],
                         [event['event'] for event in events])

    def test_missing_initialization_fails_before_any_app_operation(self):
        (self.prod / '.blue-green/active.conf').unlink()
        self.original_server_files = self.server_files()
        result, events = self.run_handoff()
        self.assertNotEqual(0, result.returncode)
        self.assertIn('Blue-green setup is missing', result.stderr)
        self.assertEqual(['upload', 'ssh'], [event['event'] for event in events])
        self.assertFalse((self.remote / 'bunch-deploy').exists())

    def test_deploy_failure_is_propagated_and_credentials_are_removed(self):
        result, events = self.run_handoff('deploy')
        self.assertEqual(34, result.returncode, result.stderr)
        self.assertEqual(['upload', 'ssh', 'login', 'pull', 'deploy'],
                         [event['event'] for event in events])

    def test_missing_tunnel_confirmation_fails_before_any_app_operation(self):
        (self.prod / '.blue-green/tunnel-ready').unlink()
        self.original_server_files = self.server_files()
        result, events = self.run_handoff()
        self.assertNotEqual(0, result.returncode)
        self.assertIn('API Tunnel routing is not confirmed', result.stderr)
        self.assertEqual(['upload', 'ssh'], [event['event'] for event in events])
        self.assertFalse((self.remote / 'bunch-deploy').exists())


if __name__ == '__main__':
    unittest.main()

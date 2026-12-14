"""Behavior tests; no Docker daemon or server environment is accessed."""
import fcntl
import importlib.util
import json
from pathlib import Path
import subprocess
import tempfile
import unittest
from unittest.mock import Mock, call, patch


SPEC = importlib.util.spec_from_file_location('blue_green_deploy', Path(__file__).with_name('deploy.py'))
deploy = importlib.util.module_from_spec(SPEC)
SPEC.loader.exec_module(deploy)
SHA = '0123456789abcdef0123456789abcdef01234567'
SHA_IMAGE = deploy.IMAGE.rsplit(':', 1)[0] + ':' + SHA


class DeploymentTest(unittest.TestCase):
    def setUp(self):
        directory = tempfile.TemporaryDirectory(prefix='bunch-deploy-unit-')
        self.addCleanup(directory.cleanup)
        self.deployment = deploy.Deployment(Path(directory.name), health_timeout=1)
        self.deployment.state.mkdir()
        self.deployment.write_active('app')
        self.events = []
        self.model = {'services': {'app': {'image': deploy.IMAGE},
                                   'app_green': {'image': deploy.IMAGE},
                                   'postgres': {'image': 'postgres:16'},
                                   'redis': {'image': 'redis:7'}}}

        def dc(*args, capture=False):
            self.events.append(args)
            if args == ('config', '--format', 'json'):
                return json.dumps(self.model)
            if args[:3] == ('ps', '-a', '-q'):
                return args[-1] + '-existing'
            return ''

        self.deployment.dc = Mock(side_effect=dc)
        self.deployment.run = Mock(return_value='false')
        self.deployment.healthy = Mock()
        self.deployment.proxy = Mock()
        self.now = 0
        patch.object(deploy.time, 'monotonic', side_effect=lambda: self.now).start()
        self.sleep = patch.object(deploy.time, 'sleep', side_effect=self.advance_clock).start()
        self.addCleanup(patch.stopall)

    def advance_clock(self, seconds):
        self.events.append(('sleep', seconds))
        self.now += seconds

    def test_failed_candidate_stops_only_candidate_and_keeps_active_configuration(self):
        original = self.deployment.active_file.read_bytes()
        self.deployment.healthy.side_effect = [None, RuntimeError('candidate unhealthy')]
        with self.assertRaisesRegex(RuntimeError, 'candidate unhealthy'):
            self.deployment.execute('deploy')
        self.assertEqual(self.deployment.active_file.read_bytes(), original)
        self.deployment.dc.assert_any_call('stop', 'app_green')
        self.assertNotIn(('stop', 'app'), self.events)
        self.assertFalse(any('reload' in event for event in self.events))
        self.deployment.proxy.assert_called_once_with('app', 'app')

    def test_compose_wait_failure_stops_inactive_candidate_and_keeps_old_serving(self):
        original = self.deployment.active_file.read_bytes()
        original_dc = self.deployment.dc.side_effect

        def dc(*args, capture=False):
            result = original_dc(*args, capture=capture)
            if args[0] == 'up' and '--wait' in args:
                raise subprocess.CalledProcessError(1, args)
            return result

        self.deployment.dc.side_effect = dc
        with self.assertRaises(subprocess.CalledProcessError):
            self.deployment.execute('deploy')
        self.assertEqual(self.deployment.active_file.read_bytes(), original)
        mutations = [event for event in self.events if event[0] in ('pull', 'up', 'start', 'stop')]
        self.assertEqual([event[-1] for event in mutations], ['app_green', 'app_green', 'app_green'])
        self.assertEqual(mutations[-1], ('stop', 'app_green'))
        self.deployment.healthy.assert_called_once_with('app', allow_legacy=True)
        self.deployment.proxy.assert_called_once_with('app', 'app')
        self.assertFalse(any('reload' in event for event in self.events))

    def test_sha_deploy_and_rollback_pull_and_wait_only_inactive_slot_using_requested_image(self):
        selected = deploy.Deployment(self.deployment.directory, health_timeout=17, image=SHA_IMAGE)
        for method in ('dc', 'run', 'healthy', 'proxy'):
            setattr(selected, method, getattr(self.deployment, method))
        self.deployment = selected
        self.model['services']['app_green']['image'] = SHA_IMAGE
        self.assertEqual(selected.image, SHA_IMAGE)
        self.assertEqual(selected.env['APP_IMAGE'], SHA_IMAGE)
        for action, active, candidate in (('deploy', 'app', 'app_green'),
                                          ('deploy', 'app_green', 'app'),
                                          ('rollback', 'app', 'app_green'),
                                          ('rollback', 'app_green', 'app')):
            with self.subTest(action=action, active=active):
                selected.write_active(active)
                self.events.clear()
                selected.healthy.reset_mock()
                selected.execute(action)
                self.assertEqual(selected.active(), candidate)
                mutations = [event for event in self.events if event[0] in ('pull', 'up', 'start', 'stop')]
                self.assertEqual(mutations,
                                 [('pull', candidate),
                                  ('up', '-d', '--no-deps', '--pull', 'never', '--force-recreate',
                                   '--wait', '--wait-timeout', '17', candidate),
                                  ('stop', active)])
                expected_health = ([call(active, allow_legacy=True), call(candidate)]
                                   if action == 'deploy' else [call(candidate)])
                self.assertEqual(selected.healthy.call_args_list, expected_health)

    def test_requested_sha_image_gate_rejects_latest_even_when_it_is_default_image(self):
        selected = deploy.Deployment(self.deployment.directory, image=SHA_IMAGE)
        selected.dc = self.deployment.dc
        selected.run = self.deployment.run
        with self.assertRaisesRegex(RuntimeError, 'APP_IMAGE'):
            selected.execute('rollback')
        self.assertEqual(self.events, [('config', '--quiet'), ('config', '--format', 'json')])

    def test_switch_configuration_or_reload_failure_restores_previous_slot(self):
        for failing_command in ('-t', 'reload'):
            with self.subTest(command=failing_command):
                self.deployment.write_active('app')
                self.events.clear()
                failed = False

                def dc(*args, capture=False):
                    nonlocal failed
                    self.events.append(args)
                    if args[-1] == failing_command and not failed:
                        failed = True
                        raise subprocess.CalledProcessError(1, args)
                    return ''

                self.deployment.dc.side_effect = dc
                with self.assertRaises(subprocess.CalledProcessError):
                    self.deployment.switch('app', 'app_green')
                self.assertEqual(self.deployment.active(), 'app')
                self.deployment.proxy.assert_called_with('app', 'app_green')
                self.assertNotIn(('stop', 'app'), self.events)
                self.assertNotIn(('stop', 'app_green'), self.events)
                self.assertEqual(self.events[-1], ('exec', '-T', 'nginx', 'nginx', '-s', 'reload'))

    def test_failed_proxy_confirmation_restores_and_reconfirms_previous_slot(self):
        self.deployment.proxy.side_effect = [RuntimeError('new workers failed'), None]
        with self.assertRaisesRegex(RuntimeError, 'new workers failed'):
            self.deployment.switch('app', 'app_green')
        self.assertEqual(self.deployment.active(), 'app')
        self.assertEqual(self.deployment.proxy.call_args_list,
                         [call('app_green', 'app_green'), call('app', 'app_green')])
        self.assertFalse(any(event[0] == 'stop' for event in self.events))

    def test_drain_failure_or_interrupt_restores_previous_slot_without_stopping_it(self):
        for error in (RuntimeError('failed during drain'), KeyboardInterrupt()):
            with self.subTest(error=type(error).__name__):
                self.deployment.write_active('app')
                self.events.clear()
                self.deployment.proxy.reset_mock()
                self.deployment.proxy.side_effect = [None, error, None]
                with self.assertRaises(type(error)):
                    self.deployment.switch('app', 'app_green')
                self.assertEqual(self.deployment.active(), 'app')
                self.assertEqual(self.deployment.proxy.call_args_list,
                                 [call('app_green', 'app_green'), call('app_green', 'app_green'),
                                  call('app', 'app_green')])
                self.assertFalse(any(event[0] == 'stop' for event in self.events))

    def test_valid_candidate_image_in_json_model_accepts_database_and_redis_images(self):
        self.assertEqual(self.model['services']['postgres']['image'], 'postgres:16')
        self.assertEqual(self.model['services']['redis']['image'], 'redis:7')
        self.deployment.execute('deploy')
        self.assertEqual(self.deployment.active(), 'app_green')
        self.deployment.dc.assert_any_call('config', '--format', 'json', capture=True)
        self.assertIn(('pull', 'app_green'), self.events)
        self.assertFalse(any('--images' in event for event in self.events))

    def test_deploy_accepts_separated_app_compose_without_database_or_redis_services(self):
        self.model = {'services': {'app': {'image': deploy.IMAGE},
                                   'app_green': {'image': deploy.IMAGE}}}
        self.deployment.execute('deploy')
        self.assertEqual(self.deployment.active(), 'app_green')
        self.deployment.dc.assert_any_call('config', '--format', 'json', capture=True)
        self.assertIn(('pull', 'app_green'), self.events)

    def test_wrong_candidate_image_is_rejected_even_with_latest_on_other_services(self):
        self.model['services']['app_green']['image'] = 'wrong:latest'
        self.assertEqual(self.model['services']['app']['image'], deploy.IMAGE)
        for action in ('init', 'deploy', 'rollback'):
            with self.subTest(action=action):
                self.deployment.dc.reset_mock()
                with self.assertRaisesRegex(RuntimeError, 'APP_IMAGE'):
                    self.deployment.execute(action)
                self.assertEqual(self.deployment.dc.call_args_list,
                                 [call('config', '--quiet'), call('config', '--format', 'json', capture=True)])
        self.deployment.healthy.assert_not_called()

    def test_rollback_keeps_confirmed_recovery_when_drain_fails_or_is_interrupted(self):
        for error in (RuntimeError('failed during drain'), KeyboardInterrupt()):
            with self.subTest(error=type(error).__name__):
                self.deployment.write_active('app')
                self.events.clear()
                self.deployment.proxy.reset_mock()
                self.deployment.proxy.side_effect = [None, error]
                with self.assertRaises(type(error)):
                    self.deployment.switch('app', 'app_green', restore_after_confirmation=False)
                self.assertEqual(self.deployment.active(), 'app_green')
                self.assertEqual(self.events,
                                 [('exec', '-T', 'nginx', 'nginx', '-t'),
                                  ('exec', '-T', 'nginx', 'nginx', '-s', 'reload')])
                self.assertEqual(self.deployment.proxy.call_args_list,
                                 [call('app_green', 'app_green'), call('app_green', 'app_green')])

    def test_deploy_recreates_only_inactive_slot_and_drains_before_stopping_old(self):
        for active, candidate in (('app', 'app_green'), ('app_green', 'app')):
            with self.subTest(active=active):
                self.deployment.write_active(active)
                self.events.clear()
                self.deployment.healthy.reset_mock()
                self.sleep.reset_mock()
                self.sleep.side_effect = self.advance_clock
                self.deployment.execute('deploy')
                self.assertEqual(self.deployment.healthy.call_args_list,
                                 [call(active, allow_legacy=True), call(candidate)])
                self.assertEqual(self.deployment.active(), candidate)
                self.assertIn(('pull', candidate), self.events)
                self.assertIn(('up', '-d', '--no-deps', '--pull', 'never', '--force-recreate',
                               '--wait', '--wait-timeout', '1', candidate),
                              self.events)
                self.assertNotIn(('pull', active), self.events)
                mutations = [event for event in self.events if event[0] in ('pull', 'up', 'start', 'stop')]
                self.assertEqual([event[-1] for event in mutations], [candidate, candidate, active])
                self.assertLess(self.events.index(next(event for event in self.events if event[0] == 'sleep')),
                                self.events.index(('stop', active)))

    def test_rollback_starts_retained_container_without_pulling_or_recreating(self):
        self.deployment.write_active('app_green')
        self.deployment.healthy.side_effect = lambda slot, **kwargs: self.assertEqual(slot, 'app')
        self.deployment.execute('rollback')
        self.deployment.healthy.assert_called_once_with('app', allow_legacy=True)
        self.assertFalse(any(item.args[0] == 'app_green' for item in self.deployment.proxy.call_args_list))
        self.assertEqual(self.deployment.active(), 'app')
        self.assertIn(('start', 'app'), self.events)
        self.assertIn(('stop', 'app_green'), self.events)
        self.assertFalse(any(event[0] in ('pull', 'up', 'rm', 'down') for event in self.events))
        self.assertEqual(self.deployment.env['APP_IMAGE'], deploy.IMAGE)

    def test_interrupted_previous_drain_finishes_before_recreating_running_candidate(self):
        self.deployment.run.return_value = 'true'
        self.sleep.side_effect = self.advance_clock
        self.deployment.execute('deploy')
        recreate = ('up', '-d', '--no-deps', '--pull', 'never', '--force-recreate',
                    '--wait', '--wait-timeout', '1', 'app_green')
        first_wait = next(event for event in self.events if event[0] == 'sleep')
        self.assertLess(self.events.index(first_wait), self.events.index(recreate))
        self.assertEqual(self.sleep.call_args_list[0], call(deploy.DRAIN_SECONDS))
        self.assertEqual(sum(args.args[0] for args in self.sleep.call_args_list), 2 * deploy.DRAIN_SECONDS)

    def test_environment_lock_rejects_second_deployment_before_docker_commands(self):
        with (self.deployment.state / 'deploy.lock').open('a') as lock:
            fcntl.flock(lock, fcntl.LOCK_EX | fcntl.LOCK_NB)
            with self.assertRaisesRegex(RuntimeError, 'lock'):
                self.deployment.execute('deploy')
        self.deployment.dc.assert_not_called()

    def test_lock_is_released_after_candidate_failure(self):
        self.deployment.healthy.side_effect = RuntimeError('active unhealthy')
        with self.assertRaisesRegex(RuntimeError, 'active unhealthy'):
            self.deployment.execute('deploy')
        with (self.deployment.state / 'deploy.lock').open('a') as lock:
            fcntl.flock(lock, fcntl.LOCK_EX | fcntl.LOCK_NB)

    def test_invalid_or_missing_active_state_never_mutates_containers(self):
        for value in ('', 'app_green', 'map "" $active_app { default attacker; }\n',
                      'map "" $active_app { default app; }\n# extra directive\n', None):
            with self.subTest(value=value):
                self.events.clear()
                if value is None:
                    self.deployment.active_file.unlink()
                else:
                    self.deployment.active_file.write_text(value)
                with self.assertRaises((RuntimeError, FileNotFoundError)):
                    self.deployment.execute('deploy')
                self.assertEqual(self.events, [('config', '--quiet'), ('config', '--format', 'json')])

    def test_init_preserves_existing_app_and_starts_only_nginx(self):
        self.deployment.active_file.unlink()
        self.deployment.execute('init')
        self.assertEqual(self.deployment.active(), 'app')
        self.assertEqual(self.events, [('config', '--quiet'), ('config', '--format', 'json'),
                                       ('up', '-d', '--no-deps', 'nginx')])
        self.deployment.healthy.assert_called_once_with('app', allow_legacy=True)
        self.deployment.proxy.assert_called_once_with('app', 'app')

    def test_init_adopts_legacy_blue_using_live_health_without_recreating_it(self):
        self.deployment.active_file.unlink()
        self.deployment.healthy = deploy.Deployment.healthy.__get__(self.deployment)
        self.deployment.run.return_value = 'running missing'
        original_dc = self.deployment.dc.side_effect

        def dc(*args, capture=False):
            result = original_dc(*args, capture=capture)
            return '200' if args[-1] == 'http://127.0.0.1:8080/' else result

        self.deployment.dc.side_effect = dc
        self.deployment.execute('init')
        self.assertEqual(self.deployment.active(), 'app')
        self.assertIn(('exec', '-T', 'app', 'curl', '--fail', '--silent', '--show-error',
                       '--max-time', '5', '--output', '/dev/null',
                       'http://127.0.0.1:8081/actuator/health'), self.events)
        mutations = [event for event in self.events if event[0] in ('up', 'start', 'stop', 'pull', 'rm', 'down')]
        self.assertEqual(mutations, [('up', '-d', '--no-deps', 'nginx')])

    def test_repeated_init_refuses_to_overwrite_existing_state(self):
        self.deployment.write_active('app_green')
        with self.assertRaisesRegex(RuntimeError, 'Already initialized'):
            self.deployment.execute('init')
        self.assertEqual(self.deployment.active(), 'app_green')
        self.assertEqual(self.events, [('config', '--quiet'), ('config', '--format', 'json')])


class CommandLineTest(unittest.TestCase):
    def test_sha_deploy_and_rollback_pass_full_commit_image_to_deployment(self):
        for action in ('deploy', 'rollback'):
            with self.subTest(action=action), \
                    patch.object(deploy.sys, 'argv', ['deploy.py', action, '--sha', SHA,
                                                      '--directory', '/unused-test-directory']), \
                    patch.object(deploy, 'Deployment') as constructor, \
                    patch.object(deploy.signal, 'signal'):
                self.assertEqual(deploy.main(), 0)
                constructor.assert_called_once()
                passed_arguments = list(constructor.call_args.args) + list(constructor.call_args.kwargs.values())
                self.assertIn(SHA_IMAGE, passed_arguments)
                constructor.return_value.execute.assert_called_once_with(action)

    def test_invalid_sha_or_sha_on_other_actions_refuses_before_docker_is_called(self):
        arguments = [(action, sha) for action in ('deploy', 'rollback')
                     for sha in ('', '1234567', 'a' * 39, 'a' * 41, 'g' * 40, 'latest')]
        arguments += [('init', SHA)]
        for action, sha in arguments:
            with self.subTest(action=action, sha=sha), \
                    patch.object(deploy.sys, 'argv', ['deploy.py', action, '--sha', sha]), \
                    patch.object(deploy, 'Deployment') as constructor, \
                    patch.object(deploy.subprocess, 'run') as run, \
                    patch.object(deploy.sys, 'stderr'), \
                    patch.object(deploy.signal, 'signal'):
                with self.assertRaises(SystemExit) as raised:
                    deploy.main()
                self.assertEqual(raised.exception.code, 2)
                constructor.assert_not_called()
                run.assert_not_called()


class HealthGateTest(unittest.TestCase):
    def setUp(self):
        self.deployment = deploy.Deployment(Path('/unused-test-directory'), health_timeout=1)
        self.deployment.container = Mock(return_value='candidate-id')
        self.deployment.dc = Mock(return_value='200')

    def test_legacy_blue_requires_successful_management_then_api_probe(self):
        self.deployment.run = Mock(return_value='running missing')
        self.deployment.dc.side_effect = ['', '200']
        self.deployment.healthy('app', allow_legacy=True)
        self.assertEqual(self.deployment.dc.call_args_list,
                         [call('exec', '-T', 'app', 'curl', '--fail', '--silent', '--show-error',
                               '--max-time', '5', '--output', '/dev/null',
                               'http://127.0.0.1:8081/actuator/health', capture=True),
                          call('exec', '-T', 'app', 'curl', '--silent', '--show-error', '--max-time', '5',
                               '--output', '/dev/null', '--write-out', '%{http_code}',
                               'http://127.0.0.1:8080/', capture=True)])

    def test_legacy_blue_failed_management_health_is_rejected_before_api_probe(self):
        self.deployment.run = Mock(return_value='running missing')
        self.deployment.dc.side_effect = subprocess.CalledProcessError(22, ['curl', '--fail'])
        with patch.object(deploy.time, 'monotonic', side_effect=[0, 0.5, 2]), \
                patch.object(deploy.time, 'sleep') as sleep:
            with self.assertRaisesRegex(RuntimeError, 'legacy HTTP health did not become ready within 1s'):
                self.deployment.healthy('app', allow_legacy=True)
        self.assertEqual(self.deployment.dc.call_count, 2)
        sleep.assert_called_once_with(2)
        self.assertIn('--fail', self.deployment.dc.call_args.args)
        self.assertTrue(all(item.args[-1] == 'http://127.0.0.1:8081/actuator/health'
                            for item in self.deployment.dc.call_args_list))

    def test_legacy_blue_retries_connection_refused_then_accepts_health_and_api_401(self):
        self.deployment.health_timeout = 5
        self.deployment.run = Mock(return_value='running missing')
        self.deployment.dc.side_effect = [subprocess.CalledProcessError(7, ['curl', '--fail']), '', '401']
        with patch.object(deploy.time, 'monotonic', side_effect=[0, 1]), \
                patch.object(deploy.time, 'sleep') as sleep:
            self.deployment.healthy('app', allow_legacy=True)
        sleep.assert_called_once_with(2)
        self.assertEqual(self.deployment.run.call_count, 2)
        requests = self.deployment.dc.call_args_list
        self.assertEqual(requests[0], requests[1])
        self.assertIn('--fail', requests[1].args)
        self.assertEqual(requests[1].args[-1], 'http://127.0.0.1:8081/actuator/health')
        self.assertEqual(requests[2].args[-1], 'http://127.0.0.1:8080/')

    def test_legacy_blue_still_rejects_failing_api_after_management_health_passes(self):
        self.deployment.run = Mock(return_value='running missing')
        self.deployment.dc.side_effect = ['', '503']
        with self.assertRaisesRegex(RuntimeError, 'HTTP status 503'):
            self.deployment.healthy('app', allow_legacy=True)
        self.assertEqual(self.deployment.dc.call_count, 2)

    def test_green_cannot_use_legacy_exception_and_blue_is_strict_by_default(self):
        self.deployment.run = Mock(return_value='running missing')
        for slot, allow_legacy in (('app_green', True), ('app_green', False), ('app', False)):
            with self.subTest(slot=slot, allow_legacy=allow_legacy):
                with self.assertRaisesRegex(RuntimeError, 'HEALTHCHECK'):
                    self.deployment.healthy(slot, allow_legacy=allow_legacy)
                self.deployment.dc.assert_not_called()

    def test_legacy_exception_does_not_accept_stopped_blue(self):
        for status in ('exited missing', 'dead missing'):
            with self.subTest(status=status):
                self.deployment.run = Mock(return_value=status)
                with self.assertRaisesRegex(RuntimeError, 'HEALTHCHECK'):
                    self.deployment.healthy('app', allow_legacy=True)
                self.deployment.dc.assert_not_called()

    def test_missing_healthcheck_or_exited_container_is_rejected_before_api_probe(self):
        for state in ('running missing', 'exited unhealthy', 'dead unhealthy'):
            with self.subTest(state=state):
                self.deployment.run = Mock(return_value=state)
                with self.assertRaisesRegex(RuntimeError, 'HEALTHCHECK'):
                    self.deployment.healthy('app_green')
                self.deployment.dc.assert_not_called()

    def test_unhealthy_candidate_times_out_without_checking_api(self):
        self.deployment.run = Mock(return_value='running unhealthy')
        with patch.object(deploy.time, 'monotonic', side_effect=[0, 2]):
            with self.assertRaisesRegex(RuntimeError, 'did not become healthy'):
                self.deployment.healthy('app_green')
        self.deployment.dc.assert_not_called()

    def test_healthy_management_port_does_not_hide_failing_api_port(self):
        self.deployment.run = Mock(return_value='running healthy')
        self.deployment.dc.return_value = '503'
        with self.assertRaisesRegex(RuntimeError, 'HTTP status 503'):
            self.deployment.healthy('app_green')

    def test_root_authentication_or_not_found_response_is_accepted(self):
        self.deployment.run = Mock(return_value='running healthy')
        for status in ('200', '401', '403', '404'):
            with self.subTest(status=status):
                self.deployment.dc.return_value = status
                self.deployment.healthy('app_green')


class ProxyConfirmationTest(unittest.TestCase):
    def test_slot_header_is_exact_and_not_a_prefix_of_green(self):
        deployment = deploy.Deployment(Path('/unused-test-directory'))
        deployment.dc = Mock(side_effect=['HTTP/1.1 200 OK\r\nX-Bunch-Slot: app_green\r\n',
                                          'HTTP/1.1 200 OK\r\nX-Bunch-Slot: app\r\n'])
        with patch.object(deploy.time, 'sleep') as sleep:
            deployment.proxy('app', 'app_green')
        self.assertEqual(deployment.dc.call_count, 2)
        sleep.assert_called_once_with(1)

    def test_duplicate_slot_headers_do_not_confirm_an_ambiguous_response(self):
        deployment = deploy.Deployment(Path('/unused-test-directory'))
        deployment.dc = Mock(return_value='X-Bunch-Slot: app\r\nX-Bunch-Slot: app_green\r\n')
        with patch.object(deploy.time, 'monotonic', side_effect=[0, 16]):
            with self.assertRaisesRegex(RuntimeError, 'did not confirm'):
                deployment.proxy('app', 'app_green')


if __name__ == '__main__':
    unittest.main(verbosity=2)

"""Push build selection, promotion guard and notification formatting."""
import json
from pathlib import Path
import re
import subprocess
import sys
import tempfile
import unittest
from unittest.mock import patch

ROOT = Path(__file__).resolve().parents[2]
sys.path.insert(0, str(ROOT / '.github/scripts'))
import ci_notify  # noqa: E402
import ci_plan  # noqa: E402
from ci_plan import SERVICES, plan  # noqa: E402
import promote_backend  # noqa: E402


def built(branch, paths):
    return sorted(s['name'] for s in plan(branch, paths)['backend'])


class CiPlanTests(unittest.TestCase):
    def test_manual_benchmark_on_topic_branch_selects_only_backend(self):
        with tempfile.TemporaryDirectory() as directory:
            output = Path(directory) / 'outputs'
            env = dict(GITHUB_EVENT_NAME='workflow_dispatch', GITHUB_REF_NAME='perf/ci',
                       MODE='benchmark', GITHUB_OUTPUT=str(output))
            with patch.dict(ci_plan.os.environ, env), patch('builtins.print'):
                self.assertEqual(ci_plan.main(), 0)
            values = dict(line.split('=', 1) for line in output.read_text().splitlines())
            self.assertEqual(json.loads(values['backend']), SERVICES)
            self.assertEqual(values['has_backend'], 'true')
            self.assertFalse(set(values) & {'android', 'winui', 'macos', 'builder', 'promote'})
            with patch.dict(ci_plan.os.environ, dict(env, MODE='build')), self.assertRaises(SystemExit):
                ci_plan.main()

    def test_catalog_matches_repository(self):
        for service in SERVICES:
            with self.subTest(service=service['name']):
                self.assertTrue((ROOT / service['project']).is_file())
                self.assertTrue((ROOT / service['dockerfile']).is_file())
                if service['node_dir']:
                    self.assertTrue((ROOT / service['node_dir'] / 'package-lock.json').is_file())
        self.assertEqual(len({s['image'] for s in SERVICES}), len(SERVICES))

    def test_service_change_builds_only_that_service(self):
        self.assertEqual(built('nightly', ['Backend/BarkFluff.Messages/Host/Api.cs']), ['messages'])
        self.assertEqual(built('nightly', ['Backend/BarkFluff.Identity/Program.cs']), ['fast-auth', 'identity'])
        self.assertEqual(built('nightly', ['Frontend/Developers/src/App.tsx']), ['developers'])
        developers = next(service for service in SERVICES if service['name'] == 'developers')
        self.assertEqual(developers['node_version'], '24')

    def test_shared_inputs_rebuild_only_images_that_build_from_them(self):
        everything = sorted(s['name'] for s in SERVICES)
        # Standalone-образы (BFT Proxy, статус) не собираются с общим GrpcServer и Lognara-слоем.
        without_standalone = [name for name in everything if name not in ('bftproxy', 'status')]
        self.assertEqual(built('nightly', ['Backend/BarkFluff.GrpcServer/Interceptor.cs']), without_standalone)
        self.assertEqual(built('nightly', ['Docker/Lognara/agent/SHA256SUMS']), without_standalone)
        self.assertEqual(built('nightly', ['Shared/BarkFluff.Bft/Frame.cs']), ['bftproxy'])
        self.assertEqual(built('nightly', ['Shared/BarkFluff.Proto/calls_api.proto']),
                         ['calls', 'developers', 'files', 'web'])
        queue = built('nightly', ['Shared/BarkFluff.Shared.Queue/Event.cs'])
        self.assertIn('messages', queue)
        self.assertNotIn('beacon', queue)
        self.assertEqual(built('nightly', None), everything)

    def test_status_image_follows_its_own_sources_and_node_catalog(self):
        self.assertEqual(built('nightly', ['Backend/BarkFluff.Status/Program.cs']), ['status'])
        self.assertIn('status', built('nightly', ['Backend/BarkFluff.Settings/Catalog/NodeSubdomains.cs']))
        self.assertNotIn('status', built('nightly', ['Backend/BarkFluff.GrpcServer/Interceptor.cs']))
        self.assertEqual(built('nightly', ['Tests/BarkFluff.Status.Tests/DeploymentSmoke/docker-compose.yml']), [])

    def test_tests_and_docs_do_not_publish_images(self):
        for path in ['Tests/BarkFluff.Messages.Tests/Test.cs', 'Tests/BarkFluff.GrpcServer.Tests/Test.cs',
                     '.github/tests/test_ci_plan.py', '.github/workflows/test-backend.yml',
                     '.github/workflows/ci.yml', '.github/scripts/ci_notify.py',
                     'Obsidian/BarkFluffVault/Index.md', 'README.md']:
            with self.subTest(path=path):
                result = plan('nightly', [path])
                self.assertEqual(result['backend'], [])
                self.assertFalse(any(result[client] for client in ('android', 'macos', 'winui', 'builder')))

    def test_legal_documents_only_rebuild_clients_for_packaged_markdown(self):
        for filename in ('privacy-policy.html', 'terms-of-service.html', 'other.md',
                         'TERMS_OF_SERVICE.fr.md', 'PRIVACY_POLICY.ru.md'):
            with self.subTest(filename=filename):
                paths = ['Backend/Barkfluff.WebServer/html/legal/' + filename]
                packaged = filename in ('TERMS_OF_SERVICE.fr.md', 'PRIVACY_POLICY.ru.md')
                self.assertEqual(built('nightly', paths), ['web', 'webserver'] if packaged else ['webserver'])
                self.assertEqual(plan('nightly', paths)['android'], packaged)

    def test_clients_follow_their_sources(self):
        cases = {
            'Android/core/src/Example.kt': {'android'},
            'Icons/add.svg': {'android'},
            'Mac/Barkfluff/App.swift': {'macos'},
            'Windows/BarkFluff.Client.Core/Client.cs': {'winui'},
            'Windows/BarkFluff.SignalShim/Cargo.lock': {'winui'},
            'Shared/BarkFluff.Proto/users_api.proto': {'winui', 'android'},
            'Shared/BarkFluff.Proto/bots_api.proto': set(),
            'Shared/BarkFluff.Shared.Queue/Event.cs': set(),
            'Shared/BarkFluff.Bft/Frame.cs': set(),
            'Tools/BarkFluff.Builder/Model.cs': {'builder'},
            'Directory.Build.props': {'builder'},
            'Tools/BarkFluff.Builder/Directory.Build.targets': {'builder'},
            '.github/scripts/client-version.sh': {'android', 'macos', 'winui'},
        }
        for path, expected in cases.items():
            with self.subTest(path=path):
                result = plan('nightly', [path])
                self.assertEqual({c for c in ('android', 'macos', 'winui', 'builder') if result[c]}, expected)

    def test_promotion_branches_copy_images_instead_of_building(self):
        for branch in ['dev', 'master']:
            result = plan(branch, ['Backend/BarkFluff.Messages/Host/Api.cs', 'Android/core/A.kt'])
            self.assertEqual(result['backend'], [])
            self.assertTrue(result['promote'])
            self.assertTrue(result['android'])
        self.assertFalse(plan('nightly', None)['promote'])


class PromotionGuardTests(unittest.TestCase):
    def setUp(self):
        self.temp = tempfile.TemporaryDirectory()
        self.addCleanup(self.temp.cleanup)
        self.repo = Path(self.temp.name)
        self.git('init', '-b', 'nightly')
        self.commit('Backend/BarkFluff.Messages/A.cs', 'v1')
        self.built = self.head()
        self.old_root = promote_backend.ROOT
        promote_backend.ROOT = self.repo
        self.addCleanup(setattr, promote_backend, 'ROOT', self.old_root)
        self.sources = next(s for s in SERVICES if s['name'] == 'messages')['sources']

    def git(self, *args):
        return subprocess.check_output(['git', '-c', 'user.name=T', '-c', 'user.email=t@example.invalid',
                                        '-c', 'commit.gpgsign=false', *args], cwd=self.repo, text=True)

    def commit(self, path, text):
        target = self.repo / path
        target.parent.mkdir(parents=True, exist_ok=True)
        target.write_text(text)
        self.git('add', path)
        self.git('commit', '-m', text)

    def head(self):
        return self.git('rev-parse', 'HEAD').strip()

    def test_image_is_valid_while_its_sources_are_unchanged(self):
        self.commit('Backend/BarkFluff.Users/B.cs', 'other service')
        self.commit('Tests/BarkFluff.Messages.Tests/T.cs', 'tests only')
        self.commit('Shared/BarkFluff.Bft/F.cs', 'unrelated shared library')
        promote_backend.check_revision(self.built, self.sources)

    def test_newer_sources_reject_stale_image(self):
        for path in ['Backend/BarkFluff.Messages/A.cs', 'Shared/BarkFluff.Proto/messages_api.proto',
                     'Backend/BarkFluff.GrpcServer/G.cs', 'global.json']:
            with self.subTest(path=path):
                self.commit(path, 'changed ' + path)
                with self.assertRaisesRegex(promote_backend.PromotionError, 'исходники изменились'):
                    promote_backend.check_revision(self.built, self.sources)

    def test_image_from_commit_outside_branch_or_unlabelled_is_rejected(self):
        self.git('checkout', '-q', '-b', 'side')
        self.commit('Backend/BarkFluff.Messages/A.cs', 'side')
        side = self.head()
        self.git('checkout', '-q', 'nightly')
        with self.assertRaisesRegex(promote_backend.PromotionError, 'нет в этой ветке'):
            promote_backend.check_revision(side, self.sources)
        with self.assertRaisesRegex(promote_backend.PromotionError, 'нет метки'):
            promote_backend.check_revision('', self.sources)
        with self.assertRaisesRegex(promote_backend.PromotionError, 'не найден'):
            promote_backend.check_revision('0' * 40, self.sources)


class PromotionBatchTests(unittest.TestCase):
    def test_sequential_copies_report_failures_and_keep_catalog_order(self):
        order = []

        def copy(service, *_):
            order.append(service['name'])
            if service['name'] == 'A':
                raise promote_backend.PromotionError('stale')
            return ('promoted' if service['name'] == 'B' else 'unchanged'), '1.0'

        with tempfile.TemporaryDirectory() as directory:
            summary = Path(directory) / 'summary'
            env = dict(GITHUB_REF_NAME='dev', BACKEND='', MODE='build', REGISTRY_USERNAME='test', REGISTRY_PASSWORD='test', RESULTS_DIR=directory,
                       GITHUB_STEP_SUMMARY=str(summary))
            with patch.dict(promote_backend.os.environ, env), \
                    patch.object(promote_backend, 'SERVICES', [{'name': n} for n in 'ABC']), \
                    patch.object(promote_backend, 'promote', copy), \
                    patch.object(subprocess, 'run', return_value=subprocess.CompletedProcess([], 0)), \
                    patch('builtins.print'):
                self.assertEqual(promote_backend.main(), 1)
            self.assertEqual(order, ['A', 'B', 'C'])
            self.assertEqual(summary.read_text(encoding='utf-8').splitlines()[-3:],
                             ['- ❌ A: stale', '- ✅ B 1.0', '- ⏭ C 1.0'])
            self.assertEqual(sorted(p.name for p in Path(directory).glob('*.txt')),
                             ['publish-A.txt', 'publish-B.txt'])

    def test_benchmark_imports_one_archive_then_tags_latest_before_next_image(self):
        services = [dict(name=n, image='bf-' + n, version='0.0.0') for n in ('one', 'two')]
        with tempfile.TemporaryDirectory() as directory:
            for service in services:
                Path(directory, service['name'] + '.tar').touch()
            env = dict(MODE='benchmark', BACKEND=json.dumps(services), ARCHIVES_DIR=directory,
                       RESULTS_DIR=directory)
            with patch.dict(promote_backend.os.environ, env, clear=True), \
                    patch.object(subprocess, 'run', return_value=subprocess.CompletedProcess([], 0)) as run, \
                    patch('builtins.print'):
                self.assertEqual(promote_backend.main(), 0)
            commands = [c.args[0] for c in run.call_args_list]
            self.assertEqual(commands[0][:6], ['regctl', 'registry', 'set', 'localhost:5000', '--req-concurrent', '1'])
            expected = []
            for name in ('one', 'two'):
                repo = f'localhost:5000/bf-{name}-nightly'
                expected.extend([['regctl', 'image', 'import', repo + ':0.0.0', str(Path(directory, name + '.tar'))],
                                 ['regctl', 'image', 'copy', repo + ':0.0.0', repo + ':latest']])
            self.assertEqual(commands[1:], expected)

    def test_failed_import_never_updates_latest(self):
        with tempfile.TemporaryDirectory() as directory:
            Path(directory, 'one.tar').touch()
            service = dict(name='one', image='bf-one', version='1.0.1')
            with patch.object(subprocess, 'run', return_value=subprocess.CompletedProcess([], 1)) as run, \
                    patch.object(promote_backend.time, 'sleep'), patch('builtins.print'), \
                    self.assertRaises(promote_backend.PromotionError):
                promote_backend.publish(service, 'localhost:5000', Path(directory))
            self.assertEqual(run.call_count, 6)
            self.assertTrue(all(c.args[0][2] == 'import' for c in run.call_args_list))


class NotifyTests(unittest.TestCase):
    ENV = {'GITHUB_REF_NAME': 'nightly', 'GITHUB_SHA': 'a' * 40, 'GITHUB_ACTOR': 'some_user'}

    def test_push_summary_lists_components_and_failures(self):
        results = [('success', '🐳 messages', '1.0.5'), ('failure', '📱 Android (nightly)', '')]
        message = ci_notify.push_message(self.ENV, results, 'success')
        self.assertIn('❌ *Сборка с ошибками*', message)
        self.assertIn('✅ 🐳 messages `1.0.5`', message)
        self.assertIn('❌ 📱 Android (nightly)', message)
        self.assertIn('`some_user`', message)

    def test_jobs_that_died_without_result_file_are_reported(self):
        with tempfile.TemporaryDirectory() as directory:
            Path(directory, 'backend-messages.txt').write_text('failure|🐳 messages|\n', encoding='utf-8')
            Path(directory, 'android.txt').write_text('success|📱 Android|1.2.3\n', encoding='utf-8')
            results, failed_jobs = ci_notify.read_results(directory)
        needs = {'backend': {'result': 'failure'}, 'publish': {'result': 'skipped'},
                 'android': {'result': 'success'}, 'winui': {'result': 'cancelled'}}
        extra = ci_notify.missing_failures(needs, failed_jobs)
        self.assertEqual(failed_jobs, {'backend'})
        self.assertEqual(extra, [('cancelled', '🪟 WinUI', '')])

    def test_pr_message_escapes_untrusted_title_and_branches(self):
        env = dict(self.ENV, REQUIRED='failure', PR_NUMBER='7', PR_TITLE='fix *bold* _x_ `code` [l](u)',
                   HEAD_REF='feat/`x`', BASE_REF='nightly', GUARD='success', BACKEND='failure')
        message = ci_notify.pr_message(env)
        title_line = next(line for line in message.splitlines() if line.startswith('📝'))
        self.assertIsNone(re.search(r'[*_`\[\]]', title_line))
        self.assertIn("`feat/'x'` → `nightly`", message)
        self.assertIn('❌ Backend тесты', message)
        self.assertIn('✅ Ветка-источник', message)


if __name__ == '__main__':
    unittest.main()

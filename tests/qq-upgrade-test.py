"""升级检查的离线回归。模拟安装信息、归档和 HTTP，不读设备、不连接 QQ。"""
from contextlib import redirect_stderr, redirect_stdout
import io
import json
import os
from pathlib import Path
import runpy
import subprocess
import tempfile
import unittest
from unittest.mock import patch


SCRIPTS = Path(__file__).resolve().parents[1] / 'scripts'
probe = runpy.run_path(str(SCRIPTS / 'qq-compat.py'))['main']
tables = runpy.run_path(str(SCRIPTS / 'compat-table.py'))
OK = dict(qq_version='9.5.5', qq_version_code=17558, passed=3, total=3, ok=True, missing=[])
TOKEN = 'testSecret'


class UpgradeTest(unittest.TestCase):
    def test_dynamic_kernel_types(self):
        ns = 'com.tencent.qqnt.kernel.nativeinterface.'
        source = f'final String NS = "{ns}"; neu(NS + "ReqToGroup"); cls("{ns}QQNTWrapperUtil$CppProxy");'
        self.assertEqual(tables['used_types'](source), {ns + 'ReqToGroup', ns + 'QQNTWrapperUtil$CppProxy'})

    def test_call_must_use_the_callback_from_the_signature(self):
        methods = [['IKernelGroupService', 'reqToJoinGroup', 'ReqToGroup', 'IOperateCallback']]
        example = '''final String JOIN_CB = "com.tencent.qqnt.kernel.nativeinterface.IJoinGroupCallback";
            s.call(s.svc("group"), JOIN_CB, "reqToJoinGroup", (svc, cb) -> call(svc, cb));'''
        check = tables['check_bindings']
        self.assertEqual(len(list(check(example, '', methods))), 1)
        self.assertFalse(list(check(example.replace('IJoinGroupCallback', 'IOperateCallback'), '', methods)))

    def run_probe(self, data, expected, status=200, token=TOKEN):
        output = io.StringIO()
        with patch.dict(os.environ, SATORI_TOKEN=token), patch('http.client.HTTPConnection') as http:
            conn = http.return_value
            response = conn.getresponse.return_value
            response.status = status
            if isinstance(data, Exception):
                conn.getresponse.side_effect = data
            else:
                response.read.return_value = data if isinstance(data, bytes) else json.dumps(data).encode()
            with redirect_stdout(output), redirect_stderr(output):
                code = probe(3456, '9.5.5', 17558)
            self.assertEqual(code, expected, output.getvalue())
            if expected != 2:
                http.assert_called_once_with('127.0.0.1', 3456, timeout=30)
                headers = {'Content-Type': 'application/json'}
                if token:
                    headers['Authorization'] = 'Bearer ' + token
                conn.request.assert_called_once_with('POST', '/v1/internal/compat', b'{"force":true}', headers)
                conn.close.assert_called_once()
            else:
                http.assert_not_called()
        text = output.getvalue()
        self.assertNotIn(TOKEN, text)
        if expected not in (0, 7):
            self.assertNotIn('通过', text)
        return text

    def test_runtime_history_is_advisory(self):
        observed = dict(calls=[dict(label='send.confirmation', ok=2, timeout=1, failed=0)],
                        signature_mismatches={'Service.call(int)': TOKEN})
        text = self.run_probe(dict(static=OK, observed=observed), 0)
        self.assertIn('3/3 通过', text)
        self.assertIn('send.confirmation', text)
        self.assertIn('Service.call', text)
        self.run_probe(dict(static=OK), 0, token='')

    def test_auth_and_transport(self):
        for status in (401, 403):
            self.assertIn(str(status), self.run_probe(dict(message=TOKEN), 4, status))
        self.run_probe(None, 2, token=TOKEN + '\n')
        self.run_probe(dict(static=OK), 3, 503)
        self.run_probe(ConnectionResetError(TOKEN), 3)
        self.run_probe(TimeoutError(TOKEN), 3)

    def test_report_integrity(self):
        for data in (None, {}, [], b'bad json', dict(error=TOKEN, static=OK), dict(static={'error': TOKEN})):
            self.run_probe(data, 5)
        for change in (dict(qq_version_code=0), dict(qq_version_code='17558'), dict(total=0, passed=0),
                       dict(total=2), dict(passed=-1), dict(passed=True), dict(passed=2), dict(ok=1),
                       dict(ok=False), dict(missing=None), dict(missing=[{}]),
                       dict(ok=False, passed=2, missing=[{}])):
            with self.subTest(change=change):
                self.run_probe(dict(static={**OK, **change}), 5)

    def test_stale_runtime(self):
        for change in (dict(qq_version='9.5.0'), dict(qq_version_code=17430)):
            self.run_probe(dict(static={**OK, **change}), 6)

    def test_real_gap(self):
        missing = [dict(kind='method', name='IKernelMsgService.sendMsg', detail=TOKEN)]
        audit = dict(OK, ok=False, passed=2, missing=missing)
        self.assertIn('IKernelMsgService.sendMsg', self.run_probe(dict(static=audit), 7))

    def test_script_forwards_build_and_propagates_failure(self):
        # 这两个命令均由函数接管。模拟同名升级失败时保留上一版本的归档供对比。
        shell = """
            su() { echo 'versionName=9.5.5'; echo 'versionCode=17558 minSdk=24'; }
            python3() {
                case "$1" in
                    */dex-diff.py) return 0 ;;
                    */qq-compat.py) echo "$2 $3 $4"; return "$TEST_AUDIT_RC" ;;
                    *) return 99 ;;
                esac
            }
            source "$0"
        """
        with tempfile.TemporaryDirectory() as tmp:
            old = Path(tmp) / 'qq-9.5.5+17550.apk'
            old.write_bytes(b'old')
            (Path(tmp) / 'qq-9.5.5+17558.apk').write_bytes(b'current')
            env = dict(os.environ, QQ_APK_ARCHIVE=tmp, SATORI_TOKEN=TOKEN, SATORI_PORT='', TEST_AUDIT_RC='7',
                       SATORI_ENDPOINT='http://127.0.0.1:5678')
            cmd = ['bash', '-c', shell, str(SCRIPTS / 'qq-upgrade.sh'), '--keep', '1']
            run = subprocess.run(cmd, env=env, text=True, capture_output=True)
            self.assertEqual(run.returncode, 7, run.stderr)
            self.assertIn('5678 9.5.5 17558', run.stdout)
            self.assertNotIn(TOKEN, run.stdout + run.stderr)
            self.assertTrue(old.exists())
            run = subprocess.run(cmd + ['--port', '65536'], env=env, capture_output=True)
            self.assertEqual(run.returncode, 2)
            env['SATORI_ENDPOINT'] = 'http://example.invalid:5678'
            run = subprocess.run(cmd, env=env, capture_output=True)
            self.assertEqual(run.returncode, 2)
            env.update(TEST_AUDIT_RC='0', SATORI_PORT='8765')
            run = subprocess.run(cmd + ['--port', '9876'], env=env, text=True, capture_output=True)
            self.assertEqual(run.returncode, 0, run.stderr)
            self.assertIn('9876 9.5.5 17558', run.stdout)
            self.assertFalse(old.exists())


if __name__ == '__main__':
    unittest.main()

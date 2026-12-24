"""qq-upgrade.sh 的本机自检。令牌从环境读取，响应正文与异常原文不进终端。"""
import http.client
import json
import os
import re
import sys


def fail(code, message):
    print('   ' + message, file=sys.stderr)
    return code


def identifier(value):
    """只展示接口标识符，跳过异常文本、路径、参数和账号。"""
    token = os.getenv('SATORI_TOKEN')
    if (isinstance(value, str) and re.fullmatch(r'[a-zA-Z_$][a-zA-Z0-9_.$]{0,199}', value)
            and not (token and token in value)):
        return value
    return '—'


def history(observed):
    # 计数是当前进程的累积值。一次权限错误、签名回退都不能判定新版不兼容。
    if not isinstance(observed, dict):
        return
    calls = observed.get('calls')
    if isinstance(calls, list):
        for row in calls:
            if not isinstance(row, dict):
                continue
            counts = [row.get(k) for k in ('ok', 'timeout', 'failed')]
            if all(type(v) is int and v >= 0 for v in counts) and any(counts[1:]):
                print('   历史调用', identifier(row.get('label')), '成功 %d / 超时 %d / 失败 %d' % tuple(counts))
    mismatches = observed.get('signature_mismatches')
    if isinstance(mismatches, dict):
        for key in mismatches:
            print('   历史签名差异', identifier(key.partition('(')[0]), '（详见 internal/compat）')


def check(data, version, code):
    audit = data.get('static') if isinstance(data, dict) else None
    if not isinstance(audit, dict) or 'error' in audit or 'error' in data:
        return fail(5, '模块未返回有效的静态自检结果')
    name, build = audit.get('qq_version'), audit.get('qq_version_code')
    if not (isinstance(name, str) and re.fullmatch(r'[0-9]+(?:\.[0-9]+)+', name)
            and type(build) is int and build > 0):
        return fail(5, '自检缺少有效的 QQ 版本或构建号')
    if (name, build) != (version, code):
        return fail(6, f'运行中 QQ {name}（{build}）与已安装的 {version}（{code}）不一致，请重新启动 QQ 后复查')

    passed, total = audit.get('passed'), audit.get('total')
    missing = audit.get('missing')
    if not (type(passed) is int and type(total) is int and 0 <= passed <= total and total > 0
            and isinstance(missing, list) and all(isinstance(m, dict)
                and isinstance(m.get('kind'), str) and isinstance(m.get('name'), str) for m in missing)
            and audit.get('ok') is (passed == total) and bool(missing) == (passed < total)):
        return fail(5, '自检结果不完整，或结论、计数与缺项不一致')
    print(f'   QQ {name}（{build}）静态检查 {passed}/{total} 通过')
    for item in missing:
        print('   缺', identifier(item.get('kind')), identifier(item.get('name')))
    history(data.get('observed'))
    return 7 if missing else 0


def main(port, version, code):
    headers = {'Content-Type': 'application/json'}
    token = os.getenv('SATORI_TOKEN')
    if token:
        if not re.fullmatch(r'[!-~]+', token):
            return fail(2, 'SATORI_TOKEN 应只包含可见 ASCII 字符')
        headers['Authorization'] = 'Bearer ' + token
    conn = http.client.HTTPConnection('127.0.0.1', port, timeout=30)
    try:
        conn.request('POST', '/v1/internal/compat', b'{"force":true}', headers)
        response = conn.getresponse()
        if response.status in (401, 403):
            return fail(4, f'HTTP {response.status} 鉴权失败，请检查 SATORI_TOKEN')
        if response.status != 200:
            return fail(3, f'自检请求失败，HTTP {response.status}')
        data = json.loads(response.read())
    except (OSError, http.client.HTTPException):
        return fail(3, f'无法从 127.0.0.1:{port} 完成自检请求，请检查端口与模块运行状态')
    except (ValueError, RecursionError):
        return fail(5, '自检响应不是有效的 JSON')
    finally:
        conn.close()
    return check(data, version, code)


if __name__ == '__main__':
    sys.exit(main(int(sys.argv[1]), sys.argv[2], int(sys.argv[3])))

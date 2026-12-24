"""离线核对签名筛选、索引复用与失效。无需安装 QQ。"""
from contextlib import redirect_stdout
import io
import os
from pathlib import Path
import runpy
import sys
import tempfile
import unittest
from unittest.mock import patch


SCRIPTS = Path(__file__).resolve().parents[1] / 'scripts'
sys.path.insert(0, str(SCRIPTS))
import dexlib  # noqa: E402

diff = runpy.run_path(str(SCRIPTS / 'dex-diff.py'))
KERNEL = dexlib.KERNEL[0]
GROUP = KERNEL + 'IKernelGroupService;'
SIDE = 'Lmqq/app/Foreground;'


class DiffTest(unittest.TestCase):
    def test_short_name_collision_and_explicit_references(self):
        noise = [KERNEL + 'at;', KERNEL + 'an$a;', KERNEL + 'Unrelated;']
        kept = [KERNEL + 'an;', KERNEL + 'b$c;', GROUP, GROUP[:-1] + '$CppProxy;', SIDE]
        old = {c: ['M send(I)V'] for c in noise + kept}
        new = {c: ['M send(J)V'] for c in noise + kept}
        gone = KERNEL + 'ab;'
        old[gone] = []
        old[KERNEL + 'Removed;'] = []
        new[KERNEL + 'Added;'] = []
        named = {kept[0], kept[1], SIDE, gone}
        output = io.StringIO()
        with redirect_stdout(output):
            diff['report'](old, new, named, {'an', 'at', 'b', 'IKernelGroupService'})
        text = output.getvalue()
        for c in noise:
            self.assertNotIn(c, text)
        for c in kept:
            self.assertIn(c + '\n   - M send(I)V\n   + M send(J)V\n', text)
        self.assertIn('   ' + gone, text.split('== 类')[0])
        self.assertIn('删 1，增 1', text)


class IndexTest(unittest.TestCase):
    def setUp(self):
        temp = tempfile.TemporaryDirectory()
        self.addCleanup(temp.cleanup)
        self.root = Path(temp.name)
        self.apk = self.root / 'base.apk'
        self.apk.write_bytes(b'1')
        cache = patch.object(dexlib, 'CACHE', self.root / 'cache')
        cache.start()
        self.addCleanup(cache.stop)

        def load(apk, wanted):
            return {c: {apk.read_text()} for c in (GROUP, SIDE) if wanted(c)}

        loader = patch.object(dexlib, 'load', side_effect=load)
        self.load = loader.start()
        self.addCleanup(loader.stop)

    def test_reuse_and_extend(self):
        self.assertEqual(dexlib.kernel_index(self.apk), {GROUP: ['1']})
        self.assertEqual(dexlib.kernel_index(self.apk, {GROUP, SIDE}), {GROUP: ['1'], SIDE: ['1']})
        self.assertEqual(dexlib.kernel_index(self.apk), {GROUP: ['1']})
        self.assertEqual(self.load.call_count, 2)
        self.assertEqual(dexlib.kernel_index(self.apk, cache=False), {GROUP: ['1']})
        self.assertEqual(self.load.call_count, 3)

    def test_same_size_and_timestamp(self):
        dexlib.kernel_index(self.apk)
        other = self.root / 'other/base.apk'
        other.parent.mkdir()
        other.write_bytes(b'2')
        ts = self.apk.stat().st_mtime_ns
        os.utime(other, ns=(ts, ts))
        self.assertEqual(dexlib.kernel_index(other), {GROUP: ['2']})
        other.replace(self.apk)
        self.assertEqual(dexlib.kernel_index(self.apk), {GROUP: ['2']})

    def test_bad_cache_and_unwritable_directory(self):
        dexlib.kernel_index(self.apk)
        index, = dexlib.CACHE.iterdir()
        index.write_bytes(b'incomplete')
        self.assertEqual(dexlib.kernel_index(self.apk), {GROUP: ['1']})
        with patch.object(dexlib, 'CACHE', self.apk):
            self.assertEqual(dexlib.kernel_index(self.apk), {GROUP: ['1']})
        self.assertEqual(self.load.call_count, 3)
        self.assertEqual(self.apk.read_bytes(), b'1')


if __name__ == '__main__':
    unittest.main()

"""Run with unittest too, so native smoke needs no test-only dependencies."""
from pathlib import Path
import subprocess
import sys
import tempfile
import unittest
import asyncio

from process_lock import exclusive_file_lock, async_exclusive_file_lock


class ProcessLockTests(unittest.TestCase):
    def test_releases_on_error_and_can_be_reused(self):
        with tempfile.TemporaryDirectory(prefix="knu-process-lock-") as directory:
            lock = Path(directory) / "inference.lock"
            with self.assertRaisesRegex(ValueError, "test error"):
                with exclusive_file_lock(lock):
                    raise ValueError("test error")
            with exclusive_file_lock(lock):
                pass

    def test_another_process_waits_until_lock_is_released(self):
        with tempfile.TemporaryDirectory(prefix="knu-process-lock-") as directory:
            lock = Path(directory) / "inference.lock"
            code = (
                "import sys; from process_lock import exclusive_file_lock; "
                "print('ready',flush=True)\n"
                "with exclusive_file_lock(sys.argv[1]): print('acquired',flush=True)\n"
            )
            child = None
            try:
                with exclusive_file_lock(lock):
                    child = subprocess.Popen(
                        [sys.executable, "-B", "-c", code, str(lock)],
                        cwd=Path(__file__).resolve().parents[1],
                        stdout=subprocess.PIPE, stderr=subprocess.PIPE,
                        text=True,
                    )
                    self.assertEqual(child.stdout.readline().strip(), "ready")
                    with self.assertRaises(subprocess.TimeoutExpired):
                        child.wait(timeout=0.4)
                stdout, stderr = child.communicate(timeout=10)
                self.assertEqual(child.returncode, 0, stderr)
                self.assertEqual(stdout.strip(), "acquired")
            finally:
                if child is not None:
                    if child.poll() is None:
                        child.kill()
                    child.communicate()


class AsyncProcessLockTests(unittest.IsolatedAsyncioTestCase):
    async def test_async_wait_does_not_block_loop_and_shares_sync_lock(self):
        with tempfile.TemporaryDirectory(prefix="knu-async-lock-") as directory:
            lock=Path(directory)/"inference.lock"
            entered=asyncio.Event()
            async def contender():
                async with async_exclusive_file_lock(lock):
                    entered.set()
            with exclusive_file_lock(lock):
                task=asyncio.create_task(contender())
                await asyncio.sleep(.08)
                self.assertFalse(entered.is_set())
            await asyncio.wait_for(task,2)
            self.assertTrue(entered.is_set())

    async def test_cancelled_wait_never_leaks_lock(self):
        with tempfile.TemporaryDirectory(prefix="knu-cancel-lock-") as directory:
            lock=Path(directory)/"inference.lock"
            async def contender():
                async with async_exclusive_file_lock(lock):
                    pass
            with exclusive_file_lock(lock):
                task=asyncio.create_task(contender())
                await asyncio.sleep(.08)
                task.cancel()
                with self.assertRaises(asyncio.CancelledError): await task
            await asyncio.wait_for(contender(),2)

"""仅回收本用户的超期、已解锁的扫描临时目录。"""
from contextlib import contextmanager
from pathlib import Path
import errno
import fcntl
import os
import shutil
import signal
import threading
import stat
import tempfile
import time

from .working_set import MIB, ResourceFailure

MARK = b"kb-scanner-scratch-v1"
MIN_FREE = 64 * MIB
MAX_AGE = 86400


@contextmanager
def local_runtime(directory):
    """独立 CLI 的排序文件与扫描库同卷。退出时恢复调用者的环境。"""
    if threading.current_thread() != threading.main_thread():
        yield
        return
    def cancel(signum, frame):
        raise ResourceFailure("scratch-cancelled")
    previous = os.environ.get("SQLITE_TMPDIR")
    old = signal.signal(signal.SIGTERM, cancel)
    try:
        os.environ["SQLITE_TMPDIR"] = str(directory)
        yield
    finally:
        signal.signal(signal.SIGTERM, old)
        if previous is None:
            os.environ.pop("SQLITE_TMPDIR", None)
        else:
            os.environ["SQLITE_TMPDIR"] = previous


def space(path, extra=0):
    try:
        free = shutil.disk_usage(path).free
    except OSError as exc:
        raise ResourceFailure("scratch-io") from exc
    if free < MIN_FREE + extra:
        raise ResourceFailure("scratch-full")


def reclaim(root, now):
    for child in root.glob("run-*"):
        try:
            info = child.lstat()
            if not stat.S_ISDIR(info.st_mode) or info.st_uid != os.getuid() or now - info.st_mtime < MAX_AGE:
                continue
            with os.fdopen(os.open(child / ".owner", os.O_RDONLY | os.O_NOFOLLOW | os.O_NONBLOCK), "rb") as lock:
                fcntl.flock(lock, fcntl.LOCK_EX | fcntl.LOCK_NB)
                if (lock.read(len(MARK) + 1) == MARK and os.path.samestat(info, child.lstat())
                        and shutil.rmtree.avoids_symlink_attacks):
                    shutil.rmtree(child)
        except OSError:
            continue


@contextmanager
def scratch(excluded, warn, parent=None):
    managed = os.environ.get("KB_SCANNER_SCRATCH_PARENT") if parent is None else None
    if managed is not None:
        parent = Path(managed)
        try:
            info = parent.lstat()
            if (not parent.is_absolute() or parent.resolve(strict=True) != parent
                    or not stat.S_ISDIR(info.st_mode) or info.st_uid != os.getuid()
                    or stat.S_IMODE(info.st_mode) != 0o700):
                raise ResourceFailure("scratch-unavailable")
        except (OSError, RuntimeError) as exc:
            raise ResourceFailure("scratch-unavailable") from exc
    base = Path(parent or tempfile.gettempdir()).resolve()
    root = base / f"kb-scanner-{os.getuid()}"
    ready = False
    try:
        for entry in excluded:
            path = Path(entry).resolve()
            boundary = base if managed is not None else root
            if boundary.is_relative_to(path) or path.is_relative_to(boundary):
                raise ResourceFailure("scratch-unavailable")
        root.mkdir(mode=0o700, exist_ok=True)
        info = root.lstat()
        if not stat.S_ISDIR(info.st_mode) or info.st_uid != os.getuid() or info.st_mode & 0o077:
            raise ResourceFailure("scratch-unavailable")
        reclaim(root, time.time())
        space(root)
        directory = Path(tempfile.mkdtemp(dir=root, prefix="run-"))
        try:
            lock = (directory / ".owner").open("xb")
            with lock:
                fcntl.flock(lock, fcntl.LOCK_EX)
                # Java FileChannel uses POSIX record locks, independent of flock.
                if managed is not None:
                    fcntl.lockf(lock, fcntl.LOCK_EX | fcntl.LOCK_NB)
                lock.write(MARK)
                lock.flush()
                ready = True
                try:
                    with local_runtime(directory):
                        yield directory
                finally:
                    try:
                        shutil.rmtree(directory)
                    except OSError:
                        warn("scratch-cleanup")
        finally:
            if not ready:
                shutil.rmtree(directory, ignore_errors=True)
    except OSError as exc:
        if ready:
            raise
        raise ResourceFailure("scratch-full" if exc.errno == errno.ENOSPC else "scratch-unavailable") from exc

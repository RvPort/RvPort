"""使用独立子进程验证内核拒绝输入修改；不降权测试进程本身。"""
import importlib.util
import os
from pathlib import Path
import subprocess
import sys
import tempfile
from unittest.mock import patch

import pytest

SCRIPT = Path(__file__).parents[2] / "main/resources/agentruntime/report_review_sandbox.py"
spec = importlib.util.spec_from_file_location("report_review_sandbox", SCRIPT)
sandbox = importlib.util.module_from_spec(spec)
spec.loader.exec_module(sandbox)


def test_real_child_reads_bound_source_but_cannot_write_truncate_delete_or_read_worker_secret():
    with tempfile.TemporaryDirectory(prefix="report-sandbox-test-") as root:
        workspace = Path(root)
        (workspace / "input").mkdir()
        (workspace / "source").mkdir()
        (workspace / "source/a.c").write_text("original")
        (workspace / "input/data.json").write_text("{}")
        with tempfile.NamedTemporaryFile(prefix="report-worker-secret-") as secret:
            secret.write(b"private")
            secret.flush()
            code = """
import os,pathlib
p=pathlib.Path('source/a.c')
assert p.read_text()=='original'
assert 'RVPORT_DATABASE_PASSWORD' not in os.environ
for action in [lambda:p.write_text('changed'),lambda:os.truncate(p,0),lambda:p.unlink(),lambda:p.chmod(0o777),lambda:open(os.environ.get('FORBIDDEN','/nonexistent')).read()]:
    try: action()
    except (PermissionError,FileNotFoundError): pass
    else: raise AssertionError('forbidden operation succeeded')
pathlib.Path('output/result.json').write_text('ok')
pathlib.Path(os.environ['HOME'],'cache').write_text('cache')
"""
            env = dict(os.environ, RVPORT_REPORT_REVIEW_SANDBOX=root, RVPORT_DATABASE_PASSWORD="fake",
                       FORBIDDEN=secret.name)
            code += "\ntry:\n    open(" + repr(secret.name) + ").read()\nexcept PermissionError:\n    pass\nelse:\n    raise AssertionError('worker secret readable')\n"
            result = subprocess.run([sys.executable, str(SCRIPT.resolve()), sys.executable, "-c", code],
                                    cwd=root, env=env, text=True, capture_output=True, timeout=20)
        assert result.returncode == 0, result.stderr
        assert (workspace / "source/a.c").read_text() == "original"
        assert (workspace / "output/result.json").read_text() == "ok"


def test_rejects_symlinks_and_nonroot_without_fallback(tmp_path):
    (tmp_path / "link").symlink_to("/etc/passwd")
    with pytest.raises(ValueError, match="PATH_UNSAFE"):
        sandbox.protect(tmp_path)
    with patch.object(sandbox.os, "geteuid", return_value=1):
        with pytest.raises(RuntimeError, match="SANDBOX_UNAVAILABLE"):
            sandbox.restrict(tmp_path)


def test_dsh_runtime_links_are_readonly_installed_packages_only(tmp_path):
    runtime = tmp_path / '.runtime'
    cache = runtime / '.dsh/profiles/node_modules'
    cache.mkdir(parents=True)
    installed = tmp_path / 'installed'
    package = installed / 'yaml'
    package.mkdir(parents=True)
    package.chmod(0o755)
    link = cache / 'yaml'
    link.symlink_to(package)
    with patch.object(sandbox, 'DEPENDENCIES', installed):
        sandbox.protect(runtime, True, runtime)
        assert package.stat().st_mode & 0o777 == 0o755
        (cache / 'optional').symlink_to(installed / 'optional')
        nested = installed / 'parent/node_modules/nested'
        nested.mkdir(parents=True)
        (cache / 'nested').symlink_to(nested)
        sandbox.protect(runtime, True, runtime)
        assert not sandbox.trusted_dependency_link(cache, runtime)
        assert not sandbox.trusted_dependency_link(link, None)
        assert not sandbox.trusted_dependency_link(tmp_path / 'outside', runtime)
        link.unlink()
        link.symlink_to(tmp_path / 'missing')
        assert not sandbox.trusted_dependency_link(link, runtime)
        link.unlink()
        link.symlink_to(tmp_path)
        assert not sandbox.trusted_dependency_link(link, runtime)
        link.unlink()
        other = installed / 'other'
        other.mkdir()
        link.symlink_to(other)
        with pytest.raises(ValueError, match='PATH_UNSAFE'):
            sandbox.protect(runtime, True, runtime)


def test_migration_child_can_edit_source_but_not_git_inputs_or_other_projects(tmp_path):
    workspace = tmp_path / "migration"
    for part in ("input", "baseline", "source", ".opencode", ".git"):
        (workspace / part).mkdir(parents=True)
    for part in ("input", "baseline", "source", ".git"):
        (workspace / part / "probe").write_text("original")
    for part in ("source", "baseline"):
        (workspace / part / "alias").symlink_to("probe")
        (workspace / part / "back").symlink_to(".")
        (workspace / part / "loop").symlink_to("loop")
        (workspace / part / "dangling").symlink_to("missing")
    executable = workspace / "source/build.sh"
    executable.write_text("#!/bin/sh\nexit 0\n")
    executable.chmod(0o755)
    secret = tmp_path / "other-project"
    secret.write_text("private")
    code = """
from pathlib import Path
import os
assert Path('source/probe').read_text() == 'original'
Path('source/alias').write_text('edited')
assert Path('source/back/probe').read_text() == 'edited'
assert Path('baseline/alias').read_text() == 'original'
assert os.readlink('source/loop') == 'loop'
assert os.access('source/build.sh', os.X_OK)
for name in ('input/probe', 'baseline/probe'):
    assert Path(name).read_text() == 'original'
    try: Path(name).write_text('corrupt')
    except PermissionError: pass
    else: raise AssertionError('immutable input writable')
for name in ('.git/probe', SECRET):
    try: Path(name).read_text()
    except PermissionError: pass
    else: raise AssertionError('private data readable')
Path('output/result').write_text('ok')
assert 'RVPORT_DATABASE_PASSWORD' not in os.environ
""".replace('SECRET', repr(str(secret)))
    # tmp_path 的父目录权限不构成测试的唯一防线；子进程以 cwd 读取受 Landlock 管理的路径。
    env = dict(os.environ, RVPORT_REPORT_REVIEW_SANDBOX=str(workspace), RVPORT_SANDBOX_WRITABLE_SOURCE="1",
               RVPORT_DATABASE_PASSWORD="fake")
    result = subprocess.run([sys.executable, str(SCRIPT.resolve()), sys.executable, "-c", code], cwd=workspace,
                            env=env, capture_output=True, text=True, timeout=20)
    assert result.returncode == 0, result.stderr
    assert (workspace / "source/probe").read_text() == "edited"
    assert (workspace / ".git/probe").read_text() == "original"


def test_rejects_aliased_tree_roots_and_output_before_permissions_change(tmp_path):
    real = tmp_path / "real"
    real.mkdir()
    alias = tmp_path / "source"
    alias.symlink_to(real)
    with pytest.raises(ValueError):
        sandbox.protect(alias, source_tree=True)
    (tmp_path / "output").symlink_to(real)
    with patch.dict(os.environ, RVPORT_SANDBOX_WRITABLE_SOURCE="1"), pytest.raises(ValueError):
        sandbox.restrict(tmp_path)
    assert not list(real.iterdir())


def test_missing_configuration_and_kernel_failure_are_explicit():
    with patch.dict(os.environ, {}, clear=True):
        assert sandbox.main([]) == 126
        assert sandbox.main(["cmd"]) == 126
    with pytest.raises(OSError, match="SANDBOX_UNAVAILABLE"):
        sandbox.checked(-1)
    assert sandbox.checked(3) == 3
    with patch.dict(os.environ, {"RVPORT_REPORT_REVIEW_SANDBOX": "/fake"}, clear=True), \
            patch.object(sandbox, "restrict", side_effect=OSError("not supported")):
        assert sandbox.main(["cmd"]) == 126


def test_main_preserves_model_configuration_without_proxy_state():
    with patch.dict(os.environ, {"RVPORT_REPORT_REVIEW_SANDBOX": "/workspace", "RVPORT_OCX_HOME": "/proxy",
                                "RVPORT_AGENT_API_KEY": "fake-model", "RVPORT_DATABASE_PASSWORD": "fake-db"}, clear=True), \
            patch.object(sandbox, "restrict") as restrict, patch.object(sandbox.os, "execvp", side_effect=RuntimeError):
        assert sandbox.main(["agent", "arg"]) == 126
        restrict.assert_called_once_with("/workspace")
        assert "RVPORT_OCX_HOME" not in os.environ
        assert os.environ["RVPORT_AGENT_API_KEY"] == "fake-model"
        assert "RVPORT_DATABASE_PASSWORD" not in os.environ


def test_control_descriptor_cannot_be_inherited_by_agent_and_only_writes_fixed_code(tmp_path):
    status = tmp_path / 'status'
    fd = os.open(status, os.O_WRONLY | os.O_CREAT, 0o600)
    with patch.dict(os.environ, {'RVPORT_REPORT_REVIEW_SANDBOX': '/fixture', 'RVPORT_AGENT_STATUS_FD': str(fd)}, clear=True), \
            patch.object(sandbox, 'restrict', side_effect=OSError('PRIVATE detail')):
        assert sandbox.main(['agent']) == 126
        assert 'RVPORT_AGENT_STATUS_FD' not in os.environ
    assert status.read_text() == 'REPORT_AI_SANDBOX_UNAVAILABLE\n'
    with pytest.raises(OSError):
        os.fstat(fd)


def test_self_test_runs_without_credentials_and_classifies_exit_codes():
    from types import SimpleNamespace
    for exit_code, expected in [(0, 0), (126, 126), (1, 125)]:
        with patch.object(sandbox.subprocess, "run", return_value=SimpleNamespace(returncode=exit_code)) as run:
            assert sandbox.main(["--self-test"]) == expected
            args, kwargs = run.call_args
            assert kwargs["timeout"] == 8
            assert set(kwargs["env"]) == {"PATH", "RVPORT_REPORT_REVIEW_SANDBOX"}
            assert "--self-test" not in args[0]
    for failure in [OSError("missing python"), subprocess.TimeoutExpired("probe", 8)]:
        with patch.object(sandbox.subprocess, "run", side_effect=failure):
            assert sandbox.self_test() == 125


def test_real_self_test_reports_the_same_actual_sandbox_capability():
    result = subprocess.run([sys.executable, str(SCRIPT), "--self-test"], capture_output=True, timeout=15)
    assert result.returncode == 0, result.stderr.decode()


@pytest.mark.parametrize("abi", [1, 2, 3])
def test_rules_cover_read_and_write_scopes_for_supported_abis(tmp_path, abi):
    from unittest.mock import Mock
    workspace = tmp_path / "workspace"
    (workspace / "input").mkdir(parents=True)
    (workspace / "source").mkdir()
    (workspace / "input/data").write_text("fixed")
    proxy = tmp_path / "proxy"
    proxy.mkdir()
    (proxy / "config").write_text("private runtime state")
    libc = Mock()
    def syscall(number, *args):
        if number == 444 and args == (0, 0, 1):
            return abi
        if number == 444:
            return os.open('/dev/null', os.O_RDONLY)
        return 0
    libc.syscall.side_effect = syscall
    libc.prctl.return_value = 0
    with patch.object(sandbox.ctypes, "CDLL", return_value=libc), patch.object(sandbox.os, "setuid") as uid, \
            patch.object(sandbox.os, "setgid"), patch.object(sandbox.os, "setgroups"), patch.dict(os.environ):
        sandbox.restrict(workspace)
        assert (workspace / ".runtime/codex").is_dir()
        assert (proxy / "config").stat().st_uid != sandbox.UID
        uid.assert_called_once_with(65534)
        libc.prctl.assert_called_once_with(38, 1, 0, 0, 0)
        assert (workspace / "input/data").stat().st_mode & 0o777 == 0o444
        assert os.environ["HOME"] == str(workspace / ".runtime")

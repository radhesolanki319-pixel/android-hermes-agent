#!/usr/bin/env python3
"""SSH environment oracle — Kotlin vs asal Python (tools/environments/*).

Asal `ssh.py`, `base.py`, `base_output.py`, `base_session_env.py`, `base_wait.py`,
`remote_common.py`, `local_env_policy.py`, `file_sync.py`, `streams.py`,
`path_utils.py`, `terminal_tool_sudo.py`, `terminal_tool_macos_open.py` aur
`tool_output_truncate.py` ko importlib se load karta hai; bhari dependencies
(hermes_cli.*, gateway.*, agent.*) stub modules hain. Har case ke liye
`CASE|name|json` print karta hai — wahi tags `Main.kt` bhi print karta hai.
"""
import importlib.util
import json
import os
import re
import shutil
import sys
import tempfile
import threading
import types
from pathlib import Path

HERE = os.path.dirname(os.path.abspath(__file__))
REPO = os.path.abspath(os.path.join(HERE, "../../../sources/hermes/repo"))
HERMES_HOME = tempfile.mkdtemp(prefix="oracle-hermes-home-")
sys.dont_write_bytecode = True


def emit(tag, value):
    print("CASE|" + tag + "|" + json.dumps(value, ensure_ascii=False))


def stub_module(name, **attrs):
    mod = types.ModuleType(name)
    for key, val in attrs.items():
        setattr(mod, key, val)
    sys.modules[name] = mod
    return mod


def make_pkg(name, path):
    mod = types.ModuleType(name)
    mod.__path__ = [path]
    sys.modules[name] = mod
    return mod


def load(name, path):
    spec = importlib.util.spec_from_file_location(name, path)
    mod = importlib.util.module_from_spec(spec)
    sys.modules[name] = mod
    spec.loader.exec_module(mod)
    return mod


TRUTHY = {"1", "true", "yes", "on"}


def _truthy(value, default=False):
    if value is None:
        return default
    if isinstance(value, str):
        return value.strip().lower() in TRUTHY
    return bool(value)


# --- stubs ---
stub_module("utils", env_var_enabled=lambda name, default="": _truthy(os.environ.get(name, default)))

stub_module(
    "hermes_constants",
    get_hermes_home=lambda: Path(HERMES_HOME),
    get_default_hermes_root=lambda: Path(HERMES_HOME),
    get_hermes_dir=lambda: Path(HERMES_HOME),
    hermes_home_key=lambda path=None: str(path or HERMES_HOME),
    # display form: asal hermes_constants.display_hermes_home() expanded path deta hai;
    # Kotlin tip me "~/.hermes" display form use karta hai — oracle usi form se milata hai.
    display_hermes_home=lambda: "~/.hermes",
)

_LEFT_CORE = []


class _Feature:
    def __init__(self, secret_env, private_env):
        self.secret_env = secret_env
        self.private_env = private_env


stub_module("hermes_cli.left_core_migration", LEFT_CORE=_LEFT_CORE)
stub_module("hermes_cli.auth", PROVIDER_REGISTRY={})
stub_module(
    "hermes_cli.config",
    OPTIONAL_ENV_VARS={},
    CORE_DECLARED_ENV_NAMES=set(),
    PLATFORM_SECRET_ENV_SUFFIXES=("_TOKEN", "_SECRET", "_KEY", "_PASSWORD"),
    load_env=lambda: {},
    load_config=lambda: {},
    platform_manifest_secret_envs=lambda source="bundled", strict=True: set(),
    platform_manifest_secret_scan=lambda home: (set(), True),
    platform_manifest_stamp=lambda home: "stub-stamp",
)
stub_module("hermes_cli.profile_channels", config_env_table_keys=lambda: [])
stub_module("hermes_cli._subprocess_compat", windows_hide_flags=lambda: 0)


class _PlatformRegistry:
    def required_env_names(self):
        return []

    def registered_names(self):
        return []


stub_module("gateway.platform_registry", platform_registry=_PlatformRegistry())
stub_module("gateway.session_context", get_session_env=lambda name, default="": default)

_MULTIPLEX = {"active": False}
_PASSTHROUGH = {"names": set()}


def _is_global_env(name):
    if name in {"GATEWAY_RELAY_WAKE_URL", "GATEWAY_RELAY_DISPLAY_NAME"}:
        return True
    return name.startswith(("HERMES_KANBAN_", "HERMES_TELEGRAM_", "TERMINAL_"))


stub_module(
    "agent.secret_scope",
    is_multiplex_active=lambda: _MULTIPLEX["active"],
    _is_global_env=_is_global_env,
    get_secret=lambda name, default=None: os.environ.get(name, default),
    current_secret_scope=lambda: None,
)
stub_module("agent.terminal_env_registry", plugin_strip_env_keys=lambda: frozenset())
stub_module("agent.delegation_context", is_delegated_child_context=lambda: False)


class _Bounded:
    def __init__(self, value, timed_out=False):
        self.value = value
        self.timed_out = timed_out


stub_module(
    "agent.deadline",
    run_bounded_sync=lambda fn, bound_s, label="", on_timeout=None: _Bounded(fn()),
    kill_process_tree=lambda pid: None,
)
stub_module(
    "tools.env_passthrough",
    get_all_passthrough=lambda: frozenset(_PASSTHROUGH["names"]),
    resolve_passthrough_value=lambda name, fallback=None: fallback,
)
stub_module(
    "tools.credential_files",
    get_credential_file_mounts=lambda: [
        {"host_path": "/home/u/.hermes/credentials/a.json",
         "container_path": "/root/.hermes/credentials/a.json"},
    ],
    iter_skills_files=lambda container_base="/root/.hermes": [
        {"host_path": "/home/u/.hermes/skills/s.md",
         "container_path": container_base + "/skills/s.md"},
    ],
    iter_cache_files=lambda container_base="/root/.hermes": [],
)
stub_module("tools.tool_output_limits", get_max_bytes=lambda: 50000)
stub_module(
    "tools.spill_safety",
    ensure_spill_dir=lambda p, private=True: os.makedirs(p, exist_ok=True),
    open_exclusive=lambda path, private=True, errors="replace": open(path, "w", encoding="utf-8", errors=errors),
)
stub_module(
    "tools.terminal_tool",
    _get_sudo_password_callback=lambda: None,
    _current_session_key=lambda: None,
)
stub_module("tools.approval_context", _is_single_query_approval_context=lambda: False)
stub_module("psutil", pid_exists=lambda pid: os.path.exists("/proc/%d" % pid))

# interrupt stub (asal semantics: thread-id sets)
_INT_THREADS = set()
_INT_REASONS = {}
_YIELD_THREADS = set()
_INT_LOCK = threading.Lock()


def _set_interrupt(active, thread_id=None, reason=None):
    tid = thread_id if thread_id is not None else threading.current_thread().ident
    with _INT_LOCK:
        if active:
            _INT_THREADS.add(tid)
        else:
            _INT_THREADS.discard(tid)
        if active and reason:
            _INT_REASONS[tid] = reason
        else:
            _INT_REASONS.pop(tid, None)
        if not active:
            _YIELD_THREADS.discard(tid)


def _is_thread_interrupted(thread_id):
    if thread_id is None:
        return False
    with _INT_LOCK:
        return thread_id in _INT_THREADS


def _is_interrupted():
    return _is_thread_interrupted(threading.current_thread().ident)


def _request_yield(thread_id):
    with _INT_LOCK:
        _YIELD_THREADS.add(thread_id)


def _is_thread_yield_requested(thread_id):
    if thread_id is None:
        return False
    with _INT_LOCK:
        return thread_id in _YIELD_THREADS


def _consume_yield(thread_id):
    if thread_id is None:
        return False
    with _INT_LOCK:
        if thread_id in _YIELD_THREADS:
            _YIELD_THREADS.discard(thread_id)
            return True
        return False


stub_module(
    "tools.interrupt",
    set_interrupt=_set_interrupt,
    is_interrupted=_is_interrupted,
    is_thread_interrupted=_is_thread_interrupted,
    request_yield=_request_yield,
    is_thread_yield_requested=_is_thread_yield_requested,
    consume_yield=_consume_yield,
    run_if_not_interrupted=lambda cb: False,
    get_interrupt_reason=lambda: None,
    clear_current_thread_interrupt=lambda: _set_interrupt(False),
)

# parent packages
make_pkg("tools", os.path.join(REPO, "tools"))
make_pkg("tools.environments", os.path.join(REPO, "tools", "environments"))
make_pkg("hermes_cli", os.path.join(REPO, "hermes_cli"))
make_pkg("gateway", os.path.join(REPO, "gateway"))
make_pkg("agent", os.path.join(REPO, "agent"))

# real modules
truncate = load("tools.tool_output_truncate", os.path.join(REPO, "tools", "tool_output_truncate.py"))
bse = load("tools.environments.base_session_env", os.path.join(REPO, "tools", "environments", "base_session_env.py"))
path_utils = load("tools.environments.path_utils", os.path.join(REPO, "tools", "environments", "path_utils.py"))
base_wait = load("tools.environments.base_wait", os.path.join(REPO, "tools", "environments", "base_wait.py"))
base_output = load("tools.environments.base_output", os.path.join(REPO, "tools", "environments", "base_output.py"))
base = load("tools.environments.base", os.path.join(REPO, "tools", "environments", "base.py"))
policy = load("tools.environments.local_env_policy", os.path.join(REPO, "tools", "environments", "local_env_policy.py"))
remote_common = load("tools.environments.remote_common", os.path.join(REPO, "tools", "environments", "remote_common.py"))
file_sync = load("tools.environments.file_sync", os.path.join(REPO, "tools", "environments", "file_sync.py"))
streams = load("tools.environments.streams", os.path.join(REPO, "tools", "environments", "streams.py"))
ssh = load("tools.environments.ssh", os.path.join(REPO, "tools", "environments", "ssh.py"))
sudo_mod = load("tools.terminal_tool_sudo", os.path.join(REPO, "tools", "terminal_tool_sudo.py"))
macos_mod = load("tools.terminal_tool_macos_open", os.path.join(REPO, "tools", "terminal_tool_macos_open.py"))

# docker/singularity stubs (streams.exec_prefix inhe lazily import karta hai)
stub_module("tools.environments.docker", DockerEnvironment=type("DockerEnvironment", (), {}))
stub_module("tools.environments.singularity", SingularityEnvironment=type("SingularityEnvironment", (), {}))

# ============================ fakes & helpers ============================
import base64
import io
import subprocess

SID_RE = re.compile(r"(hermes-snap-|__HERMES_CWD_|HERMES_STDIN_|__HERMES_FETCH_)[0-9a-f]{12}")


def norm(text, ctrl_dir=None):
    if text is None:
        return None
    if isinstance(text, list):
        return [norm(t, ctrl_dir) for t in text]
    if isinstance(text, dict):
        return {k: norm(v, ctrl_dir) for k, v in text.items()}
    if isinstance(text, str):
        text = SID_RE.sub(lambda m: m.group(1) + "SID", text)
        if ctrl_dir:
            text = text.replace(ctrl_dir, "CTRL")
        return text
    return text


def basename(path):
    return os.path.basename(str(path))


class FakePopen:
    """subprocess.Popen jaisa fake — stdout ek asal pipe (drain thread ke liye)."""

    def __init__(self, stdout_text="", rc=0, stderr_bytes=b""):
        self.returncode = rc
        self.killed = False
        self.pid = 4242
        r, w = os.pipe()
        os.write(w, stdout_text.encode())
        os.close(w)
        self.stdout = os.fdopen(r, "r", encoding="utf-8", errors="replace")
        self.stderr = io.BytesIO(stderr_bytes)
        self.stdin = None
        self._hermes_stdin_thread = None
        self._hermes_stdin_errors = []

    def poll(self):
        return self.returncode

    def kill(self):
        self.killed = True

    def wait(self, timeout=None):
        return self.returncode

    def communicate(self, timeout=None):
        return b"", self.stderr.getvalue()


class FakeSyncManager:
    instances = []

    def __init__(self, *args, **kwargs):
        self.kwargs = kwargs
        self.calls = []
        FakeSyncManager.instances.append(self)

    def sync(self, force=False):
        self.calls.append(["sync", force])

    def sync_back(self):
        self.calls.append(["sync_back"])

    def plan_sync(self):
        return []


# --- run_capture fake: command text ke hisaab se canned jawab ---
RUN_CAPTURE_RECORD = []


def fake_run_capture(cmd, timeout=None, **kw):
    RUN_CAPTURE_RECORD.append([list(cmd), timeout])
    text = " ".join(cmd)
    if "echo 'SSH connection established'" in text:
        return subprocess.CompletedProcess(cmd, 0, "", "")
    if "echo $HOME" in text:
        return subprocess.CompletedProcess(cmd, 0, "/home/u\n", "")
    if "mkdir" in text:
        return subprocess.CompletedProcess(cmd, 0, "", "")
    if "tar cf -" in text:
        return subprocess.CompletedProcess(cmd, 0, "", "")
    return subprocess.CompletedProcess(cmd, 0, "", "")


# --- _popen_bash fake: command se markers nikaal kar canned stdout banao ---
POPEN_RECORD = []


def fake_popen_bash(cmd, stdin_data=None, **kwargs):
    POPEN_RECORD.append([list(cmd), stdin_data, kwargs.get("env") is not None])
    cmd_text = cmd[-1] if cmd else ""
    out = ""
    m_fetch = re.search(r"__HERMES_FETCH_[0-9a-f]{12}__", cmd_text)
    m_cwd = re.search(r"__HERMES_CWD_[0-9a-f]{12}__", cmd_text)
    # Asal shell shape: fetch marker lines, phir CWD marker block
    # "MARKER\n/root\nMARKER\n" (printf %s\n + pwd + printf).
    if m_fetch:
        out += m_fetch.group(0) + "\n" + base64.b64encode(b"hello file").decode() + "\n" + m_fetch.group(0) + "\n"
    elif m_cwd:
        out += "hello\n"
    if m_cwd:
        out += m_cwd.group(0) + "\n/root\n" + m_cwd.group(0) + "\n"
    return FakePopen(out, rc=0)


def make_env(host="example.com", user="u", port=2222, key="/home/u/.ssh/id",
             probe_only=False, sync_files=False):
    """Fake transport ke saath SSHEnvironment banao."""
    orig_ensure = ssh._ensure_ssh_available
    orig_run_capture = ssh.run_capture
    orig_popen = ssh._popen_bash
    orig_sync = ssh.FileSyncManager
    orig_loader = ssh._load_hermes_env_vars
    ssh._ensure_ssh_available = lambda: None
    ssh.run_capture = fake_run_capture
    ssh._popen_bash = fake_popen_bash
    ssh.FileSyncManager = FakeSyncManager
    ssh._load_hermes_env_vars = lambda: {}
    try:
        env = ssh.SSHEnvironment(host, user, port=port, key_path=key,
                                 probe_only=probe_only, sync_files=sync_files)
        return env
    finally:
        ssh._ensure_ssh_available = orig_ensure
        ssh.run_capture = orig_run_capture
        ssh._popen_bash = orig_popen
        ssh.FileSyncManager = orig_sync
        ssh._load_hermes_env_vars = orig_loader


# ============================ cases ============================
def main():
    # --- SessionEnv ---
    emit("sessionenv_cwd_marker", bse._cwd_marker("abc123"))
    emit("sessionenv_cwd_marker_printf", bse._cwd_marker_printf("__HERMES_CWD_abc__"))
    emit("sessionenv_export_dump", bse._export_dump_excluding_session_vars(
        '"$__hermes_snap_tmp"', ["FOO", "BAR"]))
    emit("sessionenv_export_dump_empty", bse._export_dump_excluding_session_vars(
        '"$__hermes_snap_tmp"', []))
    emit("sessionenv_snapshot_bootstrap", bse._snapshot_bootstrap_script(
        excluded_names=["FOO"], quoted_cwd="'/home/u'",
        quoted_snap="'/tmp/hermes-snap-abc.sh'",
        snap_tmp_template="'/tmp/hermes-snap-abc.sh.tmp.XXXXXXXXXX'",
        cwd_marker="__HERMES_CWD_abc__"))
    emit("sessionenv_save_restore", bse._passthrough_save_restore(["FOO", "BAR"]))
    emit("sessionenv_wrap_ready", bse._wrap_command_script(
        "echo hi", quoted_cwd="'/home/u'", quoted_snap="'/tmp/hermes-snap-abc.sh'",
        snap_tmp_template="'/tmp/hermes-snap-abc.sh.tmp.XXXXXXXXXX'",
        cwd_marker="__HERMES_CWD_abc__", snapshot_ready=True, passthrough_names=["FOO"]))
    emit("sessionenv_wrap_not_ready", bse._wrap_command_script(
        "echo hi", quoted_cwd="'/home/u'", quoted_snap="'/tmp/hermes-snap-abc.sh'",
        snap_tmp_template="'/tmp/hermes-snap-abc.sh.tmp.XXXXXXXXXX'",
        cwd_marker="__HERMES_CWD_abc__", snapshot_ready=False, passthrough_names=[]))
    emit("sessionenv_wrap_quote", bse._wrap_command_script(
        "echo 'it' && ls", quoted_cwd="'/home/u'", quoted_snap="'/tmp/hermes-snap-abc.sh'",
        snap_tmp_template="'/tmp/hermes-snap-abc.sh.tmp.XXXXXXXXXX'",
        cwd_marker="__HERMES_CWD_abc__", snapshot_ready=True, passthrough_names=[]))
    emit("sessionenv_split_cwd", [
        bse._split_cwd_marker("hello\n__HERMES_CWD_abc__/root__HERMES_CWD_abc__\n", "__HERMES_CWD_abc__"),
        bse._split_cwd_marker("no marker here", "__HERMES_CWD_abc__"),
        bse._split_cwd_marker("__HERMES_CWD_abc____HERMES_CWD_abc__", "__HERMES_CWD_abc__"),
        bse._split_cwd_marker("a\n__HERMES_CWD_abc__/a b/c__HERMES_CWD_abc__\nb", "__HERMES_CWD_abc__"),
    ])
    import shlex as _shlex
    emit("sessionenv_shell_quote", [_shlex.quote(s) for s in
          ["simple", "with space", "it's", "", "a$b", 'a"b', "safe-._:/", "a;b", "x\ny"]])
    emit("sessionenv_shell_join", [_shlex.join(["echo", "a b", "it's"]),
                                   _shlex.join([]), _shlex.join(["ls", "-la"])])

    # --- EnvPolicy ---
    emit("policy_internal_secret", [policy._is_hermes_internal_secret(k) for k in
          ["GATEWAY_RELAY_SECRET", "GATEWAY_RELAY_KEY", "GATEWAY_RELAY_TOKEN",
           "GATEWAY_RELAY_DISPLAY_NAME", "AUXILIARY_FOO_API_KEY", "AUXILIARY_FOO_BASE_URL",
           "AUXILIARY_FOO_OTHER", "FOO", "GATEWAY_RELAY_WAKE_URL"]])
    emit("policy_blocklist", [policy._is_provider_env_blocklisted(k, frozenset()) for k in
          ["OPENAI_API_KEY", "openai_api_key", "ANTHROPIC_API_KEY", "FOO_BAR",
           "MSGRAPH_CLIENT_SECRET", "QQ_STT_API_KEY", "AWS_BEARER_TOKEN_BEDROCK"]])
    emit("policy_blocklist_registered", [
        policy._is_provider_env_blocklisted("MY_CUSTOM_SECRET", frozenset({"MY_CUSTOM_SECRET"})),
        policy._is_provider_env_blocklisted("MY_CUSTOM_SECRET", frozenset()),
        policy._is_provider_env_blocklisted("my_custom_secret", frozenset({"MY_CUSTOM_SECRET"})),
    ])
    emit("policy_buzz", [policy._matches_terminal_first_party_prefix(n) for n in
          ["BUZZ_FOO", "buzz_foo", "BUZZ", "FOO_BUZZ"]])
    emit("policy_gate", [policy.is_profile_gate_env(n, frozenset({"DISCORD", "TELEGRAM"})) for n in
          ["DISCORD_ALLOWED_CHANNELS", "TELEGRAM_ALLOW_ALL_USERS", "GATEWAY_ALLOWED_USERS",
           "FOO_ALLOWED_CHANNELS", "DISCORD_FOO", "SLACK_ALLOWED_CHANNELS"]])
    env_map = {"DISCORD_ALLOWED_CHANNELS": "x", "FOO": "y", "TELEGRAM_ALLOW_ALL_USERS": "z"}
    emit("policy_strip_gate", policy.strip_profile_gate_env(dict(env_map)))

    # --- RemoteCommon ---
    emit("remote_prepend_unset", [
        remote_common.prepend_unset("echo hi", []),
        remote_common.prepend_unset("echo hi", ["B", "A"]),
        remote_common.prepend_unset("echo hi", ["FOO BAR"]),
    ])
    emit("remote_bash_argv", [remote_common.bash_argv("echo hi", False),
                              remote_common.bash_argv("echo hi", True)])
    _PASSTHROUGH["names"] = {"FOO", "OPENAI_API_KEY", "GATEWAY_RELAY_SECRET", "MISSING_KEY", "BAR"}
    os.environ["FOO"] = "from-process"
    _MULTIPLEX["active"] = True
    vals, unset = remote_common.resolve_passthrough_env(
        explicit_forward=["EXPLICIT_KEY"],
        hermes_env_loader=lambda: {"BAR": "from-hermes", "MISSING_KEY": "", "EXPLICIT_KEY": "exp"})
    emit("remote_resolve_passthrough", [vals, sorted(unset)])
    _MULTIPLEX["active"] = False
    vals2, unset2 = remote_common.resolve_passthrough_env(
        hermes_env_loader=lambda: {"BAR": "from-hermes"})
    emit("remote_resolve_passthrough_nomux", [vals2, sorted(unset2)])
    del os.environ["FOO"]
    _PASSTHROUGH["names"] = set()
    emit("remote_client_env_with", [
        remote_common.client_env_with({}),
        {k: v for k, v in (remote_common.client_env_with({"AAA": "1"}) or {}).items() if k == "AAA"},
    ])
    emit("remote_run_capture", [
        (lambda r: [r.returncode, r.stdout])(remote_common.run_capture(["echo", "hi"], timeout=10)),
        (lambda r: [r.returncode])(remote_common.run_capture(["false"], timeout=10)),
    ])

    # --- Sudo ---
    emit("sudo_looks_like_env", [sudo_mod._looks_like_env_assignment(t) for t in
          ["FOO=bar", "FOO=", "=bar", "1FOO=x", "FOO_BAR=1", "FOO", "FOO-BAR=x"]])
    emit("sudo_read_shell_token", [sudo_mod._read_shell_token(c, s) for c, s in
          [("echo hi", 0), ("echo 'a b' rest", 5), ('echo "a\\"b" rest', 5),
           ("echo a\\ b rest", 5), ("echo 'unterminated", 5), ("echo ", 5)]])
    emit("sudo_scan_shell", [[list(e) for e in sudo_mod._scan_shell(c)] for c in
          ["echo a && sudo ls", "sudo ls | grep x", "echo 'sudo not' && sudo -u bob id",
           "A && B &", "FOO=1 sudo env"]])
    emit("sudo_shlex_split", [_shlex.split(t) for t in
                              ["sudo apt update", "sudo -u bob 'a b' c", "echo \"x y\""]])
    emit("sudo_rewrite", [sudo_mod._rewrite_real_sudo_invocations(c) for c in
          ["sudo apt update", "FOO=1 sudo env", "echo sudo; sudo ls",
           "sudo -u bob id && sudo whoami", "echo 'sudo fake'"]])
    emit("sudo_count", [sudo_mod._count_real_sudo_invocations(c) for c in
          ["sudo a && sudo b", "echo sudo", "sudo -S ls"]])
    emit("sudo_compound_bg", [sudo_mod._rewrite_compound_background(c) for c in
          ["A && B &", "A & B &", "A; B", "A && B", "A || B & C", "A && B & C && D &"]])
    os.environ["SUDO_PASSWORD"] = "pw123"
    emit("sudo_transform_pw", [list(sudo_mod._transform_sudo_command(c)) for c in
          ["sudo apt update", "sudo a && sudo b", "echo hi", None]])
    del os.environ["SUDO_PASSWORD"]
    emit("sudo_transform_nopw", [list(sudo_mod._transform_sudo_command(c)) for c in
          ["sudo apt update", "echo hi"]])
    os.environ["HERMES_GATEWAY_SESSION"] = "1"
    gw_fail = sudo_mod._handle_sudo_failure("sudo: a password is required", "gateway")
    gw_tty = sudo_mod._handle_sudo_failure("sudo: no tty present", "gateway")
    gw_ok = sudo_mod._handle_sudo_failure("all good", "gateway")
    del os.environ["HERMES_GATEWAY_SESSION"]
    local_fail = sudo_mod._handle_sudo_failure("sudo: a password is required", "local")
    sys.modules["agent.delegation_context"].is_delegated_child_context = lambda: True
    nouser_fail = sudo_mod._handle_sudo_failure("sudo: a password is required", "local")
    sys.modules["agent.delegation_context"].is_delegated_child_context = lambda: False
    emit("sudo_handle_failure", [gw_fail, gw_tty, gw_ok, local_fail, nouser_fail])
    emit("sudo_wrong_password", [sudo_mod._sudo_wrong_password_failure(o) for o in
          ["Sorry, try again.", "sudo: 3 incorrect password attempts", "ok",
           "sudo: a password is required", "SUDO: AUTHENTICATION FAILED"]])
    sudo_mod._set_cached_sudo_password("cached-pw")
    inv1 = sudo_mod._invalidate_cached_sudo_on_auth_failure("sudo ls", "sudo: 3 incorrect password attempts")
    inv_cache_after = sudo_mod._get_cached_sudo_password()
    sudo_mod._set_cached_sudo_password("cached-pw")
    inv2 = sudo_mod._invalidate_cached_sudo_on_auth_failure("sudo ls", "Sorry, try again.")
    inv3 = sudo_mod._invalidate_cached_sudo_on_auth_failure("echo hi", "sudo: 3 incorrect password attempts")
    os.environ["SUDO_PASSWORD"] = "pw123"
    inv4 = sudo_mod._invalidate_cached_sudo_on_auth_failure("sudo ls", "sudo: 3 incorrect password attempts")
    del os.environ["SUDO_PASSWORD"]
    sudo_mod._set_cached_sudo_password("")
    emit("sudo_invalidate_cached", [inv1, inv_cache_after, inv2, inv3, inv4])
    emit("macos_open", [macos_mod._transform_macos_open_command(c, system=s) for c, s in
          [("open /tmp/x.pdf", "Darwin"), ("open /tmp/x.pdf", "Linux"),
           ("open -a Safari https://example.com", "Darwin"),
           ("open --hide /tmp/x.pdf", "Darwin"), ("echo hi", "Darwin"),
           (None, "Darwin")]])
    emit("macos_open_ladder", macos_mod._build_macos_open_raise_ladder("Safari", "/tmp/x.pdf"))
    emit("macos_osascript", macos_mod._osascript_app("tell app \"X\" to activate"))

    # --- Truncate / collector ---
    emit("truncate_notice", [truncate.truncation_notice(100, 2000),
                             truncate.truncation_notice(0, 10),
                             truncate.truncation_notice(1234567, 7654321, label="TOOL")])
    emit("truncate_split", [truncate.head_tail_split(b) for b in [100, 101, 0, 1, 1000]])
    emit("truncate_head_tail", [
        truncate.truncate_head_tail("x" * 50, 100),
        truncate.truncate_head_tail("abcdefghij" * 30, 100),
        truncate.truncate_head_tail("a" * 1000, 100),
    ])
    col = base_output._BoundedOutputCollector(100)
    col.append("a" * 40)
    col.append("b" * 40)
    col.append("c" * 40)
    emit("collector_window", [col.render(), col.total_chars, col.buffered_chars])
    col2 = base_output._BoundedOutputCollector(100)
    col2.append("x" * 250)
    emit("collector_window2", [col2.render(), col2.total_chars])
    col3 = base_output._BoundedOutputCollector(100)
    col3.append("y" * 60)
    emit("collector_suffix", [col3.render(suffix="\n[done]"), col3.render(suffix="z" * 150)])
    spill_dir = tempfile.mkdtemp(prefix="oracle-spill-")
    spill_path = Path(spill_dir) / "out.log"
    col4 = base_output._BoundedOutputCollector(100, spill_path=spill_path)
    col4.append("s" * 250)
    rendered4 = col4.render()
    spill_text = spill_path.read_text() if spill_path.exists() else None
    fin4 = base_output._finalize_wait_result(col4, rendered4, 0)
    emit("collector_spill", [rendered4, fin4.get("output_total_chars"),
                             spill_text, spill_path.exists()])

    # --- PathUtils ---
    emit("path_sanitize", [path_utils.sanitize_task_id_for_path(t) for t in
          ["hello", "a/b/c", "a" * 200, "a b", "ünïcode", "", "a..b", "x" * 130]])


def main2():
    # --- base helpers (SSH env instance se) ---
    env = make_env()
    ctrl = str(env.control_dir)
    emit("base_quote_cwd", [base.BaseEnvironment._quote_cwd_for_cd(c) for c in
          ["~", "~/", "~/a b", "/tmp/x y", "", "/root", "~/.config/x y"]])
    emit("base_quote_shell_path", [env._quote_shell_path(p) for p in ["/tmp/a b", "/tmp/x"]])
    emit("base_snapshot_kwargs", norm(env._snapshot_script_kwargs("/home/u"), ctrl))
    emit("base_wrap_command", norm(env._wrap_command("echo hi", "/home/u"), ctrl))
    emit("base_embed_stdin", norm(base.BaseEnvironment._embed_stdin_heredoc("echo hi", "line1\nline2")))
    emit("base_redirect_stdin", [base.BaseEnvironment._redirect_stdin_from_file("echo hi", "/tmp/stage-1")])
    emit("base_python_repr", [repr(s) for s in ["/etc/passwd", "/root/.hermes", "simple", "a b"]])
    emit("base_sandbox_dir", norm(str(base.get_sandbox_dir()), HERMES_HOME))
    store_dir = tempfile.mkdtemp(prefix="oracle-store-")
    store = Path(store_dir) / "store.json"
    base._save_json_store(store, {"a": 1, "b": "x"})
    emit("base_json_store", [base._load_json_store(store),
                             base._load_json_store(Path("/nonexistent/x.json")),
                             base._load_json_store(Path(store_dir) / "nope.json")])
    emit("ssh_env_init", [env._snapshot_ready, env.cwd, basename(env.control_socket),
                          env._remote_home, env._remote_home_detected])
    # probe_only constructor: sirf establish, apna per-instance socket
    probe = make_env(probe_only=True)
    emit("ssh_env_probe", [probe._snapshot_ready, getattr(probe, "_remote_home", "") == "",
                           basename(probe.control_socket) != basename(env.control_socket)])

    # --- Interrupt ---
    import tools.interrupt as _int
    tid = threading.current_thread().ident
    _int.set_interrupt(True, reason="test")
    a1 = _int.is_interrupted()
    _int.set_interrupt(False)
    a2 = _int.is_interrupted()
    _int.request_yield(tid)
    a3 = _int.is_thread_yield_requested(tid)
    a4 = _int.consume_yield(tid)
    a5 = _int.is_thread_yield_requested(tid)
    emit("interrupt_state", [a1, a2, a3, a4, a5])

    # --- WaitTrace ---
    class _FakeLogger:
        def __init__(self, sink):
            self.sink = sink

        def debug(self, msg, *args, **kwargs):
            self.sink.append(msg % args if args else msg)

        def info(self, msg, *args, **kwargs):
            self.sink.append(msg % args if args else msg)

    logs = []
    wt = base_wait._WaitTrace(None, 120, enabled=True, logger=_FakeLogger(logs))
    wt.enter()
    wt.iterations = 3
    wt.natural_exit(0)
    emit("wait_trace", [wt.iterations, len(logs) > 0])
    logs2 = []
    wt2 = base_wait._WaitTrace(None, 120, enabled=False, logger=_FakeLogger(logs2))
    wt2.enter()
    wt2.iterations = 5
    emit("wait_trace_disabled", [wt2.iterations, len(logs2)])

    # --- FileSync helpers ---
    emit("filesync_consts", [file_sync._sync_back_max_bytes(),
                             re.sub(r"\d+", "N", file_sync._sync_back_temp_prefix()),
                             file_sync.quoted_rm_command(["/root/a b", "/root/c"]),
                             file_sync.quoted_mkdir_command(["/root/a b", "/root/c"]),
                             file_sync.unique_parent_dirs([("/h/a", "/root/.hermes/skills/a"),
                                                          ("/h/b", "/root/.hermes/skills/b"),
                                                          ("/h/c", "/root/.hermes/cred/c")])])
    emit("filesync_sha256", file_sync._sha256_file(__file__))
    emit("filesync_iter_sync", [[list(f) for f in file_sync.iter_sync_files("/root/.hermes")]])
    # tar extract: GNU longname ('L') aur pax ('x') paths — Python tarfile vs Kotlin reader.
    # Tars FIXED shared path par (Kotlin side wahi files extract karega).
    import tarfile
    tar_dir = "/tmp/oracle-ssh-test-tars"
    shutil.rmtree(tar_dir, ignore_errors=True)
    os.makedirs(tar_dir, exist_ok=True)
    long_name = "d/" + "n" * 120 + ".txt"
    gnu_tar = os.path.join(tar_dir, "gnu.tar")
    with tarfile.open(gnu_tar, "w", format=tarfile.GNU_FORMAT) as tf:
        for name, data in [("ok.txt", b"OK"), ("sub/dir.txt", b"SUB"), (long_name, b"LONG")]:
            info = tarfile.TarInfo(name)
            info.size = len(data)
            tf.addfile(info, io.BytesIO(data))
    pax_tar = os.path.join(tar_dir, "pax.tar")
    with tarfile.open(pax_tar, "w", format=tarfile.PAX_FORMAT) as tf:
        for name, data in [("ok.txt", b"OK"), (long_name, b"LONG")]:
            info = tarfile.TarInfo(name)
            info.size = len(data)
            tf.addfile(info, io.BytesIO(data))

    def _tree(root):
        out = []
        for dirpath, _dirs, files in os.walk(root):
            for f in sorted(files):
                p = os.path.join(dirpath, f)
                out.append([os.path.relpath(p, root), Path(p).read_bytes().decode()])
        return sorted(out)

    out_gnu = os.path.join(tar_dir, "gnu-out")
    os.makedirs(out_gnu)
    with tarfile.open(gnu_tar) as tf:
        tf.extractall(out_gnu, filter="data")
    out_pax = os.path.join(tar_dir, "pax-out")
    os.makedirs(out_pax)
    with tarfile.open(pax_tar) as tf:
        tf.extractall(out_pax, filter="data")
    emit("filesync_extract_tar", [_tree(out_gnu), _tree(out_pax)])
    # tar paths (Kotlin side inhe extractTarFile se nikaalega) — fixed shared path
    emit("filesync_extract_tar_paths", [gnu_tar, pax_tar])

    # --- FileSync manager: sync + sync_back (real temp files) ---
    tmp = tempfile.mkdtemp(prefix="oracle-sync-")
    host_a = os.path.join(tmp, "a.txt")
    host_b = os.path.join(tmp, "b.txt")
    Path(host_a).write_text("content A")
    Path(host_b).write_text("content B")
    up, dele, bulk_up = [], [], []
    mapping = [(host_a, "/root/.hermes/skills/a.txt"),
               (host_b, "/root/.hermes/credentials/b.json")]

    def _norm_stage(pairs):
        out = []
        for h, r in pairs:
            h2 = re.sub(r"hermes-sync-push-[^/]*", "hermes-sync-push-X", h)
            out.append([h2.replace(tmp, "TMP"), r])
        return out

    mgr = file_sync.FileSyncManager(
        get_files_fn=lambda: list(mapping),
        upload_fn=lambda h, r: up.append([h, r]),
        delete_fn=lambda ps: dele.append(list(ps)),
        bulk_upload_fn=lambda fs: bulk_up.append(_norm_stage(fs)),
        bulk_download_fn=None)
    plan = mgr._plan_sync(list(mapping))
    emit("filesync_plan", [[[f[0].replace(tmp, "TMP"), f[1]] for f in plan[0]],
                           {k: v[1] for k, v in plan[1].items()}, list(plan[2])])
    mgr.sync(force=True)
    emit("filesync_sync", [up, bulk_up])
    mgr.sync()  # rate-limited: dobara nahi
    emit("filesync_sync_ratelimited", [len(bulk_up), len(up)])
    # ek file badlo, ek hatao -> dobara sync
    Path(host_a).write_text("content A2")
    os.utime(host_a, (1000000000, 1000000000))
    mapping2 = [(host_a, "/root/.hermes/skills/a.txt")]
    mgr._get_files_fn = lambda: list(mapping2)
    mgr.sync(force=True)
    emit("filesync_sync2", [_norm_stage(bulk_up[-1]) if bulk_up else [], dele])

    # sync_back: tar me unchanged + changed + nayi file
    import tarfile
    tar_entries = [("root/.hermes/skills/a.txt", b"content A2"),
                   ("root/.hermes/credentials/b.json", b"CHANGED B"),
                   ("root/.hermes/skills/new.md", b"new file")]

    def fake_bulk_download(dest):
        with tarfile.open(dest, "w") as tf:
            for name, data in tar_entries:
                info = tarfile.TarInfo(name)
                info.size = len(data)
                tf.addfile(info, io.BytesIO(data))

    mgr._bulk_download_fn = fake_bulk_download
    mgr.sync_back(hermes_home=Path(tmp))
    emit("filesync_sync_back", [
        Path(host_a).read_text(), Path(host_b).read_text(),
        Path(os.path.join(tmp, "new.md")).read_text()
        if os.path.exists(os.path.join(tmp, "new.md")) else None,
    ])

    # --- SSH methods (fakes dobara install karo — make_env construction ke baad restore hote hain) ---
    ssh.run_capture = fake_run_capture
    ssh._popen_bash = fake_popen_bash
    ssh._ensure_ssh_available = lambda: None
    ssh._load_hermes_env_vars = lambda: {}
    emit("ssh_control_socket_for", [basename(env._control_socket_for(())),
                                    basename(env._control_socket_for(("B", "A"))),
                                    basename(env._control_socket_for(("A", "B")))])
    # sibling socket files
    sib = env.control_dir / (basename(env.control_socket)[:8] + "deadbeef.sock")
    sib.touch()
    emit("ssh_control_sockets", [basename(p) for p in env._control_sockets()])
    sib.unlink()
    emit("ssh_target_flags", [env._target_flags("-p"), env._target_flags("-P")])
    emit("ssh_build_command", [env._build_ssh_command(),
                               env._build_ssh_command(send_env=["B", "A"]),
                               env._build_ssh_command(extra_args=["-v"], send_env=["X"])])
    # run_ssh_checked ok + fail
    RUN_CAPTURE_RECORD.clear()
    env._run_ssh_checked("true", 10, "ok", "subj")
    emit("ssh_run_ssh_checked_ok", [RUN_CAPTURE_RECORD])
    orig_rc = ssh.run_capture

    def fail_rc(cmd, timeout=None, **kw):
        RUN_CAPTURE_RECORD.append([list(cmd), timeout])
        return subprocess.CompletedProcess(cmd, 1, "", "Permission denied (publickey)")
    ssh.run_capture = fail_rc
    try:
        env._run_ssh_checked("false", 10, "remote rm failed", "Remote file cleanup on example.com")
        emit("ssh_run_ssh_checked_fail", ["NO ERROR"])
    except Exception as e:
        emit("ssh_run_ssh_checked_fail", [str(e), getattr(e, "retry_hint", None)])
    finally:
        ssh.run_capture = orig_rc
    # establish fail / timeout (constructor)
    orig_ensure2 = ssh._ensure_ssh_available
    ssh.run_capture = fail_rc
    ssh._ensure_ssh_available = lambda: None
    try:
        ssh.SSHEnvironment("example.com", "u", port=2222, probe_only=True)
        emit("ssh_establish_fail", ["NO ERROR"])
    except Exception as e:
        emit("ssh_establish_fail", [str(e), getattr(e, "retry_hint", None)])
    finally:
        ssh.run_capture = orig_rc
        ssh._ensure_ssh_available = orig_ensure2

    def timeout_rc(cmd, timeout=None, **kw):
        raise subprocess.TimeoutExpired(cmd, timeout)
    ssh.run_capture = timeout_rc
    ssh._ensure_ssh_available = lambda: None
    try:
        ssh.SSHEnvironment("example.com", "u", port=2222, probe_only=True)
        emit("ssh_establish_timeout", ["NO ERROR"])
    except Exception as e:
        emit("ssh_establish_timeout", [str(e), getattr(e, "retry_hint", None)])
    finally:
        ssh.run_capture = orig_rc
        ssh._ensure_ssh_available = orig_ensure2
    # detect home fallbacks
    ssh.run_capture = fail_rc
    try:
        emit("ssh_detect_home_fail", [env._detect_remote_home()])
    finally:
        ssh.run_capture = orig_rc
    # ensure dirs / scp / delete
    RUN_CAPTURE_RECORD.clear()
    env._ensure_remote_dirs()
    emit("ssh_ensure_dirs", [RUN_CAPTURE_RECORD])
    RUN_CAPTURE_RECORD.clear()
    env._scp_upload("/tmp/a.txt", "/home/u/.hermes/skills/a.txt")
    emit("ssh_scp_upload", [RUN_CAPTURE_RECORD])
    RUN_CAPTURE_RECORD.clear()
    env._ssh_delete(["/home/u/.hermes/skills/old.txt"])
    emit("ssh_delete", [RUN_CAPTURE_RECORD])
    # bulk upload (fake Popen)
    popen_rec = []
    tar_out = b"FAKE-TAR-STREAM-0123456789"

    class _FakePopen2(FakePopen):
        def __init__(self, argv, **kw):
            popen_rec.append(list(argv))
            if argv and argv[0] == "tar":
                super().__init__(stdout_text="", rc=0)
                r, w = os.pipe()
                os.write(w, tar_out)
                os.close(w)
                self.stdout = os.fdopen(r, "rb")
            else:
                super().__init__(stdout_text="", rc=0)
                self._ssh_stdin = kw.get("stdin")

    orig_popen_sub = ssh.subprocess.Popen
    ssh.subprocess.Popen = lambda *a, **kw: _FakePopen2(a[0] if a else kw.get("args"), **kw)
    try:
        RUN_CAPTURE_RECORD.clear()
        env._ssh_bulk_upload([(host_a, "/home/u/.hermes/skills/a.txt"),
                              (host_b, "/home/u/.hermes/credentials/b.json")])
        bulk_rec = []
        for r in popen_rec:
            norm_argv = [re.sub(r"hermes-ssh-bulk-[^/\s]*", "hermes-ssh-bulk-X", str(x)) for x in r]
            bulk_rec.append(norm_argv)
        emit("ssh_bulk_upload", [RUN_CAPTURE_RECORD, bulk_rec])
    finally:
        ssh.subprocess.Popen = orig_popen_sub
    try:
        env._ssh_bulk_upload([(host_a, "/etc/passwd")])
        emit("ssh_bulk_upload_escape", ["NO ERROR"])
    except Exception as e:
        emit("ssh_bulk_upload_escape", [str(e)])
    # bulk download (fake subprocess.run)
    dl_state = {"rc": 0, "stderr": b""}

    def fake_run(cmd, **kw):
        f = kw.get("stdout")
        if f is not None and hasattr(f, "write"):
            f.write(b"FAKE-TAR-BYTES")
        return subprocess.CompletedProcess(cmd, dl_state["rc"], b"", dl_state["stderr"])

    orig_run = ssh.subprocess.run
    ssh.subprocess.run = fake_run
    try:
        dest = Path(tmp) / "dl.tar"
        dl_state.update(rc=0, stderr=b"")
        env._ssh_bulk_download(dest)
        emit("ssh_bulk_download_ok", [dest.read_bytes().decode()])
        dl_state.update(rc=2, stderr=b"tar: x.sock: socket ignored\n")
        env._ssh_bulk_download(dest)
        emit("ssh_bulk_download_tolerated", ["OK"])
        dl_state.update(rc=2, stderr=b"tar: something broke\n")
        try:
            env._ssh_bulk_download(dest)
            emit("ssh_bulk_download_rc2_bad", ["NO ERROR"])
        except Exception as e:
            emit("ssh_bulk_download_rc2_bad", [str(e), getattr(e, "retry_hint", None)])
        dl_state.update(rc=1, stderr=b"boom\n")
        try:
            env._ssh_bulk_download(dest)
            emit("ssh_bulk_download_rc1", ["NO ERROR"])
        except Exception as e:
            emit("ssh_bulk_download_rc1", [str(e), getattr(e, "retry_hint", None)])
    finally:
        ssh.subprocess.run = orig_run
    # run_bash: passthrough + argv
    _PASSTHROUGH["names"] = {"FOO"}
    os.environ["FOO"] = "bar-val"
    orig_popen_bash = ssh._popen_bash
    ssh._popen_bash = fake_popen_bash
    try:
        POPEN_RECORD.clear()
        proc = env._run_bash("echo hi")
        emit("ssh_run_bash", [norm(POPEN_RECORD, ctrl)])
        # execute(): full flow
        POPEN_RECORD.clear()
        result = env.execute("echo hello")
        emit("ssh_execute", [result, norm(POPEN_RECORD, ctrl)])
        # fetch_file
        dest2 = Path(tmp) / "fetched.txt"
        data = env.fetch_file("/home/u/.hermes/skills/a.txt", dest2, max_bytes=1000)
        emit("ssh_fetch_file", [dest2.read_bytes().decode(), data])
    finally:
        ssh._popen_bash = orig_popen_bash
        del os.environ["FOO"]
        _PASSTHROUGH["names"] = set()
    # cleanup: socket file banao, -O exit record karo
    env.control_socket.touch()
    RUN_CAPTURE_RECORD.clear()
    ssh.run_capture = fake_run_capture
    try:
        env.cleanup()
        emit("ssh_cleanup", [RUN_CAPTURE_RECORD, env.control_socket.exists()])
    finally:
        ssh.run_capture = orig_rc

    # --- streams ---
    emit("streams_tcp_relay", streams._TCP_RELAY)
    emit("streams_exec_prefix", [streams.exec_prefix(env), streams.supports_streams(env)])
    emit("streams_remote_argv", [
        streams.remote_argv(["ssh", "-o", "x"], ["echo", "a b"], env={"FOO": "v v"}, shell_joined=False),
        streams.remote_argv(["ssh", "-o", "x"], ["echo", "a b"], env={"FOO": "v v"}, shell_joined=True),
        streams.remote_argv(["ssh"], ["ls"], env=None),
    ])
    emit("streams_shell_joined", [streams.shell_joined(env)])
    emit("streams_remote_command", [streams.remote_command(env, ["echo", "hi"], child_env={"A": "1"})])
    # open_stream / run_in (fake subprocess)
    stream_rec = []
    orig_sp_popen = streams.subprocess.Popen
    streams.subprocess.Popen = lambda *a, **kw: (stream_rec.append(list(a[0])),
                                                 FakePopen("stream-out", rc=0))[1]
    try:
        streams.open_stream(env, ["python3", "-c", "x"])
        emit("streams_open_stream", [stream_rec])
    finally:
        streams.subprocess.Popen = orig_sp_popen
    orig_sp_run = streams.subprocess.run
    run_in_rec = []
    streams.subprocess.run = lambda *a, **kw: (run_in_rec.append(list(a[0])),
                                               subprocess.CompletedProcess(a[0], 0, b"stream-out", b""))[1]
    try:
        r = streams.run_in(env, ["echo", "hi"])
        emit("streams_run_in", run_in_rec)
    finally:
        streams.subprocess.run = orig_sp_run
    # port forward: registry dedup (port number random — sirf >0 aur identity compare karo)
    pf1 = streams.forward_port(env, 9999)
    pf2 = streams.forward_port(env, 9999)
    pf3 = streams.forward_port(env, 8888)
    emit("streams_forward_port", [[pf1 > 0, pf1 == pf2, pf1 != pf3]])


if __name__ == "__main__":
    main()
    main2()

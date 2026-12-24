"""Runs a selection of redis-py's own tests against Strata (scripts/clients.sh --upstream; ADR-010, section 8).

Their fixture empties the database with FLUSHDB after each test. Strata has no FLUSHDB, so every test gets a
fresh server and the fixture's call does nothing; no selected test calls it itself. upstream.tsv lists each
selected test as "pass" or "differs". The run fails if a test does something else than its line says, or if a
listed test is not there or is skipped.

With STRATA_RECORD=FILE the same tests run against the real Redis at STRATA_RECORD_URL instead, and FILE gets the
tests that pass there and send only commands Strata has: the selection (scripts/clients.sh --upstream-select).
"""

import json
import os
import re
import shutil
import subprocess
import sys
import tempfile
import threading

import pytest
import redis
from redis.connection import Connection

RECORD = os.environ.get("STRATA_RECORD")
COMMANDS = set(os.environ["STRATA_COMMANDS"].split())
REDIS_VERSION = "8.12.2"  # the Redis the selection was made against; the tests' version marks are read against it
assert redis.__file__.startswith(sys.prefix), f"not the installed redis-py: {redis.__file__}"

_expected = {}
_reasons = {}
_outcomes = {}
_messages = {}
_sent = []
_selected = []
_server = None


def pytest_configure(config):
    if RECORD:
        config.option.redis_url = os.environ["STRATA_RECORD_URL"]
        send = Connection.send_packed_command

        def recording(self, command, check_health=True):
            parts = [command] if isinstance(command, (bytes, str)) else command
            _sent.append(b"".join(p if isinstance(p, bytes) else p.encode() for p in parts))
            return send(self, command, check_health)

        Connection.send_packed_command = recording
        return
    with open(os.environ["STRATA_UPSTREAM_LIST"], encoding="utf-8") as lines:
        for line in lines:
            if line.strip() and not line.startswith("#"):
                name, expected, *reason = line.rstrip("\n").split("\t")
                if expected not in ("pass", "differs") or (expected == "differs") != bool(reason) or name in _expected:
                    raise pytest.UsageError(f"upstream.tsv: bad line: {line!r}")
                _expected[name] = expected
                _reasons[name] = reason[0] if reason else ""
    config.option.redis_url = "redis://127.0.0.1:1/0"  # nothing listens there: conftest.py then assumes its defaults
    redis.Redis.flushdb = lambda self, **options: True


@pytest.hookimpl(trylast=True)
def pytest_sessionstart(session):
    if not RECORD:
        session.config.REDIS_INFO["version"] = REDIS_VERSION


def pytest_collection_modifyitems(items):
    if RECORD:
        return
    found = {i.nodeid for i in items}
    missing = [n for n in _expected if n not in found]
    if missing:
        raise pytest.UsageError(f"listed in upstream.tsv but not in redis-py's tests: {missing}")
    items[:] = [i for i in items if i.nodeid in _expected]


@pytest.hookimpl(tryfirst=True)
def pytest_runtest_setup(item):
    global _server
    if RECORD:
        return
    global _data
    _data = tempfile.mkdtemp(prefix="strata-upstream.")  # the log of this test's server
    _server = subprocess.Popen(
        [os.environ["STRATA_SERVER"], "--port", "0", "--server", os.environ["STRATA_LAYER"],
         "--dir", _data],
        stdin=subprocess.DEVNULL, stdout=subprocess.PIPE, stderr=subprocess.STDOUT, text=True)
    timer = threading.Timer(20, _server.kill)
    timer.start()
    output = []
    for line in _server.stdout:
        output.append(line)
        port = re.search(r"Strata listening on \S*:(\d+) ", line)
        if port:
            break
    else:
        pytest.exit("Strata did not start:\n" + "".join(output), returncode=3)
    timer.cancel()
    threading.Thread(target=_server.stdout.read, daemon=True).start()  # so the server never waits for a reader
    item.config.option.redis_url = f"redis://127.0.0.1:{port.group(1)}/0"


@pytest.hookimpl(trylast=True)
def pytest_runtest_teardown(item):
    global _server
    if _server is not None:
        _server.terminate()
        _server.wait(20)
        _server = None
        shutil.rmtree(_data)


@pytest.hookimpl(hookwrapper=True)
def pytest_runtest_call(item):
    _sent.clear()
    result = yield
    if RECORD:
        names = set()
        for raw in _sent:
            names |= _command_names(raw)
        names -= {"HELLO", "CLIENT SETINFO"}  # sent by every new connection
        if names and names <= COMMANDS and result.excinfo is None:
            _selected.append(item.nodeid)


def _command_names(raw):
    """The names in a run of RESP requests, in capitals; CLIENT with its subcommand."""
    names, at = set(), 0

    def number():
        nonlocal at
        end = raw.index(b"\r\n", at)
        value = int(raw[at + 1 : end])
        at = end + 2
        return value

    while at < len(raw):
        words = []
        for _ in range(number()):
            size = number()
            words.append(raw[at : at + size].decode("latin1").upper())
            at += size + 2
        names.add(" ".join(words[:2]) if words[0] == "CLIENT" else words[0])
    return names


def pytest_runtest_logreport(report):
    seen = _outcomes.get(report.nodeid, "pass")
    if report.skipped or hasattr(report, "wasxfail"):
        _outcomes[report.nodeid] = "skipped"
    elif report.failed:
        _outcomes[report.nodeid] = "differs" if report.when == "call" else f"error in {report.when}"
        crash = getattr(report.longrepr, "reprcrash", None)
        _messages[report.nodeid] = (crash.message if crash else str(report.longrepr)).splitlines()[0]
    else:
        _outcomes[report.nodeid] = seen


@pytest.hookimpl(trylast=True)
def pytest_sessionfinish(session, exitstatus):
    if RECORD:
        with open(RECORD, "w", encoding="utf-8") as out:
            json.dump({"ran": len(_outcomes), "selected": _selected}, out)
        return
    if exitstatus not in (0, 1):
        return  # interrupted, a usage error, or the server did not start
    wrong = [f"{n}: listed as {e}, but {_outcomes.get(n, 'not run')}" for n, e in _expected.items() if _outcomes.get(n) != e]
    counts = {e: sum(1 for x in _expected.values() if x == e) for e in ("pass", "differs")}
    print()
    for name, reason in _reasons.items():
        if reason:
            print(f"differs  {name.split('::')[-1]}: {reason}")
    for line in wrong:
        print(f"WRONG    {line} {_messages.get(line.split(': ')[0], '')}")
    print(f"upstream: {len(_expected)} tests: {counts['pass']} listed as pass, {counts['differs']} as differs, {len(wrong)} wrong")
    session.exitstatus = 1 if wrong or not _expected else 0

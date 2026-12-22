"""redis-py against a running Strata server (ADR-010, section 8). scripts/clients.sh starts the server.

One server serves the whole run and Strata has no FLUSHALL, so every test uses keys of its own.
"""

import itertools
import os

import pytest
import redis

HOST = "127.0.0.1"
PORT = int(os.environ["STRATA_PORT"])  # no default: a run must never reach some other server
_numbers = itertools.count()


def connect(**options):
    options.setdefault("decode_responses", True)
    return redis.Redis(host=HOST, port=PORT, socket_timeout=10, **options)


@pytest.fixture(params=["default", "protocol=2"])
def r(request):
    """A client as most programs make it (it asks for RESP3, is refused and goes on in RESP2), and a RESP2 one."""
    with connect(**({} if request.param == "default" else {"protocol": 2})) as client:
        yield client


@pytest.fixture
def raw():
    """A client that returns bytes."""
    with connect(decode_responses=False) as client:
        yield client


@pytest.fixture
def key():
    """Makes key names no other test uses."""
    prefix = f"py{next(_numbers)}:"
    return lambda name="k": prefix + name


def pytest_sessionfinish(session, exitstatus):
    """A skipped or expected-to-fail test fails the run; pytest itself fails it when no test ran."""
    stats = session.config.pluginmanager.get_plugin("terminalreporter").stats
    not_run = [k for k in ("skipped", "xfailed", "xpassed", "deselected") if stats.get(k)]
    if not_run and exitstatus == 0:
        print(f"\nFAIL: this suite accepts no {', '.join(not_run)} tests")
        session.exitstatus = 1

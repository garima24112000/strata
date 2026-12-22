import logging

import pytest
import redis
from conftest import connect

NOTHING_CHANGED = "a refused command leaves the connection usable"


def test_ping(r):
    assert r.ping() is True
    with r.client() as one:  # redis-py turns every PING reply into a bool, so read this one from the connection
        one.connection.send_command("PING", "hello")
        assert one.connection.read_response() in ("hello", b"hello")


def test_echo(r, raw):
    assert r.echo("hello world") == "hello world"
    assert raw.echo(bytes(range(256))) == bytes(range(256))


def test_quit(r):
    with r.client() as one:
        assert one.execute_command("QUIT") in (True, "OK")
        with pytest.raises(redis.ConnectionError):
            one.connection.send_command("PING")
            one.connection.read_response()


def test_a_default_client_falls_back_to_resp2(caplog):
    with caplog.at_level(logging.WARNING), connect() as client:
        assert client.ping() is True


def test_resp3_asked_for_explicitly_is_refused():
    with connect(protocol=3) as client, pytest.raises(redis.RedisError):
        client.ping()


def test_an_unsupported_command_is_an_unknown_command(r, key):
    with pytest.raises(redis.ResponseError, match="unknown command 'SADD', with args beginning with: "):
        r.sadd(key(), "a")
    assert r.ping() is True, NOTHING_CHANGED


def test_a_pipeline_returns_every_reply_in_order(r, key):
    with r.pipeline(transaction=False) as p:
        for i in range(500):
            p.set(key(str(i)), i)
            p.get(key(str(i)))
        assert p.execute() == [x for i in range(500) for x in (True, str(i))]


def test_an_error_inside_a_pipeline_is_one_reply(r, key):
    with r.pipeline(transaction=False) as p:
        p.set(key(), "text").incr(key()).get(key())
        ok, error, value = p.execute(raise_on_error=False)
    assert ok is True and isinstance(error, redis.ResponseError) and value == "text"


def test_a_transaction_is_refused(r, key):
    """redis-py's pipelines use MULTI unless told not to; Strata has none, and nothing of it is executed as one."""
    with r.pipeline() as p, pytest.raises(redis.ResponseError):
        p.set(key(), "v").execute()

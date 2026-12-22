import time

import pytest
import redis


def test_set_with_a_time(r, key):
    assert r.set(key("s"), "v", ex=100) is True
    assert 99 <= r.ttl(key("s")) <= 100
    assert r.set(key("ms"), "v", px=100_000) is True
    assert 90_000 < r.pttl(key("ms")) <= 100_000
    assert r.set(key("s"), "w") is True
    assert r.ttl(key("s")) == -1


def test_expire_and_ttl(r, key):
    assert r.expire(key(), 100) is False
    assert r.ttl(key()) == -2
    r.set(key(), "v")
    assert r.ttl(key()) == -1
    assert r.expire(key(), 100) is True
    assert 99 <= r.ttl(key()) <= 100


def test_pexpire_and_pttl(r, key):
    assert r.pexpire(key(), 100_000) is False
    assert r.pttl(key()) == -2
    r.rpush(key(), "v")
    assert r.pttl(key()) == -1
    assert r.pexpire(key(), 100_000) is True
    assert 90_000 < r.pttl(key()) <= 100_000


def test_persist(r, key):
    assert r.persist(key()) is False
    r.set(key(), "v", ex=100)
    assert r.persist(key()) is True
    assert r.persist(key()) is False
    assert r.ttl(key()) == -1


def test_an_expired_key_is_gone(r, key):
    r.set(key("s"), "v", px=1)
    r.hset(key("h"), "f", "v")
    r.pexpire(key("h"), 1)
    time.sleep(0.05)
    assert r.get(key("s")) is None
    assert r.hgetall(key("h")) == {}
    assert r.exists(key("s"), key("h")) == 0


def test_a_time_in_the_past_deletes_the_key(r, key):
    r.set(key(), "v")
    assert r.expire(key(), -1) is True
    assert r.exists(key()) == 0


def test_expire_options_are_refused(r, key):
    r.set(key(), "v")
    with pytest.raises(redis.ResponseError, match="EXPIRE option NX is not supported"):
        r.expire(key(), 100, nx=True)
    assert r.ttl(key()) == -1

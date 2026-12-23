import pytest
import redis


def test_lpush_and_rpush(r, key):
    assert r.rpush(key(), "a", "b") == 2
    assert r.lpush(key(), "y", "x") == 4
    assert r.lrange(key(), 0, -1) == ["x", "y", "a", "b"]


def test_lrange(r, key):
    assert r.lrange(key(), 0, -1) == []
    r.rpush(key(), *"abcde")
    assert r.lrange(key(), 1, 3) == ["b", "c", "d"]
    assert r.lrange(key(), -2, 100) == ["d", "e"]
    assert r.lrange(key(), 3, 1) == []


def test_llen(r, key):
    assert r.llen(key()) == 0
    r.rpush(key(), *range(1000))
    assert r.llen(key()) == 1000


def test_lpop(r, key):
    assert r.lpop(key()) is None
    assert r.lpop(key(), 2) is None
    r.rpush(key(), *"abcd")
    assert r.lpop(key()) == "a"
    assert r.lpop(key(), 0) == []
    assert r.lpop(key(), 10) == ["b", "c", "d"]
    assert r.exists(key()) == 0


def test_rpop(r, key):
    assert r.rpop(key()) is None
    assert r.rpop(key(), 2) is None
    r.rpush(key(), *"abcd")
    assert r.rpop(key()) == "d"
    assert r.rpop(key(), 2) == ["c", "b"]
    assert r.lrange(key(), 0, -1) == ["a"]
    with pytest.raises(redis.ResponseError, match="value is out of range, must be positive"):
        r.rpop(key(), -1)


def test_binary_elements(raw, key):
    elements = [bytes([i]) for i in range(256)] + [b"", b"\r\n", b"x" * (1 << 20)]
    raw.rpush(key(), *elements)
    assert raw.lrange(key(), 0, -1) == elements


def test_wrong_type(r, key):
    r.set(key("s"), "v")
    r.rpush(key("l"), "a")
    for call in (lambda: r.lpush(key("s"), "a"), lambda: r.lrange(key("s"), 0, -1), lambda: r.get(key("l")), lambda: r.hget(key("l"), "f")):
        with pytest.raises(redis.ResponseError, match="WRONGTYPE Operation against a key holding the wrong kind of value"):
            call()
    assert r.get(key("s")) == "v" and r.lrange(key("l"), 0, -1) == ["a"]

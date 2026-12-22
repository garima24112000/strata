def test_hset_and_hget(r, key):
    assert r.hget(key(), "a") is None
    assert r.hset(key(), "a", 1) == 1
    assert r.hset(key(), mapping={"a": 2, "b": 3}) == 1
    assert r.hget(key(), "a") == "2"
    assert r.hget(key(), "none") is None


def test_hdel(r, key):
    r.hset(key(), mapping={"a": 1, "b": 2, "c": 3})
    assert r.hdel(key(), "a", "a", "none") == 1
    assert r.hdel(key(), "b", "c") == 2
    assert r.exists(key()) == 0


def test_hlen(r, key):
    assert r.hlen(key()) == 0
    r.hset(key(), mapping={"a": 1, "b": 2})
    assert r.hlen(key()) == 2


def test_hgetall(r, raw, key):
    assert r.hgetall(key()) == {}
    fields = {f"f{i}": f"v{i}" for i in range(1000)}
    r.hset(key(), mapping=fields)
    assert r.hgetall(key()) == fields
    binary = {bytes([i]): bytes([255 - i]) for i in range(256)}
    raw.hset(key("binary"), mapping=binary)
    assert raw.hgetall(key("binary")) == binary

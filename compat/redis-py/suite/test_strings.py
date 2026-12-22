import pytest
import redis


def test_set_and_get(r, key):
    assert r.get(key()) is None
    assert r.set(key(), "v") is True
    assert r.get(key()) == "v"
    assert r.set(key(), "") is True
    assert r.get(key()) == ""


def test_binary_and_large_values(raw, key):
    everything = bytes(range(256))
    for value in (everything, b"\r\n$-1\r\n", b"x" * (1 << 20)):
        assert raw.set(key().encode() + everything, value) is True
        assert raw.get(key().encode() + everything) == value


def test_set_nx_and_xx(r, key):
    assert r.set(key(), "a", xx=True) is None
    assert r.set(key(), "a", nx=True) is True
    assert r.set(key(), "b", nx=True) is None
    assert r.set(key(), "c", xx=True) is True
    assert r.get(key()) == "c"


@pytest.mark.parametrize("option", [{"get": True}, {"keepttl": True}, {"exat": 4_000_000_000}, {"pxat": 4_000_000_000_000}])
def test_set_options_strata_refuses(r, key, option):
    with pytest.raises(redis.ResponseError, match="SET option (GET|KEEPTTL|EXAT|PXAT) is not supported"):
        r.set(key(), "v", **option)
    assert r.get(key()) is None


def test_del(r, key):
    r.mset({key("a"): 1, key("b"): 2})
    assert r.delete(key("a"), key("b"), key("b"), key("none")) == 2
    assert r.delete(key("a")) == 0


def test_exists(r, key):
    r.set(key("a"), 1)
    assert r.exists(key("a"), key("a"), key("none")) == 2
    assert key("a") in r and key("none") not in r


def test_mset_and_mget(r, key):
    assert r.mset({key("a"): "1", key("b"): "2"}) is True
    r.rpush(key("list"), "x")
    assert r.mget(key("a"), key("none"), key("b"), key("a"), key("list")) == ["1", None, "2", "1", None]


def test_incr_and_decr(r, key):
    # redis-py sends INCRBY for incr() and DECRBY, which Strata does not have, for decr().
    assert r.incr(key()) == 1
    assert r.incrby(key(), 41) == 42
    assert r.execute_command("INCR", key()) == 43
    assert r.execute_command("DECR", key()) == 42
    with pytest.raises(redis.ResponseError, match="unknown command 'DECRBY'"):
        r.decr(key())
    assert r.get(key()) == "42"


def test_counter_errors(r, key):
    r.set(key("text"), "abc")
    with pytest.raises(redis.ResponseError, match="value is not an integer or out of range"):
        r.incr(key("text"))
    r.set(key("max"), 2**63 - 1)
    with pytest.raises(redis.ResponseError, match="increment or decrement would overflow"):
        r.incr(key("max"))
    assert r.get(key("max")) == str(2**63 - 1)

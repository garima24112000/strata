# Expired keys count until they are removed. No other test leaves one behind (test_expiry.py reads each, which
# removes it), so these counts do not depend on when the server's background removal runs.


def test_dbsize(r, key):
    before = r.dbsize()
    r.set(key("s"), 1)
    r.rpush(key("l"), 1, 2)
    r.hset(key("h"), "f", 1)
    assert r.dbsize() == before + 3
    r.delete(key("s"), key("l"), key("h"))
    assert r.dbsize() == before


def test_info(r, key):
    r.set(key(), 1, ex=100)
    info = r.info()
    assert info["server_name"] == "strata"
    assert info["persistence"] == "wal"  # the default level keeps every write in the log
    assert info["durability"] == "always"
    assert info["read_only"] == 0
    assert info["unsynced_bytes"] == 0
    assert info["durable_seq"] == info["commit_point"]
    assert "redis_version" not in info
    assert info["db0"]["keys"] == r.dbsize()
    assert info["db0"]["expires"] >= 1


def test_info_sections(r, key):
    r.set(key(), 1)
    assert set(r.info("keyspace")) == {"db0"}
    assert set(r.info("clients", "stats")) == {
        "connected_clients",
        "maxclients",
        "total_connections_received",
        "total_commands_processed",
        "expired_keys",
    }
    assert r.info("nosuchsection") == {}

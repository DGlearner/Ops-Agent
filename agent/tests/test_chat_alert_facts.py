"""Replay the known fact-query failures using the fixed lab capture and the normal chat entry point."""

import json
from datetime import datetime, timedelta
from pathlib import Path
from uuid import uuid4

import pytest

from chat_support import ScriptedStreamingModel, answer, collect, of
from ops_agent.chat import agent as agent_module
from ops_agent.chat.agent import ChatAgent
from ops_agent.chat.facts import match
from ops_agent.chat.memory import ChatStore
from ops_agent.chat.prefetch_data import SnapshotCore

EVAL = Path(__file__).resolve().parents[1] / "eval" / "prefetch"


@pytest.mark.parametrize(("case_id", "expected"), [
    ("bounded-alerts", ("**3 次**", "No operations allowed after connection closed")),
    ("payment-time", ("16:12:35", "16:13:01")),
    ("status-services", ("inventory-service", "payment-service", "order-service", "11-16 23:09:26")),
])
async def test_exact_queries_replay_fixed_cases_without_a_model_call(monkeypatch, case_id, expected):
    cases = [json.loads(line) for line in (EVAL / "cases.jsonl").read_text(encoding="utf-8").splitlines()]
    case = next(c for c in cases if c["id"] == case_id)
    fixed = datetime.fromisoformat(case["now"])

    class FixedClock(datetime):
        @classmethod
        def now(cls, tz=None):
            return fixed.astimezone(tz)

    monkeypatch.setattr(agent_module, "datetime", FixedClock)
    corpus = json.loads((EVAL / "corpus.json").read_text(encoding="utf-8"))
    if case_id == "status-services":
        key, rows = next(iter(corpus["alerts"].items()))
        sample = rows[0]
        rows.extend({**sample, "alert_id": str(uuid4()), "service": "high-volume-service",
                     "created_at": (fixed - timedelta(seconds=i + 1)).isoformat()} for i in range(55))
        assert len(corpus["alerts"][key]) > 50
    core = SnapshotCore(corpus).api()
    store = ChatStore(":memory:")
    chat = ChatAgent(core, store, ScriptedStreamingModel())
    try:
        events = await collect(chat.ask(store.create_session()["session_id"], case["question"], "Asia/Hong_Kong"))
        done = of(events, "done")[0]
        assert done["status"] == "completed" and done["model_calls"] == 0
        assert done["route"] == "ops_query"
        assert all(value in answer(events) for value in expected)
        assert "**19 次**" not in answer(events)
        citations = of(events, "citations")[0]["items"]
        assert citations and all(c["verified"] for c in citations)
    finally:
        await chat.close()
        store.close()
        core.close()


def test_mixed_requests_keep_the_general_reasoning_route():
    assert match("列出最近24小时告警涉及的服务和时间范围，并判断它们是否同因") is None

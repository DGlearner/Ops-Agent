"""Answers for unambiguous, read-only alert queries."""

import re
from dataclasses import dataclass

from .router import UUID
from .tools import ChatTools

INCIDENT = rf"incident\s+(?P<incident>{UUID.pattern})\s*[：:]?\s*"
END = r"[。？?]?"
ALERT_TIMES = re.compile(INCIDENT + r"(?:的)?首条和最后一条告警分别是什么时间" + END)
ALERT_COUNT = re.compile(
    INCIDENT + r"(?:的)?(?P<service>[a-z][a-z0-9-]*|库存服务|订单服务|支付服务)\s*的\s*"
    r"(?P<rule>数据库不可用|[a-z][a-z0-9-]*)\s*告警计数是多少(?:[，,]\s*给出对应样本)?" + END
)
SERVICE_TIMES = re.compile(r"列出最近\s*(?P<hours>[0-9]{1,2})\s*小时告警涉及的服务和时间范围" + END)
SHOP_SERVICES = {"库存服务": "inventory-service", "订单服务": "order-service", "支付服务": "payment-service"}
ALERT_LIMIT = 50


@dataclass(frozen=True)
class FactQuery:
    kind: str
    incident_id: str | None = None
    service: str | None = None
    rule_id: str | None = None
    hours: int = 0


def match(question: str) -> FactQuery | None:
    question = question.strip().lower()
    if found := ALERT_TIMES.fullmatch(question):
        return FactQuery("alert_times", incident_id=found["incident"])
    if found := ALERT_COUNT.fullmatch(question):
        service = SHOP_SERVICES.get(found["service"], found["service"])
        rule = "shop-database-unavailable" if found["rule"] == "数据库不可用" else found["rule"]
        return FactQuery("alert_count", incident_id=found["incident"], service=service, rule_id=rule)
    if (found := SERVICE_TIMES.fullmatch(question)) and 1 <= int(found["hours"]) <= 24:
        return FactQuery("service_times", hours=int(found["hours"]))
    return None


async def answer(query: FactQuery, tools: ChatTools) -> tuple[str, list[dict]]:
    if query.kind == "service_times":
        ranges = await tools.alert_service_ranges(query.hours)
        if not ranges:
            return f"最近 {query.hours} 小时未查到标明相关服务的告警。", []
        lines = [f"最近 {query.hours} 小时（{tools.now.tzinfo}）涉及的服务及各自首末告警时间。"]
        for row in ranges:
            refs = " ".join(f"[{tools.refs.ref('alert', alert_id, '')}]" for alert_id in
                            dict.fromkeys((row["first_alert_id"], row["last_alert_id"])))
            lines.append(f"- {row['service']} · {tools.local(row['first_at'])} 至 {tools.local(row['last_at'])} {refs}")
        return "\n\n".join(lines), []

    incident = await tools.incident(query.incident_id)
    ref = tools.brief(incident)["ref"]
    alerts = await tools.incident_alert_facts(query.incident_id, service=query.service, rule_id=query.rule_id)
    if not alerts:
        return f"[{ref}] 未查到符合条件的告警记录。", [incident]
    if query.kind == "alert_times":
        first, last = alerts[0], alerts[-1]
        return (f"[{ref}] 首条告警 {first['at']} [{first['ref']}]，最后一条告警 "
                f"{last['at']} [{last['ref']}]（{tools.now.tzinfo}）。"), [incident]
    lines = [f"[{ref}] 中 {query.service} 的匹配告警（{query.rule_id}），按每条告警记录的计数列出。"]
    for alert in alerts[:ALERT_LIMIT]:
        lines.append(f"- {alert['at']}，**{alert['count']} 次** [{alert['ref']}]")
        for sample in alert.get("samples", []):
            snippet = " ".join(sample["message"].split()).replace("`", "｀")
            lines.append(f"  - 样本 `{snippet}` [{sample['ref']}]")
    if len(alerts) > ALERT_LIMIT:
        lines.append(f"共查到 {len(alerts)} 条匹配告警，以上展示最早 {ALERT_LIMIT} 条。")
    return "\n".join(lines), [incident]

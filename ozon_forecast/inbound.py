"""Reconcile non-item charges with actual inbound shipments, in integer kopecks."""
import asyncio
import json
from collections import Counter, defaultdict
from decimal import Decimal, ROUND_HALF_UP

from ozon_sales_bot.ozon import OzonApiError
from .client import FBO_TRANSIT_STATES
from .profitability import unbound_expenses

TRANSPORT = {"CrossDock", "CrossDockDeliveryToAcceptancePoint", "CargoCourierDeliveryReinvoice"}
HANDLING = {"SupplyInbound", "CrossDockPartnerHandling"}


def split_amount(cents, weights):
    """Largest remainder with a stable product-id tie breaker, including refunds."""
    total = sum(weights.values())
    if total <= 0 or min(weights.values()) <= 0:
        return {}
    shares = {key: divmod(abs(cents) * weight, total) for key, weight in weights.items()}
    result = {key: pair[0] for key, pair in shares.items()}
    extra = abs(cents) - sum(result.values())
    for key in sorted(shares, key=lambda k: (-shares[k][1], k))[:extra]:
        result[key] += 1
    return {key: value if cents >= 0 else -value for key, value in result.items()}


async def read_bundle(client, bundle):
    items, cursor, seen = [], "", set()
    while cursor not in seen:
        seen.add(cursor)
        data = await client._post("/v1/supply-order/bundle", {
            "bundle_ids": [bundle], "is_asc": True, "last_id": cursor,
            "limit": 100, "query": "", "sort_field": "SKU",
        })
        for item in data["items"]:
            volume = int(Decimal(str(item.get("volume_in_litres") or 0)) * 1_000_000)
            items.append((str(item["sku"]), int(item["quantity"]), volume))
        if data["has_next"] is False:
            return items
        cursor = data["last_id"]
    raise OzonApiError("Повторная страница состава поставки")


async def supplies(service, wanted, reload):
    if not wanted:
        return {}
    with service.store.connect() as db:
        db.execute("CREATE TABLE IF NOT EXISTS inbound_units (number TEXT PRIMARY KEY, items TEXT)")
        found = {n: json.loads(raw) for n, raw in db.execute("SELECT number,items FROM inbound_units")
                 if n in wanted and not reload}
    cursor, seen = "", set()
    try:
        while wanted - found.keys() and cursor not in seen:
            seen.add(cursor)
            page = await service.client._post("/v3/supply-order/list", {
                "filter": {"states": sorted(FBO_TRANSIT_STATES | {"COMPLETED"})},
                "last_id": cursor, "limit": 100, "sort_by": "ORDER_STATE_UPDATED_AT", "sort_dir": "DESC"})
            ids = [str(i) for i in page["order_ids"]]
            for offset in range(0, len(ids), 10):
                if not wanted - found.keys():
                    break
                if offset:
                    await asyncio.sleep(1.1)
                data = await service.client._post("/v3/supply-order/get", {"order_ids": ids[offset:offset+10]})
                for order in data["orders"]:
                    for supply in order["supplies"]:
                        number = str(supply["supply_id"])
                        if number not in wanted or number in found:
                            continue
                        await asyncio.sleep(1.1)
                        items = await read_bundle(service.client, supply["bundle_id"])
                        if items:
                            found[number] = items
                            if supply.get("state") == "COMPLETED":
                                with service.store.connect() as db:
                                    db.execute("INSERT OR REPLACE INTO inbound_units VALUES (?,?)",
                                               (number, json.dumps(items)))
            cursor = page.get("last_id")
            if not cursor or len(ids) < 100:
                break
    except (OzonApiError, KeyError, ValueError, TypeError, ArithmeticError):
        # Unresolved amounts stay in general expenses and remain visible.
        pass
    return found


async def allocate(service, rows, entries, types, names, orders, metadata, accruals, products, reload):
    kinds = {str(t["id"]): t.get("name") for t in types["accrual_types"]}
    sku_map = {str(s): p.product_id for p in products for s in p.skus}
    operations = {}
    for day, entry in entries:
        parts = unbound_expenses([entry], names)
        if not parts or not entry.get("accrual_id"):
            continue
        kind = kinds.get(str((entry.get("non_item_fee") or {}).get("type_id")))
        operations[str(entry["accrual_id"])] = dict(
            day=day, name=", ".join(parts), amount_cents=sum(parts.values()),
            number=str(entry.get("unit_number") or ""), kind=kind)
    wanted = {op["number"] for op in operations.values()
              if op["number"] and op["kind"] in TRANSPORT | HANDLING}
    service.progress = "Сверяем расходы и состав поставок…"
    bundles = await supplies(service, wanted, reload)
    volumes, counts = {}, {}
    for number, items in bundles.items():
        if any(s not in sku_map or q <= 0 for s, q, v in items):
            continue
        counts[number], volumes[number] = Counter(), Counter()
        for sku, qty, volume in items:
            counts[number][sku_map[sku]] += qty
            volumes[number][sku_map[sku]] += qty * volume
        if any(v <= 0 for _, _, v in items):
            volumes[number] = {}
    costs, units, other, sold = Counter(), Counter(), Counter(), Counter()
    for (number, sku), (_, redeemed, returned) in accruals.items():
        if metadata[number]["scheme"] == "FBO":
            sold[sku_map[sku]] += redeemed - returned
    used, manual = set(), []
    for aid, op in operations.items():
        n, kind, amount = op["number"], op["kind"], op["amount_cents"]
        if n in counts and kind in TRANSPORT | HANDLING:
            weights = counts[n] if kind in HANDLING or len(counts[n]) == 1 else volumes[n]
            if weights:
                costs.update(split_amount(amount, weights))
                if n not in used:
                    units.update(counts[n])
                    used.add(n)
                continue
        if kind == "PenaltyFeeShipmentTimeExceeded" and n in orders:
            ids = {sku_map.get(s) for s in orders[n]}
            if len(ids) == 1 and None not in ids:
                other[ids.pop()] += amount
                continue
        manual.append(dict(op, accrual_id=aid))
    for row in rows:
        pid = row["product_id"]
        qty = units[pid]
        def share(n):
            if not qty:
                return 0
            return int((Decimal(costs[pid]) * n / qty).quantize(Decimal(1), rounding=ROUND_HALF_UP))
        row.update(supply_cents=costs[pid], supply_units=qty, supply_unit_cents=share(1),
                   supply_sold_cents=share(sold[pid]), supply_sold_units=sold[pid],
                   other_cents=other[pid])
        for basis in row["minimum_price_bases"]:
            if basis["scheme"] == "FBO":
                basis.update(overhead_cents=costs[pid], overhead_units=qty or 1)
    return manual


def apply_assignments(store, result):
    if not result.get("manual_expenses"):
        return
    with store.connect() as db:
        assignments = dict(db.execute("SELECT accrual_id,product_id FROM expense_links"))
    rows = {r["product_id"]: r for r in result["rows"]}
    for item in result["manual_expenses"]:
        pid = assignments.get(item["accrual_id"])
        if pid in rows:
            item["product_id"] = pid
            rows[pid]["other_cents"] += item["amount_cents"]

"""Order cohorts and daily cash components, matching Marzha Ozon 1.0.9."""

import json
from datetime import UTC, datetime, timedelta
from decimal import ROUND_HALF_UP, Decimal
from zoneinfo import ZoneInfo

from ozon_sales_bot.ozon import OzonApiError

from .inbound import allocate, apply_assignments
from .profitability import parse_accruals, rubles, unbound_expenses

BASIS = "order_cash_v2"


def quantities(postings, *, include_processing_date=False):
    orders, metadata = {}, {}
    for scheme, items in postings:
        for p in items:
            number = p.get("posting_number")
            if not number or number in orders:
                raise OzonApiError("Ozon: повторное или пустое отправление")
            q = {}
            for product in p.get("products", []):
                sku, count = str(product.get("sku") or ""), product.get("quantity")
                if (
                    not sku.isdecimal()
                    or isinstance(count, bool)
                    or not isinstance(count, int)
                    or count <= 0
                ):
                    raise OzonApiError("Ozon: некорректный состав отправления")
                q[sku] = q.get(sku, 0) + count
            orders[number] = q
            metadata[number] = {
                "scheme": scheme,
                "status": p.get("status") or "",
                "created": p.get("created_at") or "",
                "processing": p.get("in_process_at") if include_processing_date and scheme == "FBS" else None,
            }
    return orders, metadata


def cash_day(entries, orders, *, by_posting=None):
    values, excluded = {}, 0

    def row(posting, sku):
        return values.setdefault(
            (posting, sku),
            {
                "revenue_cents": 0,
                "buyer_paid_cents": 0,
                "discount_points_cents": 0,
                "ozon_subsidy_cents": 0,
                "fees_cents": 0,
                "redeemed": 0,
                "returned": 0,
            },
        )

    for entry in entries:
        posting = entry.get("unit_number")
        selected = orders.get(posting)
        if selected is None:
            continue
        for product in (entry.get("posting") or {}).get("products", []):
            sku = str(product.get("sku") or "")
            if sku not in selected:
                excluded += 1
                continue
            q = product.get("quantity")
            if isinstance(q, bool) or not isinstance(q, int) or q <= 0:
                raise OzonApiError("Ozon: нет количества финансовой операции")
            v = row(posting, sku)
            if "commission" not in product or "delivery" not in product:
                raise OzonApiError("Ozon: неполные сведения о продаже или доставке")
            c = product["commission"]
            if c is not None:
                price = rubles(c.get("sale_price"))
                direction = (
                    rubles(c["seller_price"]) if c.get("seller_price") is not None else price
                )
                fee = rubles(c.get("commission"))
                sale = fee <= 0 and direction >= 0 and price >= 0
                for field, name in (
                    ("sale_price", "buyer_paid_cents"),
                    ("bonus", "discount_points_cents"),
                    ("coinvestment", "ozon_subsidy_cents"),
                ):
                    amount = rubles(c.get(field))
                    amount = (amount if sale else -abs(amount)) * q
                    v[name] += amount
                    v["revenue_cents"] += amount
                v["fees_cents"] -= fee
                v["redeemed" if sale else "returned"] += q
            delivery = product["delivery"]
            if delivery is not None:
                amount = rubles(delivery.get("total_accrued"))
                services = sum(rubles(s.get("accrued")) for s in delivery.get("services") or [])
                if amount != services:
                    raise OzonApiError("Ozon: детализация доставки не совпала с итогом")
                v["fees_cents"] -= amount
        for group in (entry.get("item_fees") or {}).get("fees", []):
            sku = str(group.get("sku") or "")
            if sku not in selected:
                excluded += len(group.get("fees", []))
                continue
            row(posting, sku)["fees_cents"] -= sum(rubles(f.get("accrued")) for f in group.get("fees", []))
    totals = {}
    for (posting, sku), value in values.items():
        target = totals.setdefault(sku, dict.fromkeys(value, 0))
        for field, amount in value.items():
            target[field] += amount
        if by_posting is not None:
            amounts = by_posting.setdefault((posting, sku), [0, 0, 0])
            amounts[0] += value["fees_cents"]
            amounts[1] += value["redeemed"]
            amounts[2] += value["returned"]
    return totals, excluded


def completed_fee_totals(orders, metadata, accruals):
    totals = {}
    for posting, quantities in orders.items():
        cancelled = metadata[posting]["status"].lower() in {"cancelled", "canceled"}
        for sku, quantity in quantities.items():
            fees, redeemed, returned = accruals.get((posting, sku), (0, 0, 0))
            units = quantity if cancelled else redeemed - returned
            if units > 0:
                target = totals.setdefault(sku, [0, 0])
                target[0] += fees
                target[1] += units
    return totals


def average_fee(fees, units):
    return int((Decimal(fees) / units).quantize(Decimal(1), rounding=ROUND_HALF_UP)) if units else None


def order_details(products, orders, metadata):
    """Keep the upstream creation timestamp, never substitute an accrual date."""
    by_sku = {str(s): p.product_id for p in products for s in p.skus}
    result = {p.product_id: [] for p in products}
    for number, quantities_by_sku in orders.items():
        meta = metadata[number]
        created, date_source = None, None
        for field in ("created", "processing"):
            value = meta.get(field)
            if not isinstance(value, str) or not value:
                continue
            try:
                parsed = datetime.fromisoformat(value.replace("Z", "+00:00"))
            except ValueError:
                continue
            if parsed.utcoffset() is not None:
                created, date_source = parsed.isoformat(), field
                break
        counts = {}
        for sku, quantity in quantities_by_sku.items():
            pid = by_sku[sku]
            counts[pid] = counts.get(pid, 0) + quantity
        for pid, quantity in counts.items():
            result[pid].append(dict(posting_number=number, created_at=created,
                scheme=meta['scheme'], status=meta['status'], quantity=quantity))
            if date_source == "processing":
                result[pid][-1]["date_source"] = "in_process_at"
    for rows in result.values():
        rows.sort(key=lambda r: (datetime.fromisoformat(r['created_at']).timestamp()
            if r['created_at'] else float('-inf'), r['posting_number']), reverse=True)
    return result


async def shipment_window(service, start, end, direction="ASC"):
    postings = []
    # Explicitly use the same v3/v4 cursor methods as Marzha; no demand/return filters.
    for scheme, endpoint in (
        ("FBO", "/v3/posting/fbo/list"),
        ("FBS", "/v4/posting/fbs/list"),
    ):
        cursor, seen, items = "", set(), []
        since = datetime.combine(
            start, datetime.min.time(), tzinfo=ZoneInfo(service.settings.timezone)
        )
        until = since.replace(year=end.year, month=end.month, day=end.day) + timedelta(
            days=1, milliseconds=-1
        )
        for _ in range(10000):
            payload = await service.client._post(
                endpoint,
                dict(
                    cursor=cursor,
                    sort_dir=direction,
                    limit=100,
                    filter={
                        "since": since.astimezone(UTC)
                        .isoformat(timespec="milliseconds")
                        .replace("+00:00", "Z"),
                        "to": until.astimezone(UTC)
                        .isoformat(timespec="milliseconds")
                        .replace("+00:00", "Z"),
                        "status": [],
                    },
                    translit=False,
                    **{
                        "with": {
                            "analytics_data": False,
                            "financial_data": False,
                            "legal_info": False,
                        }
                    },
                ),
            )
            page = payload.get("result", payload)
            if not isinstance(page.get("postings"), list) or not isinstance(
                page.get("has_next"), bool
            ):
                raise OzonApiError("Ozon: неполный список отправлений")
            items.extend(page["postings"])
            if not page["has_next"]:
                break
            nxt = page.get("cursor")
            if not nxt or nxt in seen or not page["postings"]:
                raise OzonApiError("Ozon: повторная страница отправлений")
            seen.add(nxt)
            cursor = nxt
        else:
            raise OzonApiError("Ozon: превышен предел страниц отправлений")
        postings.append((scheme, items))
    return postings


async def recent_order_accruals(service, lines, rows, posting_groups=None):
    numbers = [row["posting_number"] for row in rows]
    if not numbers:
        return []
    types = service.types
    if types is None:
        types = await service.finance_post("/v1/finance/accrual/types", {})
        service.types = types
    sale_types = [item["id"] for item in types["accrual_types"] if item.get("name") == "SaleCommission"]
    if len(sale_types) != 1:
        raise OzonApiError("Ozon: не найдена комиссия за продажу в справочнике")
    accruals = []
    for offset in range(0, len(numbers), 100):
        batch = numbers[offset:offset+100]
        payload = await service.finance_post("/v1/finance/accrual/postings", {"posting_numbers": batch})
        parsed, _ = parse_accruals(payload, {number: lines[number] for number in batch}, sale_types[0])
        accruals.extend(parsed)
        if posting_groups is not None:
            posting_groups.update((group["posting_number"], group) for group in payload["posting_accruals"])
    return accruals


async def recent_order_profit(service, product_id, lines, rows, *, accruals=None):
    if accruals is None:
        accruals = await recent_order_accruals(service, lines, rows)
    if not accruals:
        return None
    ordered = sum(row["quantity"] for row in rows)
    redeemed = sum(item.redeemed for item in accruals)
    returned = sum(item.returned for item in accruals)
    if not 0 <= returned <= redeemed <= ordered:
        raise OzonApiError("Ozon: начисления не согласованы с количеством в отправлениях")
    revenue = sum(item.revenue_cents for item in accruals)
    fees = sum(item.fees_cents for item in accruals)
    by_posting = {}
    for item in accruals:
        amounts = by_posting.setdefault((item.posting, item.sku), [0, 0, 0])
        amounts[0] += item.fees_cents
        amounts[1] += item.redeemed
        amounts[2] += item.returned
    metadata = {row["posting_number"]: row for row in rows}
    completed = completed_fee_totals({number: lines[number] for number in metadata}, metadata, by_posting)
    average = average_fee(sum(v[0] for v in completed.values()), sum(v[1] for v in completed.values()))
    cost = service.store.all().get(product_id)
    profit = revenue - fees - cost * (redeemed - returned) if cost is not None else None
    return dict(
        ordered=ordered, redeemed=redeemed, returned=returned, revenue_cents=revenue,
        fees_cents=fees, cost_cents=cost, profit_cents=profit,
        average_fee_cents=average, average_fee_basis="completed_units",
        margin_percent=str((Decimal(profit) * 100 / revenue).quantize(
            Decimal(".01"), rounding=ROUND_HALF_UP)) if profit is not None and revenue > 0 else None,
        orders_with_accruals=len({item.posting for item in accruals}),
    )


async def recent_price_bases(service, product, rows, accruals, groups):
    from .minimum_price import price_bases

    delivered = {row["posting_number"]: row["scheme"] for row in rows
                 if row["status"] == "delivered"}
    entries = [{
        "unit_number": item.posting,
        "posting": {
            "delivery_schema": delivered[item.posting].title(),
            "products": [{
                "sku": item.sku,
                "quantity": item.redeemed,
                "commission": {
                    "sale_amount": {"currency": "RUB", "amount": str(Decimal(item.revenue_cents) / 100)},
                    "sale_commission": {"currency": "RUB", "amount": "0"},
                },
            }],
        },
    } for item in accruals if item.redeemed and item.revenue_cents > 0 and item.posting in delivered]
    if not entries:
        return []
    page = await service.finance_post("/v5/product/info/prices", {
        "filter": {"product_id": [product.product_id], "visibility": "ALL"},
        "cursor": "", "limit": 1,
    })
    if not isinstance(page.get("items"), list):
        raise OzonApiError("Ozon: нет данных о текущих комиссиях")
    return price_bases([product], entries, [groups[n] for n in delivered if n in groups],
                       page["items"], service.types).get(product.product_id, [])


async def recent_product_orders(service, product_id, before, limit):
    today = datetime.now(ZoneInfo(service.settings.timezone)).date()
    earliest = service.settings.order_history_start
    if before > today:
        raise ValueError("Дата начала не может быть позже текущей даты")
    zone = ZoneInfo(service.settings.timezone)
    async with service.lock:
        product = next((p for p in await service.client.get_catalog()
                        if str(p.product_id) == product_id), None)
        if product is None:
            return None
        skus = {str(sku) for sku in product.skus}
        matches, lines = {}, {}
        end = before - timedelta(days=1)
        def newest(rows):
            return sorted(rows, key=lambda row: (
                datetime.fromisoformat(row["created_at"]), row["posting_number"]), reverse=True)

        async def read_window():
            nonlocal end
            start = max(earliest, end - timedelta(days=29))
            postings = await shipment_window(service, start, end, direction="DESC")
            orders, metadata = quantities(postings, include_processing_date=True)
            filtered = {number: {sku: q for sku, q in values.items() if sku in skus}
                        for number, values in orders.items()}
            details = order_details([product], filtered, metadata)[product.product_id]
            window = []
            for row in details:
                number = row["posting_number"]
                if row["created_at"] and number not in matches:
                    day = datetime.fromisoformat(row["created_at"]).astimezone(zone).date()
                    if start <= day <= end:
                        matches[number] = row
                        lines[number] = filtered[number]
                        window.append(row)
            end = start - timedelta(days=1)
            return newest(window)

        while end >= earliest and len(matches) < limit:
            await read_window()
        rows = newest(matches.values())[:limit]
        summary, finance_warning, used_earlier = None, None, False
        bases, price_warning, posting_groups = [], None, {}
        try:
            accruals = await recent_order_accruals(service, lines, rows, posting_groups)
            summary = await recent_order_profit(service, product_id, lines, rows, accruals=accruals)
            if rows and summary is None:
                earlier = newest(matches.values())[len(rows):]
                funded, funding = [], []
                while earlier or end >= earliest:
                    accruals = await recent_order_accruals(service, lines, earlier, posting_groups)
                    by_posting = {}
                    for entry in accruals:
                        by_posting.setdefault(entry.posting, []).append(entry)
                    for row in earlier:
                        entries = by_posting.get(row["posting_number"])
                        if entries:
                            funded.append(row)
                            funding.extend(entries)
                        if len(funded) == limit:
                            break
                    if len(funded) == limit or end < earliest:
                        break
                    earlier = await read_window()
                if funded:
                    summary = await recent_order_profit(
                        service, product_id, lines, funded, accruals=funding)
                    rows, used_earlier, accruals = funded, True, funding
        except OzonApiError as exc:
            finance_warning = str(exc)
        if summary is not None:
            try:
                bases = await recent_price_bases(service, product, rows, accruals, posting_groups)
            except OzonApiError as exc:
                price_warning = str(exc)
        if summary is not None:
            with service.store.connect() as db:
                saved = db.execute("SELECT payload FROM reports WHERE period LIKE ? ORDER BY "
                                   "json_extract(payload,'$.fetched_at') DESC LIMIT 1",
                                   (f"{BASIS}:{before}/%",)).fetchone()
            source = next((r for r in json.loads(saved[0])["rows"] if r["product_id"] == product_id), None) if saved else None
            if source and source.get("supply_units"):
                for basis in bases:
                    if basis["scheme"] == "FBO":
                        basis.update(overhead_units=source["supply_units"], overhead_cents=source["supply_cents"])
                fbo = {r["posting_number"] for r in rows if r["scheme"] == "FBO"}
                units = sum(a.redeemed - a.returned for a in accruals if a.posting in fbo)
                charge = int((Decimal(source["supply_cents"]) * units / source["supply_units"]).quantize(
                    Decimal(1), rounding=ROUND_HALF_UP))
                summary["supply_sold_cents"] = charge
                if summary["profit_cents"] is not None:
                    summary["profit_cents"] -= charge
                    if summary["revenue_cents"] > 0:
                        summary["margin_percent"] = str((Decimal(summary["profit_cents"]) * 100 /
                            summary["revenue_cents"]).quantize(Decimal(".01"), rounding=ROUND_HALF_UP))
    return {"orders": rows, "searched_from": str(min(before, end + timedelta(days=1))),
            "before": str(before), "timezone": service.settings.timezone,
            "profitability": summary, "finance_warning": finance_warning,
            "used_earlier_orders": used_earlier,
            "minimum_price_bases": bases, "minimum_price_warning": price_warning}



async def order_report(service, date_from, date_to, refresh, full_reload=False):
    now = datetime.now(ZoneInfo(service.settings.timezone))
    if date_from > date_to or date_to > now.date() or date_from < now.date() - timedelta(days=364):
        raise ValueError("Выберите заказы за последние 365 дней, не позднее сегодня")
    key = f"{BASIS}:{date_from}/{date_to}"

    def render(data, stale=False, warning=None):
        result = json.loads(json.dumps(data))
        apply_assignments(service.store, result)
        costs = service.store.all()
        for r in result["rows"]:
            r.pop("minimum_price_excluded", None)
            if result.get("average_fee_basis") != "completed_units":
                r["average_fee_cents"] = None
            cost = costs.get(r["product_id"])
            profit = (
                None
                if cost is None
                else r["revenue_cents"] - r["fees_cents"] - cost * (r["redeemed"] - r["returned"])
                - r.get("supply_sold_cents", 0) - r.get("other_cents", 0)
            )
            r.update(
                cost_cents=cost,
                profit_cents=profit,
                margin_percent=None
                if profit is None or r["revenue_cents"] <= 0
                else str(
                    (Decimal(profit) * 100 / r["revenue_cents"]).quantize(
                        Decimal(".01"), rounding=ROUND_HALF_UP
                    )
                ),
            )
        result.update(stale=stale, warning=warning)
        return result

    async with service.lock:
        cached = service.cached(key)
        if not refresh:
            return (
                render(cached, True, "Сохранённый отчёт по выбранным заказам") if cached else None
            )
        try:
            service.progress = "Получаем каталог и заказы FBO/FBS…"
            products = await service.client.get_catalog()
            by_sku = {str(s): p for p in products for s in p.skus}
            postings = []
            start = date_from
            while start <= date_to:
                end = min(start + timedelta(days=29), date_to)
                postings.extend(await shipment_window(service, start, end))
                start = end + timedelta(days=1)
            orders, _metadata = quantities(postings)
            pricing_entries = []
            general_entries = []
            expense_orders = {number: set(items) for number, items in orders.items()}
            if any(s not in by_sku for q in orders.values() for s in q):
                raise OzonApiError("Ozon: SKU заказа отсутствует в каталоге")
            details = order_details(products, orders, _metadata)
            types = await service.finance_post("/v1/finance/accrual/types", {})
            names = {
                str(t["id"]): t.get("description") or t["name"] for t in types["accrual_types"]
            }
            with service.store.connect() as db:
                db.execute(
                    "CREATE TABLE IF NOT EXISTS order_cash_days_v2 (day TEXT PRIMARY KEY, fetched_at TEXT NOT NULL, payload TEXT NOT NULL)"
                )
            totals, expenses, excluded = {}, {}, 0
            by_posting = {}
            day = date_from
            while day <= now.date():
                service.progress = f"Начисления выбранных заказов: {day} (до {now.date()})"
                with service.store.connect() as db:
                    saved = db.execute(
                        "SELECT fetched_at,payload FROM order_cash_days_v2 WHERE day=?", (str(day),)
                    ).fetchone()
                reusable = (
                    not full_reload
                    and saved
                    and day < now.date() - timedelta(days=13)
                    and 0 <= (now - datetime.fromisoformat(saved[0])).total_seconds() < 86400
                )
                if reusable:
                    entries = json.loads(saved[1])
                else:
                    entries = []
                    cursor = ""
                    seen = set()
                    for _ in range(1000):
                        payload = await service.finance_post(
                            "/v1/finance/accrual/by-day", {"date": str(day), "last_id": cursor}
                        )
                        page, nxt = payload.get("accruals"), payload.get("last_id")
                        if not isinstance(page, list) or not isinstance(nxt, str):
                            raise OzonApiError("Ozon: неполные начисления за день")
                        added = 0
                        for e in page:
                            identity = str(e.get("accrual_id") or "")
                            if not identity:
                                raise OzonApiError("Ozon: нет идентификатора начисления")
                            if identity not in seen:
                                seen.add(identity)
                                entries.append(e)
                                added += 1
                        if not nxt:
                            break
                        if nxt == cursor or not added:
                            raise OzonApiError("Ozon: повторная страница начислений")
                        cursor = nxt
                    else:
                        raise OzonApiError("Ozon: превышен предел страниц начислений")
                # Inbound costs are applied per product after the sales basis is calculated.
                pricing_entries.extend(e for e in entries if e.get("posting") and
                                       _metadata.get(e.get("unit_number"), {}).get("status") == "delivered")
                values, count = cash_day(entries, orders, by_posting=by_posting)
                extra = unbound_expenses(entries, names) if day <= date_to else {}
                if day <= date_to:
                    for entry in entries:
                        if entry.get("accrued_category") == "NON_ITEM":
                            general_entries.append((str(day), entry))
                        number = entry.get("unit_number")
                        if number and number not in orders and entry.get("posting"):
                            # Fees may arrive after an earlier order. Resolve its SKU without
                            # adding that order to the selected sales cohort.
                            expense_orders.setdefault(number, set()).update(
                                str(item.get("sku")) for item in entry["posting"].get("products") or []
                            )
                if not reusable:
                    with service.store.connect() as db:
                        db.execute(
                            "INSERT INTO order_cash_days_v2 VALUES (?,?,?) ON CONFLICT(day) DO UPDATE SET fetched_at=excluded.fetched_at,payload=excluded.payload",
                            (
                                str(day),
                                datetime.now(ZoneInfo(service.settings.timezone)).isoformat(),
                                json.dumps(entries, ensure_ascii=False),
                            ),
                        )
                        db.execute(
                            "DELETE FROM order_cash_days_v2 WHERE day<?",
                            (str(now.date() - timedelta(days=364)),),
                        )
                excluded += count
                for sku, v in values.items():
                    target = totals.setdefault(sku, {k: 0 for k in v})
                    for k, n in v.items():
                        target[k] += n
                for k, n in extra.items():
                    expenses[k] = expenses.get(k, 0) + n
                day += timedelta(days=1)
            completed = completed_fee_totals(orders, _metadata, by_posting)
            rows = []
            for p in products:
                v = {
                    k: sum(totals.get(str(s), {}).get(k, 0) for s in p.skus)
                    for k in (
                        "revenue_cents",
                        "buyer_paid_cents",
                        "discount_points_cents",
                        "ozon_subsidy_cents",
                        "fees_cents",
                        "redeemed",
                        "returned",
                    )
                }
                ordered = sum(q.get(str(s), 0) for q in orders.values() for s in p.skus)
                if not 0 <= v["returned"] <= v["redeemed"] <= ordered:
                    raise OzonApiError("Ozon: продажи и возвраты не согласованы с заказами")
                rows.append(
                    dict(
                        product_id=p.product_id,
                        offer_id=p.offer_id,
                        name=p.name,
                        ordered=ordered,
                        orders=details[p.product_id],
                        average_fee_cents=average_fee(
                            sum(completed.get(str(s), (0, 0))[0] for s in p.skus),
                            sum(completed.get(str(s), (0, 0))[1] for s in p.skus),
                        ),
                        **v,
                    )
                )
            from .minimum_price import load_price_bases
            price_warning = None
            try:
                bases = await load_price_bases(service, products, pricing_entries, types)
            except OzonApiError as exc:
                bases = {}
                price_warning = 'Минимальная цена недоступна: ' + str(exc)
            for row in rows:
                row['minimum_price_bases'] = bases.get(row['product_id'], [])
            manual = await allocate(service, rows, general_entries, types, names, expense_orders,
                                    _metadata, by_posting, products, full_reload)
            data = {
                "manual_expenses": manual,
                "minimum_price_warning": price_warning,
                "accounting_basis": BASIS,
                "average_fee_basis": "completed_units",
                "date_from": str(date_from),
                "date_to": str(date_to),
                "accrual_date_to": str(now.date()),
                "timezone": service.settings.timezone,
                "fetched_at": datetime.now(ZoneInfo(service.settings.timezone)).isoformat(),
                "rows": sorted(rows, key=lambda r: (-r["revenue_cents"], r["name"])),
                "expenses_complete": True,
                "unbound_expenses_cents": sum(expenses.values()),
                "unbound_expenses": [
                    {"name": k, "amount_cents": v} for k, v in sorted(expenses.items()) if v
                ],
                "excluded_accruals": excluded,
                "order_count": len(orders),
            }
            result = render(data)
            with service.store.connect() as db:
                db.execute(
                    "INSERT INTO reports VALUES (?,?) ON CONFLICT(period) DO UPDATE SET payload=excluded.payload",
                    (key, json.dumps(data, ensure_ascii=False)),
                )
            return result
        except OzonApiError as exc:
            if cached:
                return render(cached, True, str(exc))
            raise

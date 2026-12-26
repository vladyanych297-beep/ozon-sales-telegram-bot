import asyncio
import hashlib
import hmac
import json
from decimal import Decimal, InvalidOperation
from typing import Annotated, Literal

from fastapi import APIRouter, HTTPException, Request
from pydantic import BaseModel, Field

from .client import ForecastOzonClient, product_total
from .profitability import CostStore
from ozon_sales_bot.ozon import OzonApiError

router = APIRouter(prefix="/api/v1/prices")


def price_write_enabled(settings):
    return bool(settings.price_write_api_key and (settings.public_price_write or settings.price_owner_token_sha256))


def require_write_access(request, settings):
    if not price_write_enabled(settings):
        raise HTTPException(503, "Изменение цен ещё не настроено")
    if settings.public_price_write:
        return
    expected = settings.price_owner_token_sha256
    scheme, _, token = request.headers.get("Authorization", "").partition(" ")
    if scheme.lower() != "bearer" or not hmac.compare_digest(
        hashlib.sha256(token.encode()).hexdigest(), expected
    ):
        raise HTTPException(403, "Неверный код владельца")


def cents(value, *, allow_zero=False):
    try:
        amount = Decimal(str(value)) * 100
        if amount.is_finite() and (0 if allow_zero else 1) <= amount <= 100_000_000_000 and amount == int(amount):
            return int(amount)
    except (InvalidOperation, ValueError):
        pass
    return None


def price_row(item):
    price = item.get("price") or {}
    rub = price.get("currency_code") == "RUB"
    declared = price.get("declared_price") or {}
    return dict(
        product_id=str(item["product_id"]), offer_id=item.get("offer_id", ""),
        price_cents=cents(price.get("price")) if rub else None,
        promo_cents=cents(price.get("marketing_seller_price")) if rub else None,
        old_price_cents=cents(price.get("old_price")) if rub else None,
        min_price_cents=cents(price.get("min_price")) if rub else None,
        ozon_cost_cents=cents(price.get("net_price"), allow_zero=True) if rub else None,
        vat_percent=cents(price.get("vat"), allow_zero=True) if rub else None,
        declared_price_cents=cents(declared.get("amount")) if declared.get("currency") == "RUB" else None,
    )


async def price_page(client, filters, cursor="", limit=1000):
    page = await client._post("/v5/product/info/prices",
                              dict(filter=filters, cursor=cursor, limit=limit))
    if not isinstance(page.get("items"), list):
        raise OzonApiError("Ozon не вернул список цен")
    return page


async def current_price_row(client, product_id):
    page = await price_page(client, {"product_id": [product_id], "visibility": "ALL"})
    for item in page["items"]:
        if str(item.get("product_id")) == product_id:
            return price_row(item)
    return None


@router.get("")
async def list_prices(request: Request):
    source = request.app.state.service
    products = {p.product_id: p.name for p in await source.client.get_catalog()}
    store = CostStore(source.settings.snapshot_path.parent / "profitability.sqlite3")
    cached = {}
    with store.connect() as db:
        exists = db.execute("SELECT 1 FROM sqlite_master WHERE type='table' AND name='reports'").fetchone()
        if exists:
            record = db.execute("SELECT payload FROM reports WHERE period LIKE 'order_cash_v2:%' ORDER BY json_extract(payload,'$.fetched_at') DESC LIMIT 1").fetchone()
            if record:
                cached = json.loads(record[0])
    report_rows = {r["product_id"]: r for r in cached.get("rows", [])}
    costs = store.all()
    rows, cursor, seen = [], "", set()
    while True:
        page = await price_page(source.client, {"visibility": "ALL"}, cursor)
        for item in page["items"]:
            row = price_row(item)
            pid = row["product_id"]
            previous = report_rows.get(pid, {})
            row.update(name=products.get(pid, row["offer_id"]), cost_cents=costs.get(pid),
                       supply_units=previous.get("supply_units", 0),
                       supply_cents=previous.get("supply_cents", 0),
                       minimum_price_bases=previous.get("minimum_price_bases", []))
            rows.append(row)
        cursor = page.get("cursor")
        total = product_total(page, required=False)
        if not cursor or not page["items"] or (total is not None and len(rows) >= total):
            break
        if cursor in seen:
            raise OzonApiError("Ozon повторил страницу цен")
        seen.add(cursor)
    return {"rows": rows, "basis_at": cached.get("fetched_at"),
            "write_enabled": price_write_enabled(source.settings),
            "owner_code_required": not source.settings.public_price_write, "price_form": True}


class PriceChange(BaseModel):
    product_id: str = Field(pattern=r"^[1-9][0-9]{0,17}$")
    expected_cents: int = Field(strict=True, gt=0, le=100_000_000_000)
    price_cents: int = Field(strict=True, gt=0, le=100_000_000_000)


PriceField = Literal["price_cents", "old_price_cents", "min_price_cents",
                     "ozon_cost_cents", "vat_percent", "declared_price_cents"]
PriceValue = Annotated[int, Field(strict=True, ge=0, le=100_000_000_000)]
OZON_FIELDS = {
    "price_cents": "price",
    "old_price_cents": "old_price",
    "min_price_cents": "min_price",
    "ozon_cost_cents": "net_price",
    "vat_percent": "vat",
    "declared_price_cents": "declared_price",
}


class FieldChange(BaseModel):
    expected: PriceValue | None
    value: PriceValue


class PriceFormChange(BaseModel):
    product_id: str = Field(pattern=r"^[1-9][0-9]{0,17}$")
    fields: dict[PriceField, FieldChange] = Field(min_length=1)


def ozon_price_payload(product_id, actual, changes):
    payload = {"product_id": int(product_id), "currency_code": "RUB"}
    proposed = {**actual, **changes}
    if not proposed.get("price_cents"):
        raise HTTPException(422, "Укажите предельную цену больше нуля")
    if proposed.get("min_price_cents") and proposed["min_price_cents"] > proposed["price_cents"]:
        raise HTTPException(422, "Ограничение для акций не может быть выше предельной цены")
    if proposed.get("old_price_cents") and proposed["old_price_cents"] * 100 < proposed["price_cents"] * 105:
        raise HTTPException(422, "Зачёркнутая цена должна быть выше предельной минимум на 5%")
    for field, value in changes.items():
        ozon_field = OZON_FIELDS[field]
        if field == "vat_percent" and value not in (0, 5, 7, 10, 20, 22):
            raise HTTPException(422, "Выберите поддерживаемую ставку НДС")
        number = format(Decimal(value) / 100, ".2f")
        if field == "declared_price_cents":
            if not value:
                raise HTTPException(422, "Объявленная стоимость должна быть больше нуля")
            payload[ozon_field] = {"amount": number, "currency": "RUB"}
        else:
            payload[ozon_field] = number
    return payload


@router.post("")
async def change_price(request: Request, change: PriceFormChange | PriceChange):
    source = request.app.state.service
    settings = source.settings
    require_write_access(request, settings)
    legacy = isinstance(change, PriceChange)
    edits = ({"price_cents": FieldChange(expected=change.expected_cents, value=change.price_cents)}
             if legacy else change.fields)
    async with request.app.state.price_lock:
        actual = await current_price_row(source.client, change.product_id)
        if actual is None or any(actual[field] != edit.expected for field, edit in edits.items()):
            raise HTTPException(409, "Цена на Ozon изменилась. Обновите список и проверьте черновик.")
        changes = {field: edit.value for field, edit in edits.items() if edit.value != edit.expected}

        def verified(row):
            return {"status": "verified", "price_cents": row["price_cents"]} if legacy else {
                "status": "verified", "fields": {field: row[field] for field in edits},
            }

        if not changes:
            return verified(actual)
        payload = ozon_price_payload(change.product_id, actual, changes) if not legacy else {
            "product_id": int(change.product_id), "currency_code": "RUB",
            "price": format(Decimal(change.price_cents) / 100, ".2f"),
        }
        writer = ForecastOzonClient(settings.client_id, settings.price_write_api_key, settings.timezone)
        try:
            result = await writer._post("/v1/product/import/prices", {"prices": [payload]}, attempts=1)
        except OzonApiError as exc:
            raise HTTPException(503, "Подтверждение записи не получено. Обновите список перед повтором.") from exc
        finally:
            await writer.close()
        items = result.get("result")
        if not isinstance(items, list) or len(items) != 1:
            raise HTTPException(502, "Ответ Ozon неполный. Обновите список перед повтором.")
        item = items[0]
        if item.get("updated") is not True or item.get("errors"):
            errors = item.get("errors") or []
            reason = next((error["message"] for error in errors
                           if isinstance(error, dict) and isinstance(error.get("message"), str)), "")
            raise HTTPException(422, f"Ozon отклонил изменение. {reason[:320]}".strip())
        for _ in range(3):
            await asyncio.sleep(1)
            try:
                actual = await current_price_row(source.client, change.product_id)
            except OzonApiError:
                break
            if actual is not None and all((actual[field] or 0) == value for field, value in changes.items()):
                return verified(actual)
        return {"status": "pending"}

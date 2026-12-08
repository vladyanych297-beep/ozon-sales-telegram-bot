import hashlib

import pytest
from types import SimpleNamespace
from unittest.mock import AsyncMock

from fastapi.testclient import TestClient

from ozon_forecast.api import create_app
from ozon_forecast.settings import ServerSettings


@pytest.mark.parametrize("public_write", [False, True])
def test_single_price_change_with_readback(tmp_path, monkeypatch, public_write):
    token = "test-owner"
    settings = ServerSettings("shop", "reader", snapshot_path=tmp_path / "snapshot.json",
                              price_owner_token_sha256="" if public_write else hashlib.sha256(token.encode()).hexdigest(),
                              public_price_write=public_write,
                              price_write_api_key="writer")
    reader = AsyncMock()
    reader.get_catalog.return_value = []
    reader._post.return_value = {"items": [
        {"product_id": 42, "offer_id": "SKU", "price": {"currency_code": "RUB", "price": "100", "marketing_seller_price": "90"}}
    ]}
    writer = AsyncMock()

    async def write(endpoint, payload, *, attempts):
        assert endpoint == "/v1/product/import/prices"
        assert attempts == 1
        assert payload == {"prices": [{"product_id": 42, "currency_code": "RUB", "price": "120.50"}]}
        reader._post.return_value["items"][0]["price"]["price"] = "120.50"
        return {"result": [{"product_id": 42, "updated": True, "errors": []}]}

    writer._post.side_effect = write
    monkeypatch.setattr("ozon_forecast.prices.ForecastOzonClient", lambda *_: writer)
    with TestClient(create_app(SimpleNamespace(settings=settings, client=reader))) as http:
        path = "/api/v1/prices"
        headers = {} if public_write else {"Authorization": "Bearer " + token}
        change = dict(product_id="42", expected_cents=10000, price_cents=12050)
        assert http.get(path).json()["rows"][0]["promo_cents"] == 9000
        assert http.get(path).json()["owner_code_required"] is not public_write
        if not public_write:
            assert http.post(path, json=change).status_code == 403
            assert http.post(path, json=change, headers={"Authorization": "Bearer wrong"}).status_code == 403
        assert http.post(path, json={**change, "expected_cents": 9999}, headers=headers).status_code == 409
        writer._post.assert_not_called()
        assert http.post(path, json=change, headers=headers).json() == {"status": "verified", "price_cents": 12050}
        writer._post.assert_awaited_once()


def test_price_form_keeps_declared_cost_and_promo_limit_distinct(tmp_path, monkeypatch):
    settings = ServerSettings("shop", "reader", snapshot_path=tmp_path / "snapshot.json",
                              public_price_write=True, price_write_api_key="writer")
    reader = AsyncMock()
    reader.get_catalog.return_value = []
    price = {"currency_code": "RUB", "price": 619, "old_price": 3000, "min_price": 618,
             "net_price": 128, "vat": 0, "declared_price": {"amount": "232", "currency": "RUB"}}
    reader._post.return_value = {"items": [{"product_id": 42, "offer_id": "P0005", "price": price}]}
    writer = AsyncMock()

    async def write(endpoint, payload, *, attempts):
        assert endpoint == "/v1/product/import/prices"
        assert attempts == 1
        assert payload == {"prices": [{"product_id": 42, "currency_code": "RUB",
                                        "net_price": "129.00",
                                        "declared_price": {"amount": "110.00", "currency": "RUB"}}]}
        price["net_price"] = 129
        price["declared_price"]["amount"] = "110"
        return {"result": [{"product_id": 42, "updated": True, "errors": []}]}

    writer._post.side_effect = write
    monkeypatch.setattr("ozon_forecast.prices.ForecastOzonClient", lambda *_: writer)
    with TestClient(create_app(SimpleNamespace(settings=settings, client=reader))) as http:
        path = "/api/v1/prices"
        data = http.get(path).json()
        assert data["price_form"]
        row = data["rows"][0]
        assert (row["price_cents"], row["old_price_cents"], row["min_price_cents"]) == (61900, 300000, 61800)
        assert (row["ozon_cost_cents"], row["declared_price_cents"], row["vat_percent"]) == (12800, 23200, 0)
        assert row["cost_cents"] is None

        def update(**fields):
            return http.post(path, json={"product_id": "42", "fields": fields})

        assert update(declared_price_cents={"expected": 111300, "value": 11000}).status_code == 409
        assert update(min_price_cents={"expected": 61800, "value": 62500}).status_code == 422
        writer._post.assert_not_called()
        result = update(ozon_cost_cents={"expected": 12800, "value": 12900},
                        declared_price_cents={"expected": 23200, "value": 11000})
        assert result.json() == {"status": "verified",
                                 "fields": {"ozon_cost_cents": 12900, "declared_price_cents": 11000}}

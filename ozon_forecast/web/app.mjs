import {METRICS, quantity, money, supply, stockDays, sortedClusters, parseCost, parseWholeRubles, wholeRublesInput, rowProfit, margin, profitSummary, todayInZone, daysRange, validRange, validateReport, presetRange, minimumPrice, effectiveTarget, orderDate} from './model.mjs';
import {readReport, writeReport} from './storage.mjs';

const $ = id => document.getElementById(id);
const escape = value => String(value).replace(/[&<>"']/g, c => ({'&':'&amp;','<':'&lt;','>':'&gt;','"':'&quot;',"'":'&#39;'}[c]));
const states = {forecast: {report:null, cached:false, busy:false}, profit: {report:null, cached:false, busy:false}};
let savingCost = false, editingId = null, waitingWorker = null;
let metrics = new Set(Object.keys(METRICS));
try {
  const saved = JSON.parse(localStorage.getItem('varanez-metrics'));
  if (Array.isArray(saved)) metrics = new Set(saved.filter(key => key in METRICS));
} catch { /* Browser storage can be unavailable; defaults remain usable. */ }
const dateLabel = value => value.split('-').reverse().join('.');
function timestamp(value, timezone = 'Europe/Moscow') {
  return new Intl.DateTimeFormat('ru-RU', {timeZone: timezone, dateStyle:'short', timeStyle:'short'}).format(new Date(value));
}
function storageWarning(message = 'Не удалось сохранить отчёт на устройстве. Он доступен в этом окне; просмотр после закрытия без сети не гарантирован.') {
  $('storage-warning').textContent = message; $('storage-warning').hidden = false;
}
function message(id, text) { $(id).textContent = text; $(id).hidden = !text; }
function valueMetric(label, value, nonzero = false) {
  return `<div><dt>${escape(label)}</dt><dd${nonzero ? ' class="nonzero"' : ''}>${escape(value)}</dd></div>`;
}
function reportMeta(kind) {
  const {report:r, cached} = states[kind];
  const from = kind === 'forecast' ? r.sales_date_from : r.date_from;
  const to = kind === 'forecast' ? r.sales_date_to : r.date_to;
  const aged = Date.now() - Date.parse(r.fetched_at) > 300000;
  const stale = cached || r.stale || aged || !navigator.onLine;
  return `<div class="report-meta"><strong>${kind === 'forecast' ? 'Продажи' : 'Отчёт'}: ${dateLabel(from)} — ${dateLabel(to)}</strong>${kind === 'forecast' ? ` · прогноз ${quantity(r.period_days)} дн.` : ''}<br>Данные получены ${escape(timestamp(r.fetched_at, r.timezone))} · ${escape(r.timezone)}${stale ? '<div class="notice warning">Сохранённый отчёт. Свежесть данных не подтверждена — нажмите «Обновить» при наличии сети.</div>' : ''}${r.warning ? `<div class="notice warning">${escape(r.warning)}</div>` : ''}${r.cost_saved_at ? `<br>Себестоимость сохранена ${escape(timestamp(r.cost_saved_at, r.timezone))}.` : ''}</div>`;
}
function empty(title, text) { return `<div class="empty"><strong>${escape(title)}</strong>${escape(text)}</div>`; }
function postingFinance(p) {
  const header = `<div class="shipment-label">Отправление ${escape(p.number)}<br>${escape(p.scheme)} · ${escape(p.status)} · ${quantity(p.units)} шт.</div>`;
  if (p.revenue_cents == null) {
    return header + (p.finance_unavailable ? 'Финансы временно недоступны' : 'Пока нет начислений');
  }
  const color = p.profit_cents > 0 ? 'positive' : p.profit_cents < 0 ? 'negative' : '';
  return header + [
    ['Выручка', p.revenue_cents], ['Удержания Ozon', p.fees_cents],
    ['Себестоимость', p.cost_cents], ['Прибыль', p.profit_cents, color]
  ].map(([label,amount,tone]) => `<div class="breakdown-row"><span>${label}</span>
    <strong class="${tone || ''}">${money(amount)}</strong></div>`).join('');
}
function salesOrders(postings, timezone) {
  if (!postings.length) return '<p class="hint">Обновите план для просмотра заказов</p>';
  const orders = new Map();
  for (const p of postings) {
    if (!orders.has(p.order)) orders.set(p.order, []);
    orders.get(p.order).push(p);
  }
  return [...orders].map(([number, items]) => {
    const date = items[0].placed ? timestamp(items[0].placed, timezone) : '';
    const units = items.reduce((sum,p) => sum + p.units, 0);
    return `<details class="sales-order"><summary><span>№ ${escape(number)}
      <small>${escape(date)}</small></span><strong>${quantity(units)} шт.</strong></summary>
      ${items.map(postingFinance).join('')}</details>`;
  }).join('');
}
function renderAnalytics() {
  const panel = $('analytics-panel');
  const report = states.forecast.report;
  if (!report) {
    panel.innerHTML = empty('Продажи по кластерам', 'Обновите данные в плане поставок.');
    return;
  }
  const groups = new Map();
  let total = 0;
  for (const row of report.rows) {
    for (const {name, sales, postings = []} of row.clusters ?? []) {
      if (!sales) continue;
      if (!groups.has(name)) groups.set(name, {name, units:0, products:[]});
      const group = groups.get(name);
      group.products.push({row, sales, postings});
      group.units += sales;
      total += sales;
    }
  }
  const cards = [...groups.values()].sort((a,b) => b.units - a.units).map(group => {
    const share = (100 * group.units / total).toLocaleString('ru', {maximumFractionDigits:1});
    const lines = group.products.sort((a,b) => b.sales - a.sales).map(({row,sales,postings}) =>
      `<details class="sales-product"><summary class="sales-line"><span>${escape(row.name)}</span><strong>${quantity(sales)} шт.</strong></summary>
        ${salesOrders(postings, report.timezone)}</details>`);
    return `<details class="product"><summary><div><h3>${escape(group.name)} ▾</h3>
      <progress style="width:100%" value="${group.units}" max="${total}"></progress></div>
      <div class="product-aside"><strong>${quantity(group.units)} шт.</strong><small>${share} %</small></div></summary>
      <div class="product-body">${lines.join('')}</div></details>`;
  });
  panel.innerHTML = `<div class="page-heading"><h1>Продажи по кластерам</h1>
    <p>FBO + FBS · ${quantity(total)} шт.</p></div>${reportMeta('forecast')}
    <div class="product-list">${cards.join('')}</div>`;
}
function renderForecast() {
  if (!$('analytics-panel').hidden) renderAnalytics();
  const {report:r} = states.forecast;
  $('forecast-tools').hidden = !r;
  if (!r) {
    $('forecast-report').innerHTML = empty('Начните с периода продаж', 'Выберите периоды и нажмите «Обновить». Здесь появятся ваши товары и план поставок.');
    return;
  }
  const sum = key => r.rows.reduce((total, row) => total + BigInt(row[key]), 0n);
  $('forecast-report').innerHTML = `<section class="report-hero"><p>К поставке на ${quantity(r.period_days)} дн.</p><strong>${quantity(sum('to_supply'))} <small>шт.</small></strong></section>${reportMeta('forecast')}`;
  renderForecastList();
}
function renderForecastList() {
  const r = states.forecast.report;
  if (!r) return;
  const open = new Set([...$('forecast-list').querySelectorAll('details[open]')].map(el => el.dataset.id));
  const query = $('forecast-search').value.trim().toLocaleLowerCase('ru');
  const only = $('supply-only').checked;
  const rows = r.rows.filter(row => (!only || row.to_supply > 0) && `${row.name} ${row.offer_id} ${row.skus.join(' ')}`.toLocaleLowerCase('ru').includes(query)).sort((a, b) => b.to_supply - a.to_supply);
  $('forecast-count').textContent = `Товары · ${quantity(rows.length)} из ${quantity(r.rows.length)}`;
  $('forecast-list').innerHTML = rows.map(row => {
    const clusters = sortedClusters(row.clusters);
    return `<details class="product" data-id="${row.product_id}"${open.has(row.product_id) ? ' open' : ''}><summary><div><h3>${escape(row.name)}</h3><p class="article">${escape(row.offer_id)} · SKU ${escape(row.skus.join(', '))}</p></div><div class="product-aside"><strong>${quantity(row.to_supply)} шт.</strong></div></summary><div class="product-body"><dl class="metrics total-metrics">${valueMetric('Продажи FBO + FBS', quantity(row.sales_30_days), row.sales_30_days !== 0)}${valueMetric('Остаток FBO', quantity(row.stock), row.stock !== 0)}${valueMetric('В пути FBO', quantity(row.in_transit), row.in_transit !== 0)}${valueMetric('Запас, дней', stockDays(row.sales_30_days, row.stock, r.sales_period_days))}</dl>${clusters.map(c => {
      const values = {sales:quantity(c.sales), stock:quantity(c.stock), in_transit:quantity(c.in_transit), to_supply:quantity(supply(c.sales,r.period_days,c.stock,c.in_transit,r.sales_period_days)), stock_days:stockDays(c.sales,c.stock,r.sales_period_days)};
      return `<section class="cluster"><h4>${escape(c.name)}</h4><dl class="metrics">${Object.keys(METRICS).filter(key => metrics.has(key)).map(key => valueMetric(METRICS[key], values[key], ['sales','stock','in_transit'].includes(key) && c[key] !== 0)).join('')}</dl></section>`;
    }).join('')}${!clusters.length ? '<p class="hint">В отчёте нет данных по кластерам для этого товара.</p>' : !metrics.size ? '<p class="hint">Показатели скрыты. Выберите их в настройках над списком.</p>' : ''}<p class="hint">Запас = текущий остаток ÷ средние продажи за день. «—» означает, что продаж не было.</p></div></details>`;
  }).join('') || empty('Товаров не найдено', 'Измените поиск или отключите фильтр «Только к поставке».');
}
function expenseLinks(report) {
  if (!report.manual_expenses?.length) return '';
  return `<details class="metric-settings"><summary>Привязка расходов · ${report.manual_expenses.length}</summary>
    ${report.manual_expenses.map(item => `<label>${dateLabel(item.day)} · ${escape(item.name)} · ${money(item.amount_cents)}
      <select data-expense="${escape(item.accrual_id)}">
        <option value="">Оставить общим</option>
        ${report.rows.map(row => `<option value="${row.product_id}" ${row.product_id === item.product_id ? 'selected' : ''}>${escape(row.name)}</option>`).join('')}
      </select></label>`).join('')}</details>`;
}
$('profit-report').addEventListener('change', async event => {
  const select = event.target;
  if (!select.dataset.expense || savingCost || states.profit.busy) return;
  const {date_from, date_to} = states.profit.report;
  savingCost = true;
  syncControls();
  try {
    const body = {date_from, date_to, accrual_id:select.dataset.expense, product_id:select.value};
    const report = await request('/api/v1/profitability/expense', {
      method:'POST', headers:{'Content-Type':'application/json'}, body:JSON.stringify(body)
    });
    states.profit.report = validateReport('profit', report);
    try { await writeReport('profit',report); } catch { storageWarning(); }
  } catch (error) {
    message('profit-error', error.message);
  } finally {
    savingCost = false;
    renderProfit();
    syncControls();
  }
});
function renderProfit() {
  const {report:r} = states.profit;
  $('profit-tools').hidden = !r;
  if (!r) {
    $('profit-report').innerHTML = empty('Узнайте результат за период', 'Нажмите «Обновить», чтобы получить начисления и списания. Себестоимость общая для всех пользователей.');
    return;
  }
  const total = profitSummary(r);
  $('profit-report').innerHTML = `${reportMeta('profit')}${r.minimum_price_warning ? `<p class="notice warning">${escape(r.minimum_price_warning)}</p>` : ''}${r.accounting_basis !== 'order_cash_v2' ? '<div class="notice warning">Сохранён отчёт с другим принципом расчёта. Нажмите «Обновить».</div>' : ''}<section class="report-hero" aria-label="Заработано за период"><p>Заработано за период</p><strong>${total.complete ? money(total.total) : 'Не рассчитано'}</strong></section><section class="profit-overview"><div class="profit-breakdown"><div class="breakdown-row"><span>Прибыль товаров</span><strong>${money(total.goods)}</strong></div>${total.complete ? `<div class="breakdown-row"><span>Уже учтено в товарах</span><strong>${money(total.total - total.goods + total.expenses)}</strong></div><div class="breakdown-row"><span>Корректировка до фактических расходов</span><strong>${money(total.total - total.goods)}</strong></div>` : ''}<div class="breakdown-row"><span>Общие расходы Ozon</span><strong>${money(total.expenses == null ? null : -total.expenses)}</strong></div></div>${total.complete ? `<details class="expense-detail"><summary>Расходы по видам · ${quantity(r.unbound_expenses.length)}</summary>${r.unbound_expenses.map(e => `<div class="breakdown-row"><span>${escape(e.name)}</span><strong>${money(e.amount_cents)}</strong></div>`).join('') || '<p>Общих расходов за период нет.</p>'}</details><p class="hint">Общие расходы вычтены полностью по дате начисления за период. Возвраты расходов уменьшают сумму.</p>` : '<div class="notice warning">Неполный отчёт: общие расходы не загружены. Нажмите «Обновить» — итог пока не рассчитан.</div>'}<p class="hint">Себестоимость задана: ${quantity(r.rows.length-total.missing)} из ${quantity(r.rows.length)}. Без себестоимости: ${quantity(total.missing)}. Прибыль этих товаров не включена. Поиск не влияет на итог.</p><p class="hint">Налоги и внешние расходы не включены.</p></section>${expenseLinks(r)}<details class="metric-settings"><summary>Как считаются показатели</summary><p class="hint">В карточках удержания только с точной связью с заказом и SKU. Исключено из карточек строк начислений: ${quantity(r.excluded_accruals)}. Общие расходы учитываются отдельно, без повторного вычитания начислений заказа.</p><p class="hint">Выкуп и возврат определяются по начислению и возврату комиссии за продажу. У свежих заказов начисления ещё могут отсутствовать. Заказы отбираются по дате создания; начисления по ним учитываются до дня загрузки, включая операции после конца выбранного периода. Средние удержания считаются по выкупленным и отменённым единицам. Порог стоимости = средние удержания + себестоимость + поставка на единицу. Транспорт распределяется по объёму, обработка по количеству. В прибыли товара учитывается поставка выкупленных единиц FBO за вычетом возвратов.</p></details>`;
  renderProfitList();
}
let globalTarget = 20000;
try { globalTarget = parseCost(localStorage.getItem('varanez-target-profit') ?? '200') ?? 20000; } catch {}
$('target-profit').value = wholeRublesInput(globalTarget);
$('target-profit').addEventListener('input', () => {
  const input = $('target-profit');
  const value = parseWholeRubles(input.value);
  if (input.value && value === null) {
    input.value = wholeRublesInput(globalTarget);
    return;
  }
  if (value !== null && value !== parseWholeRubles(wholeRublesInput(globalTarget))) {
    globalTarget = value;
    try { localStorage.setItem('varanez-target-profit', input.value); } catch {}
  }
  renderProfitList();
});
$('target-profit').addEventListener('blur', () => {
  $('target-profit').value = wholeRublesInput(globalTarget);
});
let targetOverrides = Object.create(null), targetEditingId = null;
try {
  const saved = JSON.parse(localStorage.getItem('varanez-target-profits') ?? '{}');
  if (saved && typeof saved === 'object' && !Array.isArray(saved)) {
    for (const [id,value] of Object.entries(saved)) if (/^\d+$/.test(id) && Number.isSafeInteger(value) && value >= 0 && value <= 100000000000) targetOverrides[id] = value;
  }
} catch {}
function persistTargets() {
  try { localStorage.setItem('varanez-target-profits', JSON.stringify(targetOverrides)); }
  catch { storageWarning('Индивидуальная прибыль изменена в этом окне, но не сохранена на устройстве.'); }
}
$('profit-list').addEventListener('click', event => {
  const recent = event.target.closest('[data-recent]');
  if (recent) {
    const report = states.profit.report;
    const id = recent.dataset.recent;
    const row = report?.rows.find(item => String(item.product_id) === id);
    if (!row) return;
    recentSelection = {id, before:report.date_from};
    $('recent-product').textContent = `${row.name} · до ${report.date_from}`;
    $('recent-limit').value = recentLimits.get(id) ?? 3;
    $('recent-results').textContent = '';
    $('recent-submit').disabled = false;
    openDetailDialog($('recent-dialog'), recent);
    return;
  }

  const button=event.target.closest('[data-target]');
  if (!button) return;
  targetEditingId=button.dataset.target;
  const row=states.profit.report?.rows.find(r=>r.product_id === targetEditingId);
  if (!row) return;
  $('target-product').textContent=`${row.name} · ${row.offer_id}`;
  const value=effectiveTarget(globalTarget,targetOverrides,row.product_id);
  $('target-value').value=wholeRublesInput(value);
  message('target-error',''); $('target-dialog').showModal(); $('target-value').focus();
});
$('target-cancel').addEventListener('click',()=> $('target-dialog').close());
$('target-reset').addEventListener('click',()=> {
  delete targetOverrides[targetEditingId]; persistTargets(); $('target-dialog').close(); renderProfitList();
});
$('target-form').addEventListener('submit',event=> {
  event.preventDefault();
  const value=parseWholeRubles($('target-value').value);
  if (value === null) {message('target-error','Введите целое число от 0 до 1 000 000 000 ₽.');return;}
  const previous = targetOverrides[targetEditingId];
  if (value !== parseWholeRubles(wholeRublesInput(previous))) targetOverrides[targetEditingId]=value;
  persistTargets(); $('target-dialog').close(); renderProfitList();
});
function minimumMarkup(row, target = globalTarget) {
  if (row.minimum_price_excluded) return '<p class="hint">Минимальная цена: исключено из расчёта</p>';
  const bases=row.minimum_price_bases ?? [];
  if (!bases.length || target === null) return '<p class="hint">Минимальная цена: Недостаточно данных</p>';
  return bases.map(b => {
    const price=minimumPrice(row.cost_cents,target,b);
    return `<p class="hint"><strong>Минимальная цена ${escape(b.scheme)}: ${price === null ? 'Недостаточно данных' : money(price*100n)}</strong><br>${quantity(b.units)} успешных шт. · комиссия ${escape(String(Number(b.commission_rate)*100))}% · эквайринг ≈ ${escape(String(Number(b.acquiring_rate)*100))}%${Number(b.pending_units) > 0 ? `<br>Без подтверждённой логистики: ${quantity(b.pending_units)} шт. пропущено` : ""}</p>`;
  }).join('');
}
const detailStack = [];
function openDetailDialog(dialog, origin) {
  history.pushState({detail: dialog.id}, '');
  detailStack.push({dialog, origin});
  dialog.showModal();
  dialog.scrollTop = 0;
}
function closeDetailDialog() {
  if (detailStack.length) history.back();
}
window.addEventListener('popstate', event => {
  while (detailStack.length && detailStack.at(-1).dialog.id !== event.state?.detail) {
    const {dialog, origin} = detailStack.pop();
    dialog.close();
    origin.focus({preventScroll:true});
  }
});
for (const id of ['order-dialog', 'recent-dialog']) {
  $(id).addEventListener('cancel', event => {
    event.preventDefault();
    closeDetailDialog();
  });
}
$('order-back').addEventListener('click', closeDetailDialog);
document.addEventListener('click', event => {
  const button = event.target.closest('[data-posting]');
  if (!button) return;
  $('order-heading').textContent = 'Отправление ' + button.dataset.posting;
  $('order-date').textContent = button.dataset.orderDate;
  $('order-quantity').textContent = button.dataset.orderQuantity;
  openDetailDialog($('order-dialog'), button);
  $('order-heading').focus({preventScroll:true});
});
function orderButton(order, timezone) {
  const label = order.date_source === 'in_process_at' ? 'В обработке с' : 'Дата создания';
  const date = orderDate(order.created_at, timezone);
  const qty = `${order.scheme} · ${quantity(order.quantity)} шт.`;
  return `<button type="button" class="cost-button" data-posting="${escape(order.posting_number)}" data-order-date="${escape(label + ' · ' + date)}" data-order-quantity="${escape(qty)}">Отправление ${escape(order.posting_number)} <span>${escape(date)} · ${escape(qty)}</span></button>`;
}
function ordersMarkup(row) {
  const earlier = '<button type="button" class="cost-button" data-recent="' + escape(String(row.product_id)) + '">Заказы до периода</button>';
  if (row.ordered === 0) return earlier;
  if (!Array.isArray(row.orders)) return earlier + '<details class="expense-detail"><summary>Заказы и даты</summary><p>Обновите отчёт, чтобы загрузить даты заказов.</p></details>';
  const zone=states.profit.report?.timezone ?? 'Europe/Moscow';
  return earlier + `<details class="expense-detail"><summary>Заказы и даты · ${quantity(row.orders.length)}</summary><p class="hint">Дата создания · ${escape(zone)}</p>${row.orders.map(order => orderButton(order, zone)).join('') || '<p>Заказов за период нет.</p>'}</details>`;
}
const collapsedProfitGroups = new Set();
function renderProfitList() {
  const r = states.profit.report;
  if (!r) return;
  const query = $('profit-search').value.trim().toLocaleLowerCase('ru');
  const rows = r.rows.filter(row => `${row.name} ${row.offer_id}`.toLocaleLowerCase('ru').includes(query));
  $('profit-count').textContent = `Товары · ${quantity(rows.length)} из ${quantity(r.rows.length)}`;
  const openProducts = new Map([...$('profit-list').querySelectorAll('details[data-product]')].map(el =>
    [el.dataset.product, {open: el.open, sections: new Set([...el.querySelectorAll('[data-section][open]')].map(section => section.dataset.section))}]));
  const card = row => {
    const average = r.average_fee_basis === 'completed_units' ? row.average_fee_cents : null;
    const profit = rowProfit(row);
    const profitLabel = profit == null ? '—' : (profit > 0n ? '+' : '') + money(profit);
    const profitColor = profit == null ? '' : profit < 0n ? 'negative' : 'positive';
    const threshold = row.cost_cents == null || average == null ? null : BigInt(row.cost_cents) + BigInt(average) + BigInt(row.supply_unit_cents ?? 0);
    const target = effectiveTarget(globalTarget, targetOverrides, row.product_id);
    const minimums = row.minimum_price_excluded ? [] : (row.minimum_price_bases ?? []).flatMap(basis => {
      const price = minimumPrice(row.cost_cents, target, basis);
      return price == null ? [] : [`${escape(basis.scheme)} ${money(price * 100n)}`];
    });
    const saved = openProducts.get(String(row.product_id));
    const section = (id, title, body) =>
      `<details class="profit-section" data-section="${id}"${saved?.sections.has(id) ? ' open' : ''}><summary>${title}</summary>${body}</details>`;
    return `<details class="product profit-card" data-product="${escape(row.product_id)}"${saved?.open ? ' open' : ''}>
      <summary><div><h3>${escape(row.name)}</h3><p class="article">${escape(row.offer_id)}</p></div><strong class="${profitColor}">${profitLabel}</strong></summary>
      <div class="product-body">
        <dl class="metrics profit-key-metrics">${valueMetric('Прибыль', profitLabel)}${valueMetric('Маржа', margin(row))}
          <div><dt>Мин. цена</dt><dd>${minimums.join('<br>') || '—'}</dd></div></dl>
        ${section('finance', 'Продажи и удержания', `<dl class="metrics">${valueMetric('Заказано', quantity(row.ordered))}${valueMetric('Выкуплено', quantity(row.redeemed))}${valueMetric('Возвращено', quantity(row.returned))}${valueMetric('Выручка Ozon с учётом возвратов', money(row.revenue_cents))}${valueMetric('Оплата покупателей', money(row.buyer_paid_cents))}${valueMetric('Доплаты Ozon', money(row.ozon_subsidy_cents))}${valueMetric('Удержания Ozon', money(row.fees_cents))}
        ${row.supply_units ? valueMetric('Поставка · '+quantity(row.supply_units)+' шт.', money(row.supply_cents)) + valueMetric('Поставка / шт.',money(row.supply_unit_cents)) + valueMetric('На выкупленные FBO',money(row.supply_sold_cents)) + valueMetric('Себестоимость с поставкой',money(row.cost_cents == null ? null : row.cost_cents + row.supply_unit_cents)) : '<div>Нет данных о поставках за период</div>'}
        ${row.other_cents ? valueMetric('Прочие расходы',money(row.other_cents)) : ''}${valueMetric('Выручка магазина', money(BigInt(row.revenue_cents) - BigInt(row.fees_cents)))}${valueMetric('Средние удержания на завершённую ед.', money(average))}</dl>`)}
        ${section('cost', 'Себестоимость', `<button class="cost-button" data-cost="${row.product_id}"${states.profit.busy || savingCost ? ' disabled' : ''}><span>Себестоимость: <strong>${row.cost_cents == null ? 'не задана' : money(row.cost_cents)}</strong></span><span>Изменить ↗</span></button><p class="hint">Порог стоимости: <strong>${money(threshold)}</strong></p><button class="cost-button" data-target="${row.product_id}"><span>Желаемая прибыль / шт.: <strong>${money(effectiveTarget(globalTarget,targetOverrides,row.product_id))}</strong> · ${Object.hasOwn(targetOverrides,row.product_id) ? 'индивидуальная' : 'общая'}</span><span>Изменить ↗</span></button>${minimumMarkup(row, target)}`)}
        ${section('orders', 'Заказы', ordersMarkup(row))}
      </div>
    </details>`;
  };
  const groups = [
    ['positive', 'Прибыльные', []],
    ['negative', 'Неприбыльные', []],
    ['unknown', 'Без расчёта прибыли', []],
  ];
  for (const row of rows) {
    const profit = rowProfit(row);
    groups[profit == null ? 2 : profit > 0n ? 0 : 1][2].push(row);
  }
  $('profit-list').innerHTML = groups.filter(([, , items]) => items.length).map(([key, label, items]) =>
    `<details class="profit-group ${key}" data-profit-group="${key}"${collapsedProfitGroups.has(key) ? '' : ' open'}><summary>${label} · ${quantity(items.length)}</summary><div class="product-list">${items.map(card).join('')}</div></details>`
  ).join('') || empty('Товаров не найдено', 'Измените название или артикул в поиске.');
}
$('profit-list').addEventListener('toggle', event => {
  const group = event.target.dataset.profitGroup;
  if (!group) return;
  if (event.target.open) collapsedProfitGroups.delete(group);
  else collapsedProfitGroups.add(group);
}, true);
function syncControls() {
  for (const kind of ['forecast','profit']) {
    const form = $(`${kind}-form`);
    form.querySelector('button[type=submit]').disabled = states[kind].busy || savingCost;
    form.querySelector('button[type=submit]').textContent = states[kind].busy ? 'Обновляем…' : 'Обновить';
    form.querySelectorAll('input').forEach(input => { input.disabled = states[kind].busy || savingCost; });
    $(`${kind}-loading`).hidden = !states[kind].busy;
    $(`${kind}-panel`).setAttribute('aria-busy', String(states[kind].busy));
  }
  $('sales-calendar').disabled = states.forecast.busy || savingCost;
  syncPeriod();
  document.querySelectorAll('[data-expense]').forEach(el => {el.disabled = savingCost || states.profit.busy;});
  document.querySelectorAll('[data-cost]').forEach(el => {el.disabled = savingCost || states.profit.busy;});
}
function currentRange() {
  const today = todayInZone(states.profit.report?.timezone ?? 'Europe/Moscow');
  return document.querySelector('[name=mode]:checked').value === 'days' ? daysRange(Number($('profit-days').value), today) : {from:$('date-from').value, to:$('date-to').value};
}
function syncPeriod() {
  document.querySelectorAll('[data-period]').forEach(button => {button.disabled = states.profit.busy || savingCost;});
  const dates = document.querySelector('[name=mode]:checked').value === 'dates';
  $('profit-days-field').hidden = dates; $('profit-dates-fields').hidden = !dates;
  $('profit-days').disabled = dates || states.profit.busy || savingCost;
  $('date-from').disabled = $('date-to').disabled = !dates || states.profit.busy || savingCost;
  const today = todayInZone(states.profit.report?.timezone ?? 'Europe/Moscow');
  $('calendar-open').disabled = !dates || states.profit.busy || savingCost;
  $('calendar-open').textContent = $('date-from').value && $('date-to').value
    ? `Выбрать даты · ${$('date-from').value} — ${$('date-to').value}` : 'Выбрать даты';
  const range = currentRange();
  $('profit-range').textContent = range && validRange(range.from, range.to, today) ? `${dateLabel(range.from)} — ${dateLabel(range.to)} · обе даты включены` : 'Выберите от 1 до 365 дней, не позднее сегодня.';
}
$('period-presets').addEventListener('click', event => {
  const button = event.target.closest('[data-period]');
  if (!button || states.profit.busy || savingCost) return;
  const preset = button.dataset.period;
  const range = presetRange(preset, todayInZone(states.profit.report?.timezone ?? 'Europe/Moscow'));
  if (!range) return;
  const days = /^\d+$/.test(preset);
  document.querySelector(`[name=mode][value=${days ? 'days' : 'dates'}]`).checked = true;
  if (days) $('profit-days').value = preset;
  $('date-from').value = range.from; $('date-to').value = range.to;
  syncPeriod();
});
const isoDay = date => date.toISOString().slice(0, 10);
const utcDay = value => new Date(value + 'T00:00:00Z');
const monthStart = date => new Date(Date.UTC(date.getUTCFullYear(), date.getUTCMonth(), 1));
const shiftMonth = (date, offset) => new Date(Date.UTC(date.getUTCFullYear(), date.getUTCMonth() + offset, 1));
let visibleMonth, rangeStart, rangeEnd, choosingEnd;
function renderCalendar() {
  const today = todayInZone();
  const earliest = daysRange(365, today).from;
  const grid = $('calendar-grid');
  $('calendar-month').textContent = new Intl.DateTimeFormat('ru-RU', {year:'numeric', month:'long', timeZone:'UTC'}).format(visibleMonth);
  $('calendar-selection').textContent = choosingEnd ? `Начало ${dateLabel(rangeStart)}. Выберите конец.` : `${dateLabel(rangeStart)} — ${dateLabel(rangeEnd)}`;
  $('calendar-apply').disabled = choosingEnd || !validRange(rangeStart, rangeEnd, today) || rangeStart < earliest;
  $('month-prev').disabled = visibleMonth <= monthStart(utcDay(earliest));
  $('month-next').disabled = visibleMonth >= monthStart(utcDay(today));
  grid.innerHTML = ['Пн','Вт','Ср','Чт','Пт','Сб','Вс'].map(day => `<span>${day}</span>`).join('');
  for (let i = 0; i < (visibleMonth.getUTCDay() + 6) % 7; i++) grid.append(document.createElement('span'));
  const last = shiftMonth(visibleMonth, 1);
  for (let date = new Date(visibleMonth); date < last; date.setUTCDate(date.getUTCDate() + 1)) {
    const value = isoDay(date);
    const button = document.createElement('button');
    button.type = 'button';
    button.textContent = date.getUTCDate();
    button.dataset.day = value;
    button.disabled = value < earliest || value > today;
    button.setAttribute('aria-label', value);
    button.setAttribute('aria-pressed', String(value >= rangeStart && value <= rangeEnd));
    grid.append(button);
  }
}
let salesEnd = null;
let forecastCalendar = false;
function salesRange() {
  const days = Number($('sales-days').value);
  return Number.isInteger(days) && days >= 1 && days <= 365 ? daysRange(days, salesEnd || todayInZone()) : null;
}
function renderSalesPeriod() {
  const range = salesRange();
  $('sales-calendar').textContent = range
    ? `Период · ${dateLabel(range.from)} — ${dateLabel(range.to)}` : 'Выбрать период продаж';
}
$('sales-days').addEventListener('input', () => {
  salesEnd = null;
  renderSalesPeriod();
});
$('sales-calendar').addEventListener('click', () => {
  forecastCalendar = true;
  const range = salesRange() || daysRange(1);
  rangeStart = range.from;
  rangeEnd = range.to;
  choosingEnd = false;
  visibleMonth = monthStart(utcDay(rangeEnd));
  renderCalendar();
  $('calendar-dialog').showModal();
});
$('calendar-open').addEventListener('click', () => {
  forecastCalendar = false;
  rangeStart = $('date-from').value;
  rangeEnd = $('date-to').value;
  choosingEnd = false;
  visibleMonth = monthStart(utcDay(rangeEnd || todayInZone()));
  renderCalendar();
  $('calendar-dialog').showModal();
});
for (const [id, step] of [['month-prev', -1], ['month-next', 1]]) {
  $(id).addEventListener('click', () => { visibleMonth = shiftMonth(visibleMonth, step); renderCalendar(); });
}
$('calendar-grid').addEventListener('click', event => {
  const day = event.target.dataset.day;
  if (!day) return;
  if (choosingEnd) {
    rangeEnd = day;
    if (rangeEnd < rangeStart) [rangeStart, rangeEnd] = [rangeEnd, rangeStart];
  } else {
    rangeStart = rangeEnd = day;
  }
  choosingEnd = !choosingEnd;
  renderCalendar();
});
$('calendar-cancel').addEventListener('click', () => $('calendar-dialog').close());
$('calendar-apply').addEventListener('click', () => {
  if (forecastCalendar) {
    salesEnd = rangeEnd;
    $('sales-days').value = (utcDay(rangeEnd) - utcDay(rangeStart)) / 86400000 + 1;
    renderSalesPeriod();
    $('calendar-dialog').close();
    return;
  }
  $('date-from').value = rangeStart;
  $('date-to').value = rangeEnd;
  syncPeriod();
  $('calendar-dialog').close();
});
const recentLimits = new Map();
let recentSelection, recentRequest = 0;
$('recent-dialog').addEventListener('close', () => { recentRequest++; });
$('recent-close').addEventListener('click', closeDetailDialog);
$('recent-form').addEventListener('submit', async event => {
  event.preventDefault();
  const {id,before} = recentSelection;
  const limit = Number($('recent-limit').value);
  if (!Number.isInteger(limit) || limit < 1 || limit > 100) return;
  recentLimits.set(id, limit);
  const run = ++recentRequest;
  const results = $('recent-results');
  $('recent-submit').disabled = true;
  results.textContent = 'Ищем заказы FBO и FBS…';
  try {
    const data = await request('/api/v1/profitability/recent-orders?' + new URLSearchParams({product_id:id,before,limit}));
    if (run !== recentRequest) return;
    const p = data.profitability;
    const finance = p
      ? `<h3>Рентабельность последних заказов</h3><p>Начисления по ${quantity(p.orders_with_accruals)} из ${quantity(data.orders.length)} отправлений</p><p>Выкуплено ${quantity(p.redeemed)} · возвращено ${quantity(p.returned)}</p><p>Выручка ${money(p.revenue_cents)} · удержания ${money(p.fees_cents)}</p>${p.supply_sold_cents != null ? `<p>Поставка · ${money(p.supply_sold_cents)}</p>` : ''}<p>Средние удержания на завершённую ед. ${money(p.average_fee_basis === "completed_units" ? p.average_fee_cents : null)}</p><p><strong>${p.profit_cents == null ? 'Задайте себестоимость для расчёта прибыли' : 'Прибыль ' + money(p.profit_cents)}</strong>${p.margin_percent == null ? '' : ' · маржа ' + escape(p.margin_percent) + '%'}</p>`
      : data.orders.length ? `<p>${escape(data.finance_warning || 'Начисления по этим заказам пока не найдены')}</p>` : '';
    results.innerHTML = `<p>${data.orders.length ? `Найдено ${data.orders.length} из ${limit}` : 'Заказы не найдены'} · история с ${escape(data.searched_from)}</p>` +
      (data.used_earlier_orders ? "<p>По последним заказам начислений пока нет. Использованы более ранние.</p>" : "") + finance +
      (data.orders.length ? minimumMarkup({...data,cost_cents:p?.cost_cents}, effectiveTarget(globalTarget,targetOverrides,id)) : '') +
      (data.minimum_price_warning ? `<p>${escape(data.minimum_price_warning)}</p>` : '') +
      data.orders.map(order => orderButton(order, data.timezone)).join('');
  } catch (error) {
    if (run === recentRequest) results.textContent = error.message;
  } finally {
    if (run === recentRequest) $('recent-submit').disabled = false;
  }
});

async function request(path, options = {}, timeout = 210000) {
  const controller = new AbortController(), timer = setTimeout(() => controller.abort(), timeout);
  try {
    const response = await fetch(path, {...options, cache:'no-store', credentials:'same-origin', signal:controller.signal, headers:{Accept:'application/json', ...options.headers}});
    let body;
    try { body = await response.json(); } catch { throw new Error('Сервер вернул неожиданный ответ. Сохранённый отчёт доступен ниже.'); }
    if (!response.ok) {
      const error = new Error(typeof body.detail === 'string' ? body.detail.slice(0,600) : `Ошибка сервера (${response.status}). Повторите по кнопке «Обновить».`);
      error.status = response.status; throw error;
    }
    return body;
  } catch (error) {
    if (error.name === 'AbortError') throw new Error('Сервер не ответил вовремя. Последний отчёт сохранён. Повторите обновление позже.');
    if (error instanceof TypeError) throw new Error('Не удалось связаться с сервером. Проверьте подключение. Последний отчёт сохранён.');
    throw error;
  } finally { clearTimeout(timer); }
}
async function profitabilityReport(path) {
  const params = new URL(path,location.origin).searchParams;
  const query = new URLSearchParams({date_from:params.get('date_from'),date_to:params.get('date_to')});
  if (params.get('full_reload') === 'true') query.set('full_reload','true');
  let started;
  try {started = await request(`/api/v1/profitability/jobs?${query}`,{method:'POST'},20000);}
  catch (error) {
    // Backward compatibility for a 0.7.6 server; only after explicit Refresh.
    if (error.status === 404 || error.status === 405) return request(path,{},1500000);
    throw error;
  }
  if (typeof started.job_id !== 'string' || !/^[a-f0-9]{32}$/.test(started.job_id)) throw new Error('Сервер не подтвердил фоновую загрузку. Предыдущий отчёт сохранён.');
  const deadline = Date.now()+1800000;
  while (Date.now()<deadline) {
    const status = await request(`/api/v1/profitability/jobs/${started.job_id}`,{},20000);
    if (status.status === 'complete') return status.report;
    if (status.status === 'error') throw new Error(typeof status.error === 'string' ? status.error : 'Не удалось сформировать отчёт.');
    if (status.status !== 'running') throw new Error('Неизвестный статус загрузки. Повторите обновление позже.');
    $('profit-loading').lastElementChild.textContent = `${typeof status.progress === 'string' ? status.progress : 'Получаем заказы и начисления…'} При ограничениях Ozon сервер подождёт и продолжит.`;
    await new Promise(resolve => setTimeout(resolve,3000));
  }
  throw new Error('Загрузка продолжается дольше ожидаемого. Повторите «Обновить» позже — сервер сохраняет промежуточный результат.');
}
async function refresh(kind, path) {
  const state = states[kind];
  if (state.busy || savingCost) return;
  state.busy = true; message(`${kind}-error`, ''); syncControls();
  if (kind === 'profit') $('profit-loading').lastElementChild.textContent = 'Запускаем загрузку начислений, списаний и общих расходов…';
  try {
    const report = validateReport(kind, await (kind === 'profit' ? profitabilityReport(path) : request(path)));
    state.report = report; state.cached = false;
    try { await writeReport(kind, report); } catch { storageWarning(); }
  } catch (error) { state.cached = true; message(`${kind}-error`, error.message); }
  finally { state.busy = false; syncControls(); kind === 'forecast' ? renderForecast() : renderProfit(); }
}
$('forecast-form').addEventListener('submit', event => {
  event.preventDefault();
  const sales = Number($('sales-days').value), days = Number($('forecast-days').value);
  if (![sales,days].every(n => Number.isInteger(n) && n >= 1 && n <= 365)) { message('forecast-error','Укажите целое число дней от 1 до 365.'); return; }
  refresh('forecast', `/api/v1/forecast?days=${days}&sales_days=${sales}` + (salesEnd ? `&sales_end=${salesEnd}` : ''));
});
$('profit-form').addEventListener('submit', event => {
  event.preventDefault(); syncPeriod();
  const range = currentRange(), today = todayInZone(states.profit.report?.timezone ?? 'Europe/Moscow');
  if (!range || !validRange(range.from,range.to,today)) { message('profit-error','Выберите от 1 до 365 дней, не позднее сегодня.'); return; }
  refresh('profit', `/api/v1/profitability?date_from=${range.from}&date_to=${range.to}&refresh=true&full_reload=${event.submitter?.name === 'full-reload'}`);
});
$('profit-form').addEventListener('input', syncPeriod);
document.querySelectorAll('[data-tab]').forEach(button => button.addEventListener('click', () => {
  const tab = button.dataset.tab;
  document.querySelectorAll('[data-tab]').forEach(el => { if (el === button) el.setAttribute('aria-current','page'); else el.removeAttribute('aria-current'); });
  $('forecast-panel').hidden = tab !== 'forecast'; $('profit-panel').hidden = tab !== 'profit';
  $('analytics-panel').hidden = tab !== 'analytics';
  if (tab === 'analytics') renderAnalytics();
  document.title = `${button.textContent} · VaraneZ`;
}));
$('forecast-search').addEventListener('input',renderForecastList);
$('supply-only').addEventListener('change',renderForecastList);
$('profit-search').addEventListener('input',renderProfitList);
$('metrics').innerHTML = Object.entries(METRICS).map(([key,label]) => `<label><input type="checkbox" value="${key}"${metrics.has(key) ? ' checked' : ''}>${label}</label>`).join('');
$('metrics').addEventListener('change', () => {
  metrics = new Set([...$('metrics').querySelectorAll('input:checked')].map(input => input.value));
  try {localStorage.setItem('varanez-metrics', JSON.stringify([...metrics]));} catch { /* Preference only. */ }
  renderForecastList();
});
$('profit-list').addEventListener('click', event => {
  const button = event.target.closest('[data-cost]');
  if (!button || states.profit.busy || savingCost) return;
  const row = states.profit.report.rows.find(r => r.product_id === button.dataset.cost);
  editingId = row.product_id;
  $('cost-product').textContent = `${row.name} · ${row.offer_id}`;
  $('cost-value').value = wholeRublesInput(row.cost_cents);
  message('cost-error',''); $('cost-dialog').showModal(); $('cost-value').focus();
});
$('cost-cancel').addEventListener('click', () => { if (!savingCost) $('cost-dialog').close(); });
$('cost-dialog').addEventListener('cancel', event => { if (savingCost) event.preventDefault(); });
$('cost-form').addEventListener('submit', async event => {
  event.preventDefault();
  const cost = parseWholeRubles($('cost-value').value), id = editingId;
  if (cost == null) {message('cost-error','Введите целое число от 0 до 1 000 000 000 ₽.'); return;}
  if (savingCost || states.profit.busy) return;
  const previous = states.profit.report.rows.find(row => row.product_id === id)?.cost_cents;
  if (cost === parseWholeRubles(wholeRublesInput(previous))) {
    $('cost-dialog').close();
    return;
  }
  savingCost = true; message('cost-error',''); syncControls();
  $('cost-save').disabled = $('cost-cancel').disabled = $('cost-value').disabled = true;
  $('cost-save').textContent = 'Сохраняем на сервере…';
  try {
    const result = await request('/api/v1/profitability/cost',{method:'POST',headers:{'Content-Type':'application/json'},body:JSON.stringify({product_id:id,cost_cents:cost})},20000);
    if (result.product_id !== id || result.cost_cents !== cost) throw new Error('Сервер не подтвердил значение. Повторите сохранение.');
    const report = states.profit.report;
    report.rows.find(row => row.product_id === id).cost_cents = cost;
    report.cost_saved_at = new Date().toISOString();
    try {await writeReport('profit',report);} catch {storageWarning();}
    $('cost-dialog').close(); renderProfit();
  } catch (error) {message('cost-error',`Сохранение не подтверждено. ${error.message}`);}
  finally {
    savingCost = false; $('cost-save').disabled = $('cost-cancel').disabled = $('cost-value').disabled = false;
    $('cost-save').textContent = 'Сохранить для всех'; syncControls();
  }
});
for (const id of ['install-open','install-footer']) $(id).addEventListener('click', () => $('install-dialog').showModal());
$('install-close').addEventListener('click', () => $('install-dialog').close());
function networkState() {
  $('offline').hidden = navigator.onLine;
  if (!navigator.onLine) {states.forecast.cached = states.profit.cached = true; renderForecast(); renderProfit();}
}
window.addEventListener('online',networkState); window.addEventListener('offline',networkState);
document.addEventListener('visibilitychange', () => {if (!document.hidden) {syncPeriod(); renderForecast(); renderProfit();}});
// Age the visible timestamp without refreshing reports or touching open cards.
setInterval(() => {
  if (!document.hidden) for (const kind of ['forecast','profit']) {
    const meta = $(`${kind}-report`).querySelector('.report-meta');
    if (meta && states[kind].report) meta.outerHTML = reportMeta(kind);
  }
},60000);
// Keep dialogs inside the visible area when the iPhone software keyboard opens.
function viewport() {document.documentElement.style.setProperty('--visible-height',`${window.visualViewport?.height ?? innerHeight}px`);}
window.visualViewport?.addEventListener('resize',viewport); viewport();
async function initialize() {
  for (const kind of ['forecast','profit']) {
    try {
      const saved = await readReport(kind);
      if (saved && !states[kind].report) {
        states[kind].report = validateReport(kind,saved.report); states[kind].cached = true;
        const r = states[kind].report;
        if (kind === 'forecast') {$('sales-days').value=r.sales_period_days; $('forecast-days').value=r.period_days;}
        else {$('date-from').value=r.date_from; $('date-to').value=r.date_to; document.querySelector('[name=mode][value=dates]').checked=true;}
      }
    } catch {storageWarning('Сохранённый отчёт недоступен. Нажмите «Обновить» при наличии сети; новый отчёт появится после успешной загрузки.');}
  }
  const initial = daysRange(30);
  if (!$('date-from').value) {$('date-from').value=initial.from; $('date-to').value=initial.to;}
  renderSalesPeriod(); syncControls(); renderForecast(); renderProfit(); networkState();
  // Installing/updating the shell never requests reports or contacts Ozon.
  if ('serviceWorker' in navigator && window.isSecureContext) {
    try {
      const registration = await navigator.serviceWorker.register('./sw.js',{scope:'./',updateViaCache:'none'});
      const ready = worker => {waitingWorker=worker; $('sw-update').hidden=false;};
      if (registration.waiting) ready(registration.waiting);
      registration.addEventListener('updatefound', () => {
        const worker=registration.installing;
        worker?.addEventListener('statechange', () => {if (worker.state === 'installed' && navigator.serviceWorker.controller) ready(worker);});
      });
    } catch {storageWarning('Офлайн-запуск интерфейса не настроен. Проверьте HTTPS и откройте приложение ещё раз при наличии сети.');}
  }
}
$('sw-apply').addEventListener('click', () => {
  if (savingCost || states.forecast.busy || states.profit.busy || $('cost-dialog').open) {storageWarning('Завершите обновление или редактирование себестоимости, затем установите новую версию интерфейса.'); return;}
  navigator.serviceWorker.addEventListener('controllerchange', () => location.reload(),{once:true});
  waitingWorker?.postMessage('ACTIVATE');
});
renderForecast(); renderProfit();
initialize();

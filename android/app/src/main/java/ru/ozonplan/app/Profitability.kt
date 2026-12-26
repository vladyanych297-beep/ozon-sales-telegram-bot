package ru.ozonplan.app

import android.app.Application
import androidx.activity.compose.BackHandler
import androidx.lifecycle.AndroidViewModel
import androidx.lifecycle.viewModelScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import org.json.JSONObject
import java.io.File
import java.math.BigDecimal
import java.math.RoundingMode
import java.security.MessageDigest
import java.time.LocalDate
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.saveable.rememberSaveableStateHolder
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.unit.dp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import androidx.lifecycle.viewmodel.compose.viewModel

internal fun profitabilityRange(days: Int, today: LocalDate = LocalDate.now()): Pair<LocalDate, LocalDate> {
    require(days in 1..365)
    return today.minusDays(days.toLong() - 1) to today
}

internal fun costCents(text: String): Long? = runCatching {
    val number = text.trim().replace(',', '.').toBigDecimal()
    require(number >= BigDecimal.ZERO && number <= BigDecimal("1000000000"))
    number.movePointRight(2).longValueExact()
}.getOrNull()

internal fun currency(cents: Long): String = groupThousands(BigDecimal.valueOf(cents, 2).setScale(2).toPlainString()).replace('.', ',') + " ₽"

internal fun effectiveTarget(global: Long?, individual: Long?): Long? = individual?.takeIf { it in 0..100000000000L } ?: global

internal fun orderDate(value: String?, timezone: String): String = runCatching {
    java.time.OffsetDateTime.parse(requireNotNull(value)).atZoneSameInstant(java.time.ZoneId.of(timezone))
        .format(java.time.format.DateTimeFormatter.ofPattern("dd.MM.yyyy HH:mm"))
}.getOrDefault("Дата не передана Ozon")

internal fun minimumPriceRubles(cost: Long?, target: Long?, basis: JSONObject): Long? = runCatching {
    require(cost != null && cost > 0 && target != null && target >= 0 && basis.getBoolean("complete"))
    val n = basis.getLong("units").toBigDecimal()
    val h = basis.getLong("overhead_units").toBigDecimal()
    require(n > BigDecimal.ZERO && h > BigDecimal.ZERO)
    val commission = basis.getString("commission_rate").toBigDecimal()
    val acquiring = basis.getString("acquiring_rate").toBigDecimal()
    val remaining = BigDecimal.ONE - commission - acquiring
    require(commission >= BigDecimal.ZERO && acquiring >= BigDecimal.ZERO && remaining > BigDecimal.ZERO)
    val numerator = (cost.toBigDecimal() + target.toBigDecimal()) * n * h +
        basis.getLong("fixed_cents").toBigDecimal() * h + basis.getLong("overhead_cents").toBigDecimal() * n
    require(numerator > BigDecimal.ZERO)
    numerator.divide(BigDecimal(100) * n * h * remaining, 0, RoundingMode.CEILING).longValueExact()
}.getOrNull()

internal data class ProfitRow(val id: String, val offer: String, val name: String,
    val ordered: Long, val redeemed: Long, val returned: Long,
    val revenue: Long, val fees: Long, val cost: Long?,
    val buyerPaid: Long? = null, val points: Long? = null, val subsidy: Long? = null,
    val averageFee: Long? = null,
    val supply: Long = 0, val supplied: Long = 0, val perUnit: Long = 0,
    val soldSupply: Long = 0, val other: Long = 0) {
    val profit: Long? get() = cost?.let { revenue - fees - soldSupply - other - it * (redeemed - returned) }
    val margin: String? get() = profit?.takeIf { revenue > 0 }?.let {
        BigDecimal.valueOf(it).multiply(BigDecimal(100)).divide(BigDecimal.valueOf(revenue), 2, RoundingMode.HALF_UP).toPlainString() + " %"
    }
    val costThreshold: Long? get() = cost?.let { unitCost -> averageFee?.let { it + unitCost + perUnit } }
}

internal fun parseProfitRows(json: JSONObject): List<ProfitRow> {
    val rows = json.getJSONArray("rows")
    return (0 until rows.length()).map { index ->
        val r = rows.getJSONObject(index)
        ProfitRow(r.getString("product_id"), r.getString("offer_id"), r.getString("name"),
            r.getLong("ordered"), r.getLong("redeemed"), r.getLong("returned"),
            r.getLong("revenue_cents"), r.getLong("fees_cents"),
            if (r.isNull("cost_cents")) null else r.getLong("cost_cents"),
            if (r.has("buyer_paid_cents")) r.getLong("buyer_paid_cents") else null,
            if (r.has("discount_points_cents")) r.getLong("discount_points_cents") else null,
            if (r.has("ozon_subsidy_cents")) r.getLong("ozon_subsidy_cents") else null,
            if (json.optString("average_fee_basis") == "completed_units" && !r.isNull("average_fee_cents"))
                r.getLong("average_fee_cents") else null,
            r.optLong("supply_cents"), r.optLong("supply_units"), r.optLong("supply_unit_cents"),
            r.optLong("supply_sold_cents"), r.optLong("other_cents"))
    }
}

internal data class ProfitState(val server: String = "", val from: String = LocalDate.now().minusDays(29).toString(),
    val to: String = LocalDate.now().toString(), val daysInput: String = "30", val report: String? = null,
    val loading: Boolean = false, val saving: Boolean = false, val error: String? = null,
    val cached: Boolean = false, val progress: String = "Получаем заказы и начисления…") {
    val valid: Boolean get() = runCatching {
        val a = LocalDate.parse(from); val b = LocalDate.parse(to)
        (daysInput.isEmpty() || daysInput.toIntOrNull() in 1..365) && !a.isAfter(b) && !b.isAfter(LocalDate.now()) && java.time.temporal.ChronoUnit.DAYS.between(a, b) < 365
    }.getOrDefault(false)
}

internal class ProfitabilityViewModel(app: Application) : AndroidViewModel(app) {
    private val mutable = MutableStateFlow(ProfitState())
    val state = mutable.asStateFlow()
    private fun cache(server: String): File {
        val key = MessageDigest.getInstance("SHA-256").digest(server.toByteArray(Charsets.UTF_8)).joinToString("") { "%02x".format(it) }
        return File(getApplication<Application>().filesDir, "profitability-$key.json")
    }
    fun connect(server: String) {
        if (server == mutable.value.server) return
        val saved = runCatching { cache(server).readText(Charsets.UTF_8).also { parseProfitRows(JSONObject(it)) } }.getOrNull()
        val json = saved?.let(::JSONObject)
        mutable.value = ProfitState(server = server, report = saved, cached = saved != null,
            from = json?.getString("date_from") ?: LocalDate.now().minusDays(29).toString(),
            to = json?.getString("date_to") ?: LocalDate.now().toString(),
            daysInput = if (json == null) "30" else "")
    }
    fun dates(from: String, to: String) { mutable.value = mutable.value.copy(from = from, to = to, daysInput = "") }
    fun days(value: String) {
        val count = value.toIntOrNull()
        val range = count?.takeIf { it in 1..365 }?.let { profitabilityRange(it) }
        mutable.value = mutable.value.copy(daysInput = value,
            from = range?.first?.toString() ?: mutable.value.from,
            to = range?.second?.toString() ?: mutable.value.to)
    }
    private fun persist(server: String, raw: String) {
        val target = cache(server); val temp = File(target.path + ".tmp")
        temp.writeText(raw, Charsets.UTF_8)
        java.nio.file.Files.move(temp.toPath(), target.toPath(), java.nio.file.StandardCopyOption.REPLACE_EXISTING)
    }
    fun refresh(fullReload: Boolean = false) {
        val selected = mutable.value
        val range = selected.daysInput.toIntOrNull()?.takeIf { it in 1..365 }?.let { profitabilityRange(it) }
        val before = if (range == null) selected else selected.copy(from = range.first.toString(), to = range.second.toString())
        if (!before.valid || before.loading || before.saving || before.server.isBlank()) return
        mutable.value = before.copy(loading = true, error = null)
        viewModelScope.launch {
            try {
                val raw = withContext(Dispatchers.IO) {
                    val started = JSONObject(serverRequest(before.server, "/api/v1/profitability/jobs?date_from=${before.from}&date_to=${before.to}&full_reload=$fullReload", body = JSONObject()))
                    val jobId = started.getString("job_id")
                    var completed: String? = null
                    repeat(600) {
                        if (completed == null) {
                            kotlinx.coroutines.delay(3000)
                            val status = JSONObject(serverRequest(before.server, "/api/v1/profitability/jobs/$jobId"))
                            withContext(Dispatchers.Main) {
                                if (mutable.value.server == before.server) mutable.value = mutable.value.copy(progress = status.optString("progress", "Загружаем отчёт…"))
                            }
                            when (status.getString("status")) {
                                "complete" -> completed = status.getJSONObject("report").toString()
                                "error" -> throw IllegalStateException(status.getString("error"))
                            }
                        }
                    }
                    (completed ?: throw IllegalStateException("Загрузка продолжается дольше ожидаемого. Повторите обновление позже.")).also {
                        parseProfitRows(JSONObject(it)); persist(before.server, it)
                    }
                }
                if (mutable.value.server == before.server) mutable.value = mutable.value.copy(report = raw, cached = false)
            } catch (e: Exception) {
                if (mutable.value.server == before.server) mutable.value = mutable.value.copy(error =
                    e.message ?: "Не удалось загрузить отчёт. Сохранённые данные доступны ниже.", cached = true)
            } finally {
                if (mutable.value.server == before.server) mutable.value = mutable.value.copy(loading = false)
            }
        }
    }
    suspend fun recentOrders(productId: String, before: String, limit: Int): JSONObject = withContext(Dispatchers.IO) {
        val id = android.net.Uri.encode(productId)
        JSONObject(serverRequest(mutable.value.server,
            "/api/v1/profitability/recent-orders?product_id=$id&before=$before&limit=$limit"))
    }
    fun assignExpense(accrual: String, product: String) {
        val before = mutable.value
        if (before.saving || before.loading || before.report == null) return
        mutable.value = before.copy(saving = true, error = null)
        viewModelScope.launch {
            try {
                val raw = withContext(Dispatchers.IO) {
                    val previous = JSONObject(before.report)
                    val body = JSONObject().put("date_from", previous.getString("date_from"))
                        .put("date_to", previous.getString("date_to"))
                        .put("accrual_id", accrual).put("product_id", product)
                    serverRequest(before.server, "/api/v1/profitability/expense", body = body).also {
                        parseProfitRows(JSONObject(it))
                        persist(before.server, it)
                    }
                }
                if (mutable.value.server == before.server) mutable.value = mutable.value.copy(report = raw)
            } catch (e: Exception) {
                mutable.value = mutable.value.copy(error = "Проверьте привязку расхода после обновления отчёта")
            } finally { mutable.value = mutable.value.copy(saving = false) }
        }
    }
    fun saveCost(id: String, cents: Long, onSaved: () -> Unit) {
        val before = mutable.value
        if (before.saving || before.loading) return
        mutable.value = before.copy(saving = true, error = null)
        viewModelScope.launch {
            try {
                val raw = withContext(Dispatchers.IO) {
                    serverRequest(before.server, "/api/v1/profitability/cost", body = JSONObject().put("product_id", id).put("cost_cents", cents))
                    val report = JSONObject(requireNotNull(before.report))
                    val rows = report.getJSONArray("rows")
                    for (i in 0 until rows.length()) if (rows.getJSONObject(i).getString("product_id") == id) rows.getJSONObject(i).put("cost_cents", cents)
                    report.toString().also { persist(before.server, it) }
                }
                if (mutable.value.server == before.server) { mutable.value = mutable.value.copy(report = raw); onSaved() }
            } catch (e: Exception) {
                mutable.value = mutable.value.copy(error = (e as? ApiException)?.message ?: "Не удалось сохранить себестоимость на сервере. Изменение не применено.")
            } finally { mutable.value = mutable.value.copy(saving = false) }
        }
    }
}

internal fun totalProfit(rows: List<ProfitRow>, unboundExpenses: Long = 0L): Long =
    rows.sumOf { it.profit ?: 0L } - unboundExpenses

private enum class ProfitGroup(val label: String, val tint: Color, val textColor: Color) {
    PROFIT("Прибыльные", Color(0xFFEEF8F0), Color(0xFF146333)),
    NO_PROFIT("Неприбыльные", Color(0xFFFFF1EF), Color(0xFF9A3027)),
    UNKNOWN("Без расчёта прибыли", Color(0xFFF2F4F8), Color(0xFF47536A));

    companion object {
        fun forProfit(profit: Long?) = when {
            profit == null -> UNKNOWN
            profit > 0 -> PROFIT
            else -> NO_PROFIT
        }
    }
}

@OptIn(ExperimentalMaterial3Api::class)
@Composable
internal fun ProfitabilityScreen(server: String, onBack: () -> Unit, model: ProfitabilityViewModel = viewModel()) {
    val state by model.state.collectAsStateWithLifecycle()
    LaunchedEffect(server) { model.connect(server) }
    var editId by rememberSaveable { mutableStateOf<String?>(null) }
    var costText by rememberSaveable { mutableStateOf("") }
    var query by rememberSaveable { mutableStateOf("") }
    val preferences = model.getApplication<Application>().getSharedPreferences("minimum-price", 0)
    var targetCents by rememberSaveable { mutableStateOf(costCents(preferences.getString("target", "200") ?: "200")) }
    var targetProfit by rememberSaveable { mutableStateOf(wholeRublesInput(targetCents)) }
    var individualTargets by remember(server) { mutableStateOf(preferences.getString("targets:$server", "{}") ?: "{}") }
    var targetEditId by rememberSaveable { mutableStateOf<String?>(null) }
    var targetText by rememberSaveable { mutableStateOf("") }
    val targetValues = runCatching { JSONObject(individualTargets) }.getOrElse { JSONObject() }
    val report = state.report?.let { JSONObject(it) }
    val rows = report?.let(::parseProfitRows).orEmpty()
    val allocated = rows.filter { it.cost != null }.sumOf { it.soldSupply + it.other }
    var collapsedGroups by rememberSaveable { mutableStateOf(arrayListOf<String>()) }
    var showReportOptions by rememberSaveable { mutableStateOf(false) }
    var showCalendar by rememberSaveable { mutableStateOf(false) }
    var recentId by rememberSaveable(server) { mutableStateOf<String?>(null) }
    var recentLimit by rememberSaveable(server) { mutableStateOf("3") }
    val recentPrefs = androidx.compose.ui.platform.LocalContext.current
        .getSharedPreferences("profitability-recent", android.content.Context.MODE_PRIVATE)
    val recentScope = rememberCoroutineScope()
    val focusManager = androidx.compose.ui.platform.LocalFocusManager.current
    var recentResult by remember(server, recentId) { mutableStateOf<JSONObject?>(null) }
    var recentError by remember(server, recentId) { mutableStateOf<String?>(null) }
    var recentLoading by remember(server, recentId) { mutableStateOf(false) }
    var recentJob by remember { mutableStateOf<kotlinx.coroutines.Job?>(null) }
    if (showCalendar) {
        SalesCalendar(state.from.takeIf { state.valid }, state.to.takeIf { state.valid },
            dismiss = { showCalendar = false }) { start, end -> model.dates(start.toString(), end.toString()) }
    }
    val reportUiState = rememberSaveableStateHolder()
    var orderDetail by rememberSaveable(server) { mutableStateOf<String?>(null) }
    var orderTimezone by rememberSaveable(server) { mutableStateOf("Europe/Moscow") }
    fun openOrder(order: JSONObject, timezone: String) {
        orderTimezone = timezone
        orderDetail = order.toString()
    }
    orderDetail?.let { raw ->
        val order = JSONObject(raw)
        val date = order.optString("created_at").takeIf { it != "null" }
        AlertDialog(onDismissRequest = { orderDetail = null },
            title = { Text("Отправление ${order.getString("posting_number")}") },
            text = {
                Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                    val label = if (order.optString("date_source") == "in_process_at") "В обработке с" else "Дата создания"
                    Text("$label · ${orderDate(date, orderTimezone)}")
                    Text("${order.getString("scheme")} · ${groupThousands(order.getLong("quantity").toString())} шт.")
                }
            }, confirmButton = { TextButton(onClick = { orderDetail = null }) { Text("Назад") } })
    }
    var expandedProduct by rememberSaveable(server) { mutableStateOf<String?>(null) }
    val reportListState = androidx.compose.foundation.lazy.rememberLazyListState()
    val recentRow = rows.find { it.id == recentId }
    BackHandler(enabled = recentRow == null, onBack = onBack)
    if (recentRow != null && report != null) {
        val before = report.getString("date_from")
        fun closeRecent() {
            recentJob?.cancel()
            recentId = null
        }
        BackHandler(onBack = ::closeRecent)
        Scaffold(
            topBar = {
                TopAppBar(
                    title = { Text("Заказы до периода") },
                    navigationIcon = { TextButton(onClick = ::closeRecent) { Text("Закрыть") } }
                )
            }
        ) { padding ->
            Column(
                Modifier.fillMaxSize().padding(padding).imePadding()
                    .verticalScroll(rememberScrollState()).padding(16.dp),
                verticalArrangement = Arrangement.spacedBy(8.dp)
            ) {
                    Text("${recentRow.name} · до $before")
                    OutlinedTextField(recentLimit, { if (it.length <= 3 && it.all(Char::isDigit)) recentLimit = it },
                        label = { Text("Количество заказов") }, singleLine = true, enabled = !recentLoading,
                        keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Number))
                Button(enabled = !recentLoading && recentLimit.toIntOrNull() in 1..100, onClick = {
                    focusManager.clearFocus()
                    val limit = recentLimit.toInt()
                    recentPrefs.edit().putInt("$server|${recentRow.id}", limit).apply()
                    recentLoading = true
                    recentError = null
                    recentResult = null
                    recentJob = recentScope.launch {
                        try {
                            val result = model.recentOrders(recentRow.id, before, limit)
                            val bases = result.optJSONArray("minimum_price_bases")
                            if (bases != null && (0 until bases.length()).any { bases.getJSONObject(it).optBoolean("complete") }) {
                                recentPrefs.edit().putString("basis:$server|${recentRow.id}", bases.toString()).apply()
                            }
                            recentResult = result
                        }
                        catch (e: kotlinx.coroutines.CancellationException) { throw e }
                        catch (e: Exception) { recentError = e.message ?: "Не удалось получить заказы" }
                        finally { recentLoading = false }
                    }
                }) { Text("Найти") }
                    if (recentLoading) {
                        LinearProgressIndicator(Modifier.fillMaxWidth())
                        Text("Проверяем историю FBO и FBS…")
                    }
                    recentError?.let { Text(it, color = MaterialTheme.colorScheme.error) }
                    recentResult?.let { result ->
                        val found = result.getJSONArray("orders")
                        val summary = if (found.length() == 0) "Заказы не найдены" else "Найдено ${found.length()}"
                        Text("$summary · история с ${result.getString("searched_from")}")
                        if (result.optBoolean("used_earlier_orders")) Text("По последним заказам начислений пока нет. Использованы более ранние.")
                        result.optJSONObject("profitability")?.let { figures ->
                            Text("Рентабельность последних заказов", fontWeight = FontWeight.Bold)
                            Text("Начисления получены по ${figures.getInt("orders_with_accruals")} из ${found.length()} отправлений")
                            Text("Выкуплено ${figures.getInt("redeemed")} · возвращено ${figures.getInt("returned")}")
                            Text("Выручка: ${currency(figures.getLong("revenue_cents"))} · удержания: ${currency(figures.getLong("fees_cents"))}")
                            val average = if (figures.optString("average_fee_basis") == "completed_units" && !figures.isNull("average_fee_cents"))
                                currency(figures.getLong("average_fee_cents")) else "—"
                            Text("Средние удержания на завершённую единицу: $average")
                            if (figures.has("supply_sold_cents")) Text("Поставка: ${currency(figures.getLong("supply_sold_cents"))}")
                            if (figures.isNull("profit_cents")) Text("Задайте себестоимость для расчёта прибыли")
                            else {
                                Text("Прибыль: ${currency(figures.getLong("profit_cents"))}", fontWeight = FontWeight.SemiBold)
                                if (!figures.isNull("margin_percent")) Text("Маржа: ${figures.getString("margin_percent")}%")
                            }
                        } ?: if (found.length() > 0) {
                            Text(result.optString("finance_warning").takeUnless { it.isBlank() || it == "null" }
                                ?: "Начисления по этим заказам пока не найдены")
                        } else Unit
                        if (found.length() > 0) {
                            val cost = result.optJSONObject("profitability")?.let { figures ->
                                if (figures.isNull("cost_cents")) null else figures.getLong("cost_cents")
                            }
                            val target = effectiveTarget(targetCents,
                                if (targetValues.has(recentRow.id)) targetValues.optLong(recentRow.id, -1) else null)
                            val bases = result.optJSONArray("minimum_price_bases")
                            val minimums = (0 until (bases?.length() ?: 0)).mapNotNull { i ->
                                val basis = requireNotNull(bases).getJSONObject(i)
                                minimumPriceRubles(cost, target, basis)?.let { basis.getString("scheme") to it }
                            }
                            minimums.forEach { (scheme, amount) ->
                                Text("Минимальная цена $scheme: ${groupThousands(amount.toString())} ₽", fontWeight = FontWeight.SemiBold)
                            }
                            if (minimums.isEmpty()) {
                                val reason = when {
                                    result.optBoolean("minimum_price_excluded") -> "товар исключён из расчёта"
                                    !result.isNull("minimum_price_warning") -> result.getString("minimum_price_warning")
                                    else -> "недостаточно данных"
                                }
                                Text("Минимальная цена: $reason")
                            }
                        }
                        for (i in 0 until found.length()) {
                            val order = found.getJSONObject(i)
                            val timezone = result.getString("timezone")
                            ShipmentButton(order, timezone) { openOrder(order, timezone) }
                        }
                    }
            }
        }
        return
    }
    fun individualTarget(id: String): Long? = if (targetValues.has(id)) runCatching { targetValues.getLong(id) }.getOrNull() else null
    fun saveIndividual(id: String, value: Long?) {
        val updated = JSONObject(targetValues.toString())
        if (value == null) updated.remove(id) else updated.put(id, value)
        individualTargets = updated.toString()
        preferences.edit().putString("targets:$server", individualTargets).apply()
        targetEditId = null
    }
    val groups = rows.filter { it.name.contains(query, true) || it.offer.contains(query, true) }
        .groupBy { ProfitGroup.forProfit(it.profit) }
    reportUiState.SaveableStateProvider("report") {
        Scaffold(bottomBar = { Text("© ESI.Company · ${BuildConfig.VERSION_NAME}", Modifier.navigationBarsPadding().padding(12.dp)) }) { padding ->
            Box(Modifier.fillMaxSize().padding(padding)) {
            LazyColumn(state = reportListState, modifier = Modifier.fillMaxSize(), contentPadding = PaddingValues(20.dp), verticalArrangement = Arrangement.spacedBy(12.dp)) {
                item {
                    TextButton(onClick = onBack) { Text("← План поставок") }
                    Text("Рентабельность", style = MaterialTheme.typography.headlineMedium, fontWeight = FontWeight.Bold)
                    report?.optString("minimum_price_warning")?.takeIf { it.isNotBlank() && it != "null" }?.let { Text(it) }
                    listOf(listOf("7", "30", "90")).forEach { periods ->
                        Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                            periods.forEach { days ->
                                OutlinedButton(onClick = { model.days(days) }, enabled = !state.loading && !state.saving) { Text("$days дней") }
                            }
                        }
                    }
                    OutlinedTextField(state.daysInput, model::days, label = { Text("Период, дней") },
                        keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Number), singleLine = true,
                        enabled = !state.loading && !state.saving, modifier = Modifier.fillMaxWidth().padding(top = 8.dp),
                        isError = state.daysInput.isNotEmpty() && state.daysInput.toIntOrNull() !in 1..365)
                    OutlinedButton(onClick = { showCalendar = true }, enabled = !state.loading && !state.saving,
                        modifier = Modifier.fillMaxWidth()) { Text("Календарь · ${state.from} — ${state.to}") }
                    if (!state.valid) Text("Выберите от 1 до 365 дней, не позднее сегодня", color = MaterialTheme.colorScheme.error)
                    Button(onClick = { model.refresh() }, enabled = state.valid && !state.loading && !state.saving && server.isNotBlank(), modifier = Modifier.fillMaxWidth().padding(top = 8.dp)) {
                        Text(if (state.loading) "Получаем заказы и начисления…" else "Обновить")
                    }
                    TextButton(onClick = { showReportOptions = !showReportOptions }) {
                        Text(if (showReportOptions) "Скрыть настройки" else "Настройки отчёта")
                    }
                    if (showReportOptions) {
                        OutlinedTextField(targetProfit, {
                            if (isWholeRublesInput(it)) {
                                targetProfit = it
                                wholeRublesCents(it)?.let { amount ->
                                    targetCents = amount
                                    preferences.edit().putString("target", it).apply()
                                }
                            }
                        }, label = { Text("Желаемая прибыль на штуку, ₽") }, singleLine = true,
                            keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Number),
                            isError = wholeRublesCents(targetProfit) == null, modifier = Modifier.fillMaxWidth())
                        Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                            TextButton(onClick = {
                                val today = LocalDate.now(java.time.ZoneId.of("Europe/Moscow"))
                                model.dates(today.withDayOfMonth(1).toString(), today.toString())
                            }, enabled = !state.loading && !state.saving) { Text("Текущий месяц") }
                            TextButton(onClick = {
                                val last = LocalDate.now(java.time.ZoneId.of("Europe/Moscow")).withDayOfMonth(1).minusDays(1)
                                model.dates(last.withDayOfMonth(1).toString(), last.toString())
                            }, enabled = !state.loading && !state.saving) { Text("Прошлый месяц") }
                        }
                        OutlinedButton(onClick = { model.refresh(true) },
                            enabled = state.valid && !state.loading && !state.saving) { Text("Полная сверка") }
                    }
                    if (state.loading) {
                        LinearProgressIndicator(Modifier.fillMaxWidth())
                        Text(state.progress, style = MaterialTheme.typography.bodySmall)
                    }
                    state.error?.let { Text(it, color = MaterialTheme.colorScheme.error) }
                    if (report != null) {
                        if (report.optString("accounting_basis") != "order_cash_v2") Text("Сохранён отчёт с другим принципом расчёта. Нажмите «Обновить».", color = MaterialTheme.colorScheme.error)
                        Text("Отчёт: ${report.getString("date_from")} — ${report.getString("date_to")}")
                        Text("Загружено: ${report.getString("fetched_at")}", style = MaterialTheme.typography.bodySmall)
                        if (state.cached || report.optBoolean("stale")) Text("Показан сохранённый отчёт. Свежесть данных не подтверждена.", color = MaterialTheme.colorScheme.error)
                        if (!report.isNull("warning")) Text(report.getString("warning"), style = MaterialTheme.typography.bodySmall)
                        val expensesComplete = report.optBoolean("expenses_complete")
                        Card(Modifier.fillMaxWidth().padding(vertical = 8.dp),
                            colors = CardDefaults.cardColors(containerColor = Color(0xFF1755E8),
                                contentColor = Color.White)) {
                            Column(Modifier.padding(16.dp)) {
                                Text("Заработано за период", style = MaterialTheme.typography.titleMedium)
                                Text(if (expensesComplete) currency(totalProfit(rows, report.getLong("unbound_expenses_cents") - allocated)) else "Не рассчитано",
                                    style = MaterialTheme.typography.headlineMedium, fontWeight = FontWeight.Bold)
                            }
                        }
                        Card(Modifier.fillMaxWidth().padding(bottom = 8.dp)) {
                            Column(Modifier.padding(16.dp), verticalArrangement = Arrangement.spacedBy(5.dp)) {
                                if (report.optBoolean("expenses_complete")) {
                                    Text("Прибыль товаров: ${currency(totalProfit(rows))}")
                                    Text("Уже учтено в карточках: ${currency(allocated)}")
                                    Text("Корректировка до фактических расходов: ${currency(allocated - report.getLong("unbound_expenses_cents"))}")
                                    Text("Общие расходы Ozon за период: ${currency(-report.getLong("unbound_expenses_cents"))}", fontWeight = FontWeight.SemiBold)
                                    val expenses = report.getJSONArray("unbound_expenses")
                                    for (index in 0 until expenses.length()) {
                                        val expense = expenses.getJSONObject(index)
                                        Text("${expense.getString("name")}: ${currency(expense.getLong("amount_cents"))}", style = MaterialTheme.typography.bodySmall)
                                    }
                                    report.optJSONArray("manual_expenses")?.let { pending ->
                                        var expandedExpenses by rememberSaveable { mutableStateOf(false) }
                                        if (pending.length() > 0) TextButton(onClick = { expandedExpenses = !expandedExpenses }) {
                                            Text("Привязка расходов · ${pending.length()} " + if (expandedExpenses) "▴" else "▾")
                                        }
                                        if (expandedExpenses) for (i in 0 until pending.length()) {
                                            val item = pending.getJSONObject(i)
                                            val id = item.getString("accrual_id")
                                            var choose by remember(id) { mutableStateOf(false) }
                                            Text("${item.getString("day")} · ${item.getString("name")} · ${currency(item.getLong("amount_cents"))}")
                                            Box {
                                                OutlinedButton(onClick = { choose = true }, enabled = !state.loading && !state.saving) {
                                                    Text(rows.find { it.id == item.optString("product_id") }?.name ?: "Выбрать товар")
                                                }
                                                DropdownMenu(expanded = choose, onDismissRequest = { choose = false }) {
                                                    DropdownMenuItem(text = { Text("Оставить общим") },
                                                        onClick = { choose = false; model.assignExpense(id, "") })
                                                    rows.forEach { product ->
                                                        DropdownMenuItem(text = { Text(product.name) },
                                                            onClick = { choose = false; model.assignExpense(id, product.id) })
                                                    }
                                                }
                                            }
                                        }
                                    }
                                } else {
                                    Text("Общие расходы ещё не загружены и не вычтены. Нажмите «Обновить».", color = MaterialTheme.colorScheme.error)
                                }
                                Text("Прибыль только по товарам с указанной себестоимостью. Учтено: ${rows.count { it.cost != null }} из ${rows.size}. Без себестоимости: ${rows.count { it.cost == null }}. Налоги и внешние расходы не включены.",
                                    style = MaterialTheme.typography.bodySmall)
                            }
                        }
                        OutlinedTextField(query, { query = it }, label = { Text("Название или артикул") }, modifier = Modifier.fillMaxWidth())
                    } else if (!state.loading) Text("Выберите период и нажмите «Обновить». Себестоимость общая для всех пользователей.")
                }
                ProfitGroup.entries.forEach { group ->
                    val groupedRows = groups[group].orEmpty()
                    val collapsed = group.name in collapsedGroups
                    if (groupedRows.isNotEmpty()) {
                        item(key = "profit-group:${group.name}") {
                            TextButton(onClick = {
                                collapsedGroups = ArrayList(if (collapsed) collapsedGroups - group.name else collapsedGroups + group.name)
                            }, modifier = Modifier.fillMaxWidth()) {
                                Text("${group.label} · ${formatQuantity(groupedRows.size.toLong())} ${if (collapsed) "▸" else "▾"}",
                                    color = group.textColor, style = MaterialTheme.typography.titleMedium,
                                    fontWeight = FontWeight.Bold)
                            }
                        }
                    }
                    items(if (collapsed) emptyList() else groupedRows, key = { it.id }) { row ->
                        val expanded = expandedProduct == row.id
                        Card(
                            modifier = Modifier.fillMaxWidth().padding(bottom = if (expanded) 8.dp else 0.dp),
                            shape = RoundedCornerShape(16.dp),
                            border = BorderStroke(if (expanded) 2.dp else 1.dp,
                                if (expanded) Color(0xFF5277BB) else Color(0xFFBEC6D5)),
                            colors = CardDefaults.cardColors(
                                containerColor = if (expanded) Color(0xFFE1EBFF) else group.tint),
                        ) {
                            Column(Modifier.padding(16.dp), verticalArrangement = Arrangement.spacedBy(5.dp)) {
                                TextButton(onClick = { expandedProduct = if (expanded) null else row.id }, modifier = Modifier.fillMaxWidth()) {
                                    Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
                                        Column(Modifier.weight(1f)) {
                                            Text(row.name, fontWeight = FontWeight.Bold)
                                            Text(row.offer, style = MaterialTheme.typography.bodySmall)
                                        }
                                        Text(row.profit?.let { (if (it > 0) "+" else "") + currency(it) } ?: "—",
                                            color = group.textColor, fontWeight = FontWeight.Bold)
                                    }
                                }
                                if (expanded) {
                                    val chosenTarget = effectiveTarget(targetCents, individualTarget(row.id))
                                    val sourceRows = report?.getJSONArray("rows")
                                    val priceRow = sourceRows?.let { source -> (0 until source.length()).map { source.getJSONObject(it) }.find { it.getString("product_id") == row.id } }
                                    val bases = priceRow?.optJSONArray("minimum_price_bases")
                                    val minimums = if (priceRow?.optBoolean("minimum_price_excluded") == true) emptyList() else
                                        (0 until (bases?.length() ?: 0)).mapNotNull { i ->
                                            val basis = requireNotNull(bases).getJSONObject(i)
                                            minimumPriceRubles(row.cost, chosenTarget, basis)?.let {
                                                "${basis.getString("scheme")} ${groupThousands(it.toString())} ₽"
                                            }
                                        }
                                    Surface(color = Color(0xFFE5EDFF), shape = RoundedCornerShape(10.dp)) {
                                        Row(Modifier.fillMaxWidth().padding(10.dp), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                                            listOf("Прибыль" to (row.profit?.let(::currency) ?: "—"),
                                                "Маржа" to (row.margin ?: "—"),
                                                "Мин. цена" to minimums.joinToString("\n").ifEmpty { "—" }).forEach { (label, value) ->
                                                Column(Modifier.weight(1f)) {
                                                    Text(label, style = MaterialTheme.typography.labelSmall)
                                                    Text(value, fontWeight = FontWeight.Bold)
                                                }
                                            }
                                        }
                                    }
                                    var showFinancialDetails by rememberSaveable { mutableStateOf(false) }
                                    TextButton(onClick = { showFinancialDetails = !showFinancialDetails }) {
                                        Text(if (showFinancialDetails) "Скрыть показатели" else "Продажи и удержания")
                                    }
                                    if (showFinancialDetails) {
                                        Text("Заказано: ${formatQuantity(row.ordered.toLong())} · Выкуплено: ${formatQuantity(row.redeemed.toLong())} · Возвращено: ${formatQuantity(row.returned.toLong())}")
                                        Text("Выручка Ozon с учётом возвратов: ${currency(row.revenue)}")
                                        row.buyerPaid?.let { Text("Оплата покупателей с возвратами: ${currency(it)}") }

                                        row.subsidy?.let { Text("Доплаты Ozon с возвратами: ${currency(it)}") }
                                        Text("Удержания Ozon: ${currency(row.fees)}")
                                        if (row.supplied > 0) {
                                            Text("Поставка · ${row.supplied} шт. · ${currency(row.supply)}")
                                            Text("Поставка / шт. · ${currency(row.perUnit)}")
                                            Text("На выкупленные FBO · ${currency(row.soldSupply)}")
                                            row.cost?.let { Text("Себестоимость с поставкой · ${currency(it + row.perUnit)}") }
                                        } else Text("Нет данных о поставках за период", style = MaterialTheme.typography.bodySmall)
                                        if (row.other != 0L) Text("Прочие расходы · ${currency(row.other)}")
                                        Text("Выручка магазина: ${currency(row.revenue - row.fees)}")
                                        Text("Средние удержания на завершённую единицу: ${row.averageFee?.let(::currency) ?: "—"}")
                                    }
                                    var showCost by rememberSaveable { mutableStateOf(false) }
                                    TextButton(onClick = { showCost = !showCost }) { Text("Себестоимость ${if (showCost) "▴" else "▾"}") }
                                    if (showCost) {
                                        TextButton(onClick = { editId = row.id; costText = wholeRublesInput(row.cost) }, enabled = !state.saving && !state.loading) {
                                            Text("Себестоимость: ${row.cost?.let(::currency) ?: "не задана"} · Изменить")
                                        }
                                        Text("Порог стоимости: ${row.costThreshold?.let(::currency) ?: "—"}", fontWeight = FontWeight.SemiBold)
                                        TextButton(onClick = {
                                            targetEditId = row.id
                                            targetText = wholeRublesInput(chosenTarget)
                                        }) {
                                            Text("Желаемая прибыль / шт.: ${chosenTarget?.let(::currency) ?: "—"} · ${if (individualTarget(row.id) != null) "индивидуальная" else "общая"} · Изменить")
                                        }
                                    }
                                    var showOrders by rememberSaveable { mutableStateOf(false) }
                                    val orderItems = priceRow?.optJSONArray("orders")
                                    TextButton(onClick = { showOrders = !showOrders }) { Text("Заказы ${if (showOrders) "▴" else "▾"}") }
                                    if (showOrders) {
                                        TextButton(onClick = {
                                            focusManager.clearFocus()
                                            recentLimit = recentPrefs.getInt("$server|${row.id}", 3).toString()
                                            recentId = row.id
                                        }) { Text("Заказы до периода") }

                                        if (orderItems == null) Text("Обновите отчёт, чтобы загрузить даты заказов.")
                                        else if (orderItems.length() == 0) Text("Заказов за период нет.")
                                        else {
                                            Text("Дата создания · ${report?.optString("timezone", "Europe/Moscow")}", style = MaterialTheme.typography.bodySmall)
                                            for (i in 0 until orderItems.length()) {
                                                val order = orderItems.getJSONObject(i)
                                                val timezone = report?.optString("timezone", "Europe/Moscow") ?: "Europe/Moscow"
                                                ShipmentButton(order, timezone) { openOrder(order, timezone) }
                                            }
                                        }
                                    }
                                    if (showCost) {
                                    if (priceRow?.optBoolean("minimum_price_excluded") == true) {
                                        Text("Минимальная цена: исключено из расчёта")
                                    } else if (bases == null || bases.length() == 0) {
                                        Text("Минимальная цена: Недостаточно данных")
                                    } else for (i in 0 until bases.length()) {
                                        val basis = bases.getJSONObject(i)
                                        val minimum = minimumPriceRubles(row.cost, chosenTarget, basis)
                                        val pending = basis.optLong("pending_units")
                                        if (pending > 0) Text("Без подтверждённой логистики: $pending шт. пропущено",
                                            style = MaterialTheme.typography.bodySmall)
                                        Text("Минимальная цена ${basis.optString("scheme")}: ${minimum?.let { groupThousands(it.toString()) + " ₽" } ?: "Недостаточно данных"}", fontWeight = FontWeight.Bold)
                                        Text("${basis.optLong("units")} успешных шт. · комиссия ${basis.optString("commission_rate").toBigDecimalOrNull()?.multiply(BigDecimal(100))}% · эквайринг ≈ ${basis.optString("acquiring_rate").toBigDecimalOrNull()?.multiply(BigDecimal(100))}%", style = MaterialTheme.typography.bodySmall)
                                    }
                                    }
                                }
                            }
                        }
                    }
                }
            }
            val pinnedItem = reportListState.layoutInfo.visibleItemsInfo.firstOrNull {
                it.offset + it.size > 0
            }
            if (pinnedItem != null && pinnedItem.key == expandedProduct && pinnedItem.offset < -24) {
                rows.find { it.id == expandedProduct }?.let { row ->
                    Surface(color = Color(0xFFD3E2FF), shadowElevation = 3.dp,
                        modifier = Modifier.align(Alignment.TopCenter).fillMaxWidth().padding(horizontal = 20.dp)) {
                        Row(Modifier.padding(horizontal = 14.dp, vertical = 8.dp),
                            verticalAlignment = Alignment.CenterVertically) {
                            Column(Modifier.weight(1f)) {
                                Text(row.name, maxLines = 1, overflow = androidx.compose.ui.text.style.TextOverflow.Ellipsis,
                                    fontWeight = FontWeight.Bold)
                                Text(row.offer, style = MaterialTheme.typography.labelSmall)
                            }
                            TextButton(onClick = { expandedProduct = null }) { Text("Свернуть") }
                        }
                    }
                }
            }
            }
        }
    }
    val targetRow = rows.find { it.id == targetEditId }
    if (targetRow != null) AlertDialog(onDismissRequest = { targetEditId = null },
        title = { Text("Прибыль на штуку") }, text = {
            Column {
                Text(targetRow.name)
                Text("Индивидуальное значение заменяет общее только для этого товара. Сохраняется на этом устройстве.")
                OutlinedTextField(targetText, { if (isWholeRublesInput(it)) targetText = it }, label = { Text("Рубли") },
                    keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Number), singleLine = true,
                    isError = wholeRublesCents(targetText) == null)
                TextButton(onClick = { saveIndividual(targetRow.id, null) }) { Text("Использовать общее значение") }
            }
        }, confirmButton = {
            TextButton(onClick = { wholeRublesCents(targetText)?.let { amount ->
                val previous = individualTarget(targetRow.id)
                saveIndividual(targetRow.id, if (targetText == wholeRublesInput(previous)) previous else amount)
            } }, enabled = wholeRublesCents(targetText) != null) { Text("Сохранить") }
        }, dismissButton = { TextButton(onClick = { targetEditId = null }) { Text("Отмена") } })
    val editRow = rows.find { it.id == editId }
    if (editRow != null) AlertDialog(onDismissRequest = { if (!state.saving) editId = null },
        title = { Text("Себестоимость за единицу") }, text = {
            Column {
                Text(editRow.name)
                Text("Общее значение для всех пользователей и всех периодов. Применяется последняя сохранённая себестоимость.")
                OutlinedTextField(costText, { if (isWholeRublesInput(it)) costText = it }, label = { Text("Рубли") }, keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Number), enabled = !state.saving, isError = wholeRublesCents(costText) == null)
                state.error?.let { Text(it, color = MaterialTheme.colorScheme.error) }
            }
        }, confirmButton = {
            TextButton(onClick = { wholeRublesCents(costText)?.let { amount ->
                if (costText == wholeRublesInput(editRow.cost)) editId = null
                else model.saveCost(editRow.id, amount) { editId = null }
            } }, enabled = wholeRublesCents(costText) != null && !state.saving) { Text(if (state.saving) "Сохраняем…" else "Сохранить для всех") }
        }, dismissButton = { TextButton(onClick = { editId = null }, enabled = !state.saving) { Text("Отмена") } })
}

@Composable
private fun ShipmentButton(order: JSONObject, timezone: String, onClick: () -> Unit) {
    TextButton(onClick = onClick) {
        Column {
            Text("Отправление ${order.getString("posting_number")}")
            val date = order.optString("created_at").takeIf { it != "null" }
            val label = if (order.optString("date_source") == "in_process_at") "В обработке с " else ""
            Text("$label${orderDate(date, timezone)} · ${order.getString("scheme")} · ${groupThousands(order.getLong("quantity").toString())} шт.",
                style = MaterialTheme.typography.bodySmall)
        }
    }
}

@OptIn(ExperimentalMaterial3Api::class)
@Composable
internal fun SalesCalendar(from: String?, to: String?, dismiss: () -> Unit,
    applyRange: (LocalDate, LocalDate) -> Unit) {
    val today = LocalDate.now(java.time.ZoneId.of("Europe/Moscow"))
    val earliest = today.minusDays(364)
    val dayMillis = 86_400_000L
    val selected = rememberDateRangePickerState(
        initialSelectedStartDateMillis = from?.let { LocalDate.parse(it).toEpochDay() * dayMillis },
        initialSelectedEndDateMillis = to?.let { LocalDate.parse(it).toEpochDay() * dayMillis },
        yearRange = earliest.year..today.year,
        selectableDates = object : SelectableDates {
            override fun isSelectableDate(utcTimeMillis: Long): Boolean =
                LocalDate.ofEpochDay(Math.floorDiv(utcTimeMillis, dayMillis)) in earliest..today
        }
    )
    DatePickerDialog(
        onDismissRequest = { dismiss() },
        confirmButton = {
            TextButton(enabled = selected.selectedStartDateMillis != null && selected.selectedEndDateMillis != null,
                onClick = {
                    val start = LocalDate.ofEpochDay(Math.floorDiv(requireNotNull(selected.selectedStartDateMillis), dayMillis))
                    val end = LocalDate.ofEpochDay(Math.floorDiv(requireNotNull(selected.selectedEndDateMillis), dayMillis))
                    applyRange(start, end)
                    dismiss()
                }) { Text("Применить") }
        },
        dismissButton = { TextButton(onClick = { dismiss() }) { Text("Отмена") } }
    ) {
        DateRangePicker(state = selected, title = { Text("Период продаж", Modifier.padding(16.dp)) },
            showModeToggle = false, modifier = Modifier.height(420.dp))
    }
}

package ru.ozonplan.app

import androidx.activity.compose.BackHandler
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.text.input.PasswordVisualTransformation
import androidx.compose.ui.unit.dp
import androidx.compose.ui.window.DialogProperties
import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewmodel.compose.viewModel
import androidx.lifecycle.viewModelScope
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import org.json.JSONObject

private fun JSONObject.amount(key: String): Long? = if (isNull(key)) null else getLong(key)
internal fun wholeRublesInput(value: Long?): String =
    value?.let { ((it + 50) / 100).toString() }.orEmpty()

internal fun isWholeRublesInput(input: String): Boolean =
    input.length <= 10 && input.all { it in '0'..'9' }

internal fun wholeRublesCents(input: String): Long? =
    input.toLongOrNull()?.takeIf { it in 0..1_000_000_000L }?.times(100)

private enum class PriceField(val key: String, val label: String) {
    PRICE("price_cents", "Предельная цена"),
    OLD("old_price_cents", "Зачёркнутая цена"),
    MIN("min_price_cents", "Ограничение для акций и стратегий"),
    VAT("vat_percent", "Текущая ставка НДС"),
    COST("ozon_cost_cents", "Себестоимость в Ozon"),
    DECLARED("declared_price_cents", "Объявленная стоимость");

    fun input(value: Long?): String =
        if (this == VAT) value?.toString().orEmpty() else wholeRublesInput(value)

    fun display(value: Long?): String = when {
        value == null -> "—"
        this != VAT -> currency(value)
        value == 0L -> "Не облагается"
        else -> "$value%"
    }
}

private data class PriceEdit(val expected: Long?, val value: Long)

internal enum class PriceSubmission { SENDING, VERIFIED, PENDING, FAILED }

internal class PricesViewModel : ViewModel() {
    var response by mutableStateOf<JSONObject?>(null)
        private set
    var busy by mutableStateOf(false)
        private set
    var message by mutableStateOf("")
        private set

    var submission by mutableStateOf<PriceSubmission?>(null)
        private set

    fun resetSubmission() {
        if (!busy) submission = null
    }

    fun load(server: String) = request("Не удалось загрузить цены") {
        response = withContext(Dispatchers.IO) {
            JSONObject(serverRequest(server, "/api/v1/prices"))
        }
    }

    fun changePrice(server: String, productId: String, changes: JSONObject, ownerCode: String?) =
        request("Не удалось подтвердить изменение. Обновите список.", onError = {
            submission = PriceSubmission.FAILED
        }) {
            submission = PriceSubmission.SENDING
            val body = changes.put("product_id", productId)
            val result = withContext(Dispatchers.IO) {
                JSONObject(serverRequest(server, "/api/v1/prices", ownerCode, body))
            }
            val verified = result.optString("status") == "verified"
            if (verified) {
                val fields = result.optJSONObject("fields") ?: JSONObject()
                    .put("price_cents", result.getLong("price_cents"))
                response?.let { previous ->
                    val updated = JSONObject(previous.toString())
                    val rows = updated.getJSONArray("rows")
                    for (index in 0 until rows.length()) {
                        val row = rows.getJSONObject(index)
                        if (row.getString("product_id") == productId) {
                            fields.keys().forEach { field -> row.put(field, fields.get(field)) }
                            if (fields.has("price_cents")) row.put("promo_cents", JSONObject.NULL)
                            break
                        }
                    }
                    response = updated
                }
            }
            submission = if (verified) PriceSubmission.VERIFIED else PriceSubmission.PENDING
            message = if (verified) "Изменения подтверждены Ozon"
                else "Ozon принял изменение. Обновите список, чтобы проверить применение."
        }

    private fun request(errorMessage: String, onError: () -> Unit = {}, action: suspend () -> Unit) {
        if (busy) return
        busy = true
        message = ""
        viewModelScope.launch {
            try {
                action()
            } catch (cancel: CancellationException) {
                throw cancel
            } catch (error: Exception) {
                message = error.message ?: errorMessage
                onError()
            } finally {
                busy = false
            }
        }
    }
}

@Composable
internal fun PricesScreen(server: String, profitabilityReport: String?, back: () -> Unit) {
    val model: PricesViewModel = viewModel(key = "prices:$server")
    BackHandler(onBack = back)
    val preferences = LocalContext.current.getSharedPreferences("minimum-price", 0)
    val overrides = remember(server) {
        runCatching { JSONObject(preferences.getString("targets:$server", "{}") ?: "{}") }.getOrElse { JSONObject() }
    }
    val global = costCents(preferences.getString("target", "200") ?: "200")
    val response = model.response
    val ownerCodeRequired = response?.optBoolean("owner_code_required", true) ?: true
    val busy = model.busy
    val message = model.message
    val submission = model.submission
    var openProduct by rememberSaveable(server) { mutableStateOf<String?>(null) }
    var editing by rememberSaveable(server) { mutableStateOf(false) }
    var draft by rememberSaveable(server) { mutableStateOf(arrayListOf<String>()) }
    var ownerCode by remember { mutableStateOf("") }
    var confirm by rememberSaveable(server) { mutableStateOf(false) }
    var query by rememberSaveable(server) { mutableStateOf("") }
    var belowOnly by rememberSaveable(server) { mutableStateOf(false) }
    val localReport = remember(profitabilityReport) {
        profitabilityReport?.let { JSONObject(it) }
    }
    val profitRows = remember(localReport) {
        localReport?.optJSONArray("rows")?.let { rows ->
            (0 until rows.length()).map(rows::getJSONObject).associateBy { it.getString("product_id") }
        }.orEmpty()
    }
    val recentPreferences = LocalContext.current.getSharedPreferences("profitability-recent", 0)
    fun historicalBases(id: String): org.json.JSONArray? = recentPreferences.getString("basis:$server|$id", null)
        ?.let { runCatching { org.json.JSONArray(it) }.getOrNull() }

    fun minima(row: JSONObject): List<Pair<String, Long>> {
        val id = row.getString("product_id")
        val source = profitRows[id] ?: row
        if (source.optBoolean("minimum_price_excluded")) return emptyList()
        val target = effectiveTarget(global, overrides.amount(id))
        val cost = source.amount("cost_cents")
        fun calculated(bases: org.json.JSONArray?): List<Pair<String, Long>> =
            (0 until (bases?.length() ?: 0)).mapNotNull { index ->
                val basis = requireNotNull(bases).getJSONObject(index)
                if (source.has("supply_units") && basis.optString("scheme") == "FBO") {
                    basis.put("overhead_units", source.optLong("supply_units").coerceAtLeast(1L))
                    basis.put("overhead_cents", source.optLong("supply_cents"))
                }
                minimumPriceRubles(cost, target, basis)?.let { basis.getString("scheme") to it }
            }
        val historical = calculated(historicalBases(id))
        return (historical + calculated(source.optJSONArray("minimum_price_bases"))).distinctBy { it.first }
    }
    val catalog = response?.optJSONArray("rows")?.let { array ->
        (0 until array.length()).map(array::getJSONObject)
    }.orEmpty()
    val rows = catalog.filter { row ->
        val searchable = row.optString("name") + " " + row.optString("offer_id")
        val price = row.amount("promo_cents") ?: row.amount("price_cents")
        searchable.contains(query, true) &&
            (!belowOnly || price != null && minima(row).any { price < it.second * 100 })
    }
    Scaffold { padding ->
        LazyColumn(Modifier.fillMaxSize().padding(padding), contentPadding = PaddingValues(16.dp),
            verticalArrangement = Arrangement.spacedBy(12.dp)) {
            item {
                TextButton(onClick = back) { Text("← План поставок") }
                Text("Цены", style = MaterialTheme.typography.headlineMedium)
                Button(onClick = { model.load(server) }, enabled = !busy) { Text("Обновить цены") }
                if (busy) LinearProgressIndicator(Modifier.fillMaxWidth())
                if (message.isNotEmpty()) Text(message)
                response?.let {
                    if (!it.optBoolean("write_enabled")) Text("Изменение цен ещё не настроено на сервере")
                    if (localReport != null) {
                        Text("Минимум по отчёту «Рентабельность» · ${localReport.optString("date_from")} — ${localReport.optString("date_to")}")
                    } else if (!it.isNull("basis_at")) {
                        Text("Минимум по отчёту сервера от ${it.getString("basis_at").take(10)}")
                    }
                    OutlinedTextField(query, { query = it }, label = { Text("Название или артикул") }, singleLine = true)
                    Row {
                        Checkbox(belowOnly, { belowOnly = it })
                        Text("Ниже расчётного минимума", Modifier.padding(top = 12.dp))
                    }
                }
            }
            items(rows, key = { it.getString("product_id") }) { row ->
                Card(Modifier.fillMaxWidth()) {
                    Column(Modifier.padding(12.dp)) {
                        Text(row.optString("name"), fontWeight = FontWeight.SemiBold)
                        Text(row.optString("offer_id"), style = MaterialTheme.typography.bodySmall)
                        val current = row.amount("price_cents")
                        val promo = row.amount("promo_cents")
                        val price = promo ?: current
                        val minimum = minima(row).maxOfOrNull { it.second * 100 }
                        val shortfall = if (price != null && minimum != null) minimum - price else null
                        Text(current?.let(::currency) ?: "Цена недоступна", style = MaterialTheme.typography.titleLarge)
                        if (promo != null && promo != current) Text("С учётом акции: ${currency(promo)}")
                        minimum?.let { Text("Минимальная цена: ${currency(it)}") }
                        Text(when {
                            shortfall == null -> "Минимум пока не рассчитан"
                            shortfall > 0 -> "До минимума не хватает ${currency(shortfall)}"
                            else -> "В пределах цели"
                        }, color = if (shortfall != null && shortfall > 0) MaterialTheme.colorScheme.error
                            else MaterialTheme.colorScheme.onSurfaceVariant)
                        TextButton(onClick = {
                            model.resetSubmission()
                            openProduct = row.getString("product_id")
                        }) { Text("Подробнее") }
                    }
                }
            }
        }
    }
    catalog.firstOrNull { it.getString("product_id") == openProduct }?.let { row ->
        val formAvailable = response?.optBoolean("price_form") == true
        val fields = if (formAvailable) PriceField.entries else listOf(PriceField.PRICE)
        val current = row.amount(PriceField.PRICE.key)
        val minimums = minima(row)
        val canWrite = current != null && response?.optBoolean("write_enabled") == true
        val changes = fields.mapNotNull { field ->
            val original = row.amount(field.key)
            val entry = draft.getOrNull(field.ordinal)
            val value = if (field == PriceField.VAT) entry?.toLongOrNull() else entry?.let(::wholeRublesCents)
            val initial = field.input(original).toLongOrNull()
            val entered = entry?.toLongOrNull()
            if (value == null || entered == initial) null else field to PriceEdit(original, value)
        }
        val invalid = editing && fields.any { field ->
            val value = draft.getOrNull(field.ordinal).orEmpty()
            when {
                value.isBlank() -> field == PriceField.PRICE || row.amount(field.key) != null
                field == PriceField.VAT -> value.toLongOrNull() !in listOf(0L, 5L, 7L, 10L, 20L, 22L)
                else -> {
                    val amount = wholeRublesCents(value)
                    amount == null || (amount == 0L && value != field.input(row.amount(field.key)) &&
                        field in listOf(PriceField.PRICE, PriceField.DECLARED))
                }
            }
        }
        fun updateDraft(field: PriceField, value: String) {
            draft = ArrayList(draft).apply { set(field.ordinal, value) }
        }
        fun close() {
            openProduct = null
            editing = false
            draft = arrayListOf()
            ownerCode = ""
            confirm = false
            model.resetSubmission()
        }
        val finished = submission == PriceSubmission.VERIFIED || submission == PriceSubmission.PENDING
        AlertDialog(
            onDismissRequest = { if (!confirm && !busy) close() },
            properties = DialogProperties(dismissOnClickOutside = false, dismissOnBackPress = !confirm && !busy),
            title = {
                Text(when (submission) {
                    PriceSubmission.SENDING -> "Отправляем изменения"
                    PriceSubmission.VERIFIED -> "Изменения сохранены"
                    PriceSubmission.PENDING -> "Запрос принят Ozon"
                    PriceSubmission.FAILED -> "Изменение не подтверждено"
                    null -> if (confirm) "Отправить изменения в Ozon?" else row.optString("name")
                })
            },
            text = {
                Column(Modifier.verticalScroll(rememberScrollState()),
                    verticalArrangement = Arrangement.spacedBy(10.dp)) {
                    when {
                        finished -> Text(message)
                        confirm -> {
                            Text(row.optString("offer_id"))
                            changes.forEach { (field, edit) ->
                                Text("${field.label}: ${field.display(edit.expected)} → ${field.display(edit.value)}")
                            }
                            if (submission == PriceSubmission.SENDING) LinearProgressIndicator(Modifier.fillMaxWidth())
                            if (submission == PriceSubmission.FAILED) Text(message, color = MaterialTheme.colorScheme.error)
                            if (ownerCodeRequired && submission == null) {
                                OutlinedTextField(ownerCode, { ownerCode = it }, label = { Text("Код владельца") },
                                    singleLine = true, enabled = !busy, visualTransformation = PasswordVisualTransformation())
                            }
                        }
                        else -> {
                            Text(row.optString("offer_id"))
                            Text(if (historicalBases(row.getString("product_id")) != null) "Минимум с учётом заказов до периода" else "Минимум из «Рентабельности»", fontWeight = FontWeight.SemiBold)
                            if (minimums.isEmpty()) Text("Недостаточно данных для расчёта")
                            minimums.forEach { (scheme, amount) ->
                                Text("$scheme · ${currency(amount * 100)}")
                            }
                            if (editing) minimums.maxOfOrNull { it.second }?.let { amount ->
                                TextButton(onClick = { updateDraft(PriceField.PRICE, amount.toString()) }) {
                                    Text("Подставить минимум в предельную цену")
                                }
                            }
                            fields.forEach { field ->
                                val stored = row.amount(field.key)
                                if (!editing) {
                                    Text("${field.label}: ${field.display(stored)}")
                                } else if (field == PriceField.VAT) {
                                    var optionsOpen by remember { mutableStateOf(false) }
                                    Box {
                                        OutlinedButton(onClick = { optionsOpen = true }) {
                                            Text("НДС · ${field.display(draft[field.ordinal].toLongOrNull())} ▾")
                                        }
                                        DropdownMenu(expanded = optionsOpen, onDismissRequest = { optionsOpen = false }) {
                                            listOf(0L, 5L, 7L, 10L, 20L, 22L).forEach { rate ->
                                                DropdownMenuItem(text = { Text(field.display(rate)) }, onClick = {
                                                    updateDraft(field, rate.toString())
                                                    optionsOpen = false
                                                })
                                            }
                                        }
                                    }
                                } else {
                                    OutlinedTextField(draft[field.ordinal], { value ->
                                        if (isWholeRublesInput(value)) updateDraft(field, value)
                                    },
                                        modifier = Modifier.fillMaxWidth(), label = { Text("${field.label}, ₽") },
                                        singleLine = true, keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Number),
                                        supportingText = if (field == PriceField.DECLARED) {
                                            { Text("Для возмещения. Допустимое значение проверяет Ozon.") }
                                        } else null)
                                }
                            }
                            if (editing && invalid) Text("Проверьте введённые суммы",
                                color = MaterialTheme.colorScheme.error)
                        }
                    }
                }
            },
            confirmButton = {
                if (submission == PriceSubmission.FAILED) {
                    TextButton(onClick = {
                        model.resetSubmission()
                        confirm = false
                    }) { Text("Вернуться к вводу") }
                } else if (canWrite && !finished) {
                    TextButton(
                        enabled = !busy && (!editing ||
                            !invalid && changes.isNotEmpty() && (!confirm || !ownerCodeRequired || ownerCode.isNotBlank())),
                        onClick = {
                            when {
                                !editing -> {
                                    draft = ArrayList(PriceField.entries.map { field ->
                                        field.input(row.amount(field.key))
                                    })
                                    editing = true
                                }
                                !confirm -> confirm = true
                                else -> {
                                    val payload = if (formAvailable) {
                                        val edits = JSONObject()
                                        changes.forEach { (field, edit) -> edits.put(field.key, JSONObject()
                                            .put("expected", edit.expected ?: JSONObject.NULL).put("value", edit.value)) }
                                        JSONObject().put("fields", edits)
                                    } else {
                                        val edit = changes.single().second
                                        JSONObject().put("expected_cents", edit.expected).put("price_cents", edit.value)
                                    }
                                    model.changePrice(server, row.getString("product_id"), payload,
                                        ownerCode.trim().takeIf { ownerCodeRequired })
                                    ownerCode = ""
                                }
                            }
                        }
                    ) {
                        Text(when {
                            !editing -> "Изменить цены"
                            confirm -> "Отправить в Ozon"
                            else -> "Проверить изменения"
                        })
                    }
                }
            },
            dismissButton = {
                TextButton(enabled = !busy, onClick = { close() }) { Text(if (editing && submission == null) "Отмена" else "Закрыть") }
            }
        )
    }
}

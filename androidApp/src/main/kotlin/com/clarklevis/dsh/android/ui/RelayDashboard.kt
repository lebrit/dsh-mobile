package com.clarklevis.dsh.android.ui

import android.content.Context
import android.os.SystemClock
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalUriHandler
import androidx.compose.ui.text.input.PasswordVisualTransformation
import androidx.compose.ui.unit.dp
import com.clarklevis.dsh.android.platform.AndroidGatewayCredentialStore
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import kotlinx.serialization.json.*
import okhttp3.OkHttpClient
import okhttp3.Request
import java.util.Calendar
import java.util.Locale
import java.util.concurrent.TimeUnit

private const val BILLING = "relay.fast:billing"
private const val USAGE = "relay.fast:usage"
private const val ROOT = "https://relay.fast"
private val http = OkHttpClient.Builder().connectTimeout(10, TimeUnit.SECONDS)
    .readTimeout(20, TimeUnit.SECONDS).callTimeout(30, TimeUnit.SECONDS)
    .followRedirects(false).followSslRedirects(false).build()

internal data class RelayBalance(val balance: Double, val used: Double)
internal data class RelayModelSpend(val model: String, val cost: Double, val requests: Int, val input: Long, val output: Long, val cached: Long)
internal data class RelaySpend(val models: List<RelayModelSpend>, val partial: Boolean)

internal fun parseRelayBalance(source: String): RelayBalance {
    val obj = Json.parseToJsonElement(source).jsonObject
    require(obj["error"] == null)
    val balance = obj.getValue("balance_usd").jsonPrimitive.double
    val used = obj.getValue("used_usd").jsonPrimitive.double
    require(balance.isFinite() && used.isFinite() && used >= 0)
    return RelayBalance(balance, used)
}

internal fun parseRelaySpend(source: String, midnight: Long): RelaySpend {
    val obj = Json.parseToJsonElement(source).jsonObject
    require(obj["success"]?.jsonPrimitive?.booleanOrNull == true)
    val rows = obj.getValue("data").jsonArray.map { it.jsonObject }
    val partial = rows.size >= 1000 && rows.minOf { it.getValue("created_at").jsonPrimitive.long } >= midnight
    val today = rows.filter { it.getValue("created_at").jsonPrimitive.long >= midnight && it["type"]?.jsonPrimitive?.intOrNull == 2 }
    val grouped = today.groupBy { it.getValue("model_name").jsonPrimitive.content }
    val models = grouped.map { (name, data) ->
        fun sum(field: String) = data.sumOf { it.getValue(field).jsonPrimitive.long }
        val cache = data.sumOf { row ->
            val other = row["other"]?.jsonPrimitive?.contentOrNull
            if (other.isNullOrBlank()) 0L else runCatching {
                Json.parseToJsonElement(other).jsonObject["cache_tokens"]?.jsonPrimitive?.longOrNull ?: 0L
            }.getOrDefault(0L)
        }
        RelayModelSpend(name, sum("quota") / 500000.0, data.size, sum("prompt_tokens"), sum("completion_tokens"), cache)
    }.sortedByDescending { it.cost }
    return RelaySpend(models, partial)
}

private object RelayLocalCredentials {
    @Volatile private var instance: AndroidGatewayCredentialStore? = null
    fun get(context: Context): AndroidGatewayCredentialStore = instance ?: synchronized(this) {
        instance ?: AndroidGatewayCredentialStore(context.applicationContext, "relay_credentials.preferences_pb", "whaleness_relay_credentials_v1").also { instance = it }
    }
}

private object RelayDashboardCache {
    var balance: RelayBalance? = null
    var spend: RelaySpend? = null
    var at: Long = 0
    fun clear() { balance = null; spend = null; at = 0 }
}

private object RelayRefreshLimit {
    private var last = -60000L
    @Synchronized fun acquire(): Boolean {
        val now = SystemClock.elapsedRealtime()
        if (now - last < 65000L) return false
        last = now
        return true
    }
}

private fun readRelay(path: String, key: String): String {
    require(path == "/v1/billing/crypto-topup/balance" || path == "/api/log/token")
    val request = Request.Builder().url(ROOT + path).header("Authorization", "Bearer " + key)
        .header("Accept", "application/json").get().build()
    http.newCall(request).execute().use { response ->
        check(response.isSuccessful) { "HTTP ${response.code}" }
        val body = requireNotNull(response.body)
        val input = body.byteStream()
        val out = java.io.ByteArrayOutputStream()
        val buffer = ByteArray(8192)
        while (true) {
            val count = input.read(buffer)
            if (count < 0) break
            check(out.size() + count <= 8 * 1024 * 1024) { "Слишком большой ответ" }
            out.write(buffer,0,count)
        }
        return out.toString("UTF-8")
    }
}

private fun midnightSeconds(): Long = Calendar.getInstance().apply {
    set(Calendar.HOUR_OF_DAY, 0); set(Calendar.MINUTE, 0); set(Calendar.SECOND, 0); set(Calendar.MILLISECOND, 0)
}.timeInMillis / 1000L

private fun dollars(value: Double) = String.format(Locale.US, "$%.4f", value)
private fun readableError(error: Throwable): String =
    if (error is IllegalStateException && error.message?.matches(Regex("HTTP [0-9]{3}")) == true)
        error.message ?: "Ошибка HTTP" else "Не удалось получить данные. Проверьте ключ и подключение."

@Composable
internal fun RelayDashboardButton() {
    var visible by remember { mutableStateOf(false) }
    TextButton(onClick = { visible = true }, modifier = Modifier.fillMaxWidth()) {
        Text("Relay.fast · Баланс и расходы")
    }
    if (visible) RelayDashboardDialog { visible = false }
}

@Composable
private fun RelayDashboardDialog(onDismiss: () -> Unit) {
    val context = LocalContext.current
    val uri = LocalUriHandler.current
    val scope = rememberCoroutineScope()
    val storage = remember { RelayLocalCredentials.get(context) }
    var billingSet by remember { mutableStateOf(false) }
    var usageSet by remember { mutableStateOf(false) }
    var billing by remember { mutableStateOf("") }
    var usage by remember { mutableStateOf("") }
    var balance by remember { mutableStateOf<RelayBalance?>(RelayDashboardCache.balance) }
    var spend by remember { mutableStateOf<RelaySpend?>(RelayDashboardCache.spend.takeIf { RelayDashboardCache.at / 1000L >= midnightSeconds() }) }
    var message by remember { mutableStateOf<String?>(null) }
    var busy by remember { mutableStateOf(false) }

    fun refresh() {
        if (busy) return
        if (!RelayRefreshLimit.acquire()) { message = "Повторите через минуту."; return }
        busy = true
        message = null
        scope.launch {
            try {
                val keys = withContext(Dispatchers.IO) { storage.loadToken(BILLING) to storage.loadToken(USAGE) }
                var failures = mutableListOf<String>()
                if (keys.first != null) {
                    try {
                        balance = withContext(Dispatchers.IO) { parseRelayBalance(readRelay("/v1/billing/crypto-topup/balance", keys.first!!)) }
                    } catch (e: CancellationException) { throw e } catch (e: Exception) { failures.add("Баланс: " + readableError(e)) }
                }
                if (keys.second != null) {
                    try {
                        spend = withContext(Dispatchers.IO) { parseRelaySpend(readRelay("/api/log/token", keys.second!!), midnightSeconds()) }
                    } catch (e: CancellationException) { throw e } catch (e: Exception) { failures.add("Расходы: " + readableError(e)) }
                }
                RelayDashboardCache.balance = balance; RelayDashboardCache.spend = spend; if (failures.isEmpty()) RelayDashboardCache.at = System.currentTimeMillis()
                message = if (failures.isEmpty()) "Обновлено" else failures.joinToString("\n")
            } catch (e: CancellationException) { throw e } catch (_: Exception) { message = "Не удалось прочитать сохранённые ключи." }
            finally { busy = false }
        }
    }

    LaunchedEffect(Unit) {
        try {
            val saved = withContext(Dispatchers.IO) { (storage.loadToken(BILLING) != null) to (storage.loadToken(USAGE) != null) }
            billingSet = saved.first; usageSet = saved.second
            if (billingSet || usageSet) refresh()
        } catch (_: Exception) { message = "Не удалось прочитать сохранённые ключи." }
    }

    AlertDialog(
        onDismissRequest = onDismiss,
        title = { Text("Relay.fast") },
        text = {
            Column(Modifier.verticalScroll(rememberScrollState()), verticalArrangement = Arrangement.spacedBy(10.dp)) {
                balance?.let {
                    Text("Баланс: " + dollars(it.balance), style = MaterialTheme.typography.titleLarge)
                    Text("Израсходовано всего: " + dollars(it.used))
                }
                spend?.let { result ->
                    Text("Сегодня по ключу: " + dollars(result.models.sumOf { it.cost }), style = MaterialTheme.typography.titleMedium)
                    Text("Запросов: " + result.models.sumOf { it.requests } + " · токенов: " + (result.models.sumOf { it.input } + result.models.sumOf { it.output }))
                    if (result.partial) Text("Показаны только последние 1000 запросов; итог за сегодня может быть неполным.")
                    for (model in result.models) {
                        HorizontalDivider()
                        Text(model.model, style = MaterialTheme.typography.labelLarge)
                        Text(dollars(model.cost) + " · " + model.requests + " запросов")
                        Text("Вход: " + model.input + " · кэш: " + model.cached + " · выход: " + model.output, style = MaterialTheme.typography.bodySmall)
                    }
                }
                if (balance == null) Text("Для остатка и полного расхода нужен ключ биллинга из Кошелька.")
                if (spend == null) Text("Для статистики по моделям добавьте ключ API, используемый в Harness.")
                OutlinedTextField(billing, { billing = it }, singleLine = true,
                    label = { Text(if (billingSet) "Ключ биллинга сохранён" else "Ключ биллинга rf_topup_…") },
                    visualTransformation = PasswordVisualTransformation(), modifier = Modifier.fillMaxWidth())
                OutlinedTextField(usage, { usage = it }, singleLine = true,
                    label = { Text(if (usageSet) "Ключ API сохранён" else "Ключ API sk-…") },
                    visualTransformation = PasswordVisualTransformation(), modifier = Modifier.fillMaxWidth())
                Text("Ключи хранятся только в защищённом хранилище телефона. Панель выполняет только запросы чтения, не запускает модели и не пополняет баланс.", style = MaterialTheme.typography.bodySmall)
                Button(enabled = !busy && (billing.isNotBlank() || usage.isNotBlank()), onClick = {
                    val b = billing.trim(); val u = usage.trim()
                    if ((b.isNotEmpty() && !b.startsWith("rf_topup_")) || (u.isNotEmpty() && !u.startsWith("sk-"))) {
                        message = "Проверьте тип ключа."
                    } else {
                        busy = true
                        scope.launch {
                            try {
                                withContext(Dispatchers.IO) {
                                    if (b.isNotBlank()) storage.saveToken(BILLING,b)
                                    if (u.isNotBlank()) storage.saveToken(USAGE,u)
                                }
                                if (b.isNotBlank()) billingSet = true
                                if (u.isNotBlank()) usageSet = true
                                RelayDashboardCache.clear(); balance = null; spend = null; billing = ""; usage = ""; message = "Ключи сохранены. Нажмите «Обновить»."
                            } catch (e: CancellationException) { throw e } catch (_: Exception) { message = "Не удалось сохранить ключи." }
                            finally { busy = false }
                        }
                    }
                }) { Text("Сохранить ключи") }
                OutlinedButton(enabled = !busy && (billingSet || usageSet), onClick = { refresh() }) { Text("Обновить") }
                TextButton(onClick = { uri.openUri("https://relay.fast/dashboard/overview") }) { Text("Открыть личный кабинет") }
                TextButton(onClick = { uri.openUri("https://relay.fast/wallet") }) { Text("Кошелёк / создать ключ биллинга") }
                TextButton(enabled = !busy && (billingSet || usageSet), onClick = {
                    busy = true
                    scope.launch {
                        try {
                            withContext(Dispatchers.IO) { storage.deleteToken(BILLING); storage.deleteToken(USAGE) }
                            RelayDashboardCache.clear(); billingSet = false; usageSet = false; balance = null; spend = null; billing = ""; usage = ""; message = "Ключи удалены с телефона."
                        } catch (e: CancellationException) { throw e } catch (_: Exception) { message = "Не удалось удалить ключи." }
                        finally { busy = false }
                    }
                }) { Text("Удалить сохранённые ключи") }
                if (busy) LinearProgressIndicator(Modifier.fillMaxWidth())
                message?.let { Text(it, style = MaterialTheme.typography.bodySmall) }
            }
        },
        confirmButton = { TextButton(onClick = onDismiss) { Text("Закрыть") } }
    )
}

package ru.netstatus.app

import android.Manifest
import android.app.Activity
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.appwidget.AppWidgetManager
import android.appwidget.AppWidgetProvider
import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.net.ConnectivityManager
import android.net.NetworkCapabilities
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.provider.Settings
import android.telephony.TelephonyManager
import android.text.format.DateFormat
import android.view.View
import android.widget.RemoteViews
import android.widget.Toast
import androidx.activity.ComponentActivity
import androidx.activity.enableEdgeToEdge
import androidx.activity.compose.BackHandler
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.compose.setContent
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.Image
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.isSystemInDarkTheme
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.itemsIndexed
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.outlined.List
import androidx.compose.material.icons.filled.ArrowBack
import androidx.compose.material.icons.filled.Check
import androidx.compose.material.icons.filled.Close
import androidx.compose.material.icons.filled.Delete
import androidx.compose.material.icons.filled.Info
import androidx.compose.material.icons.filled.KeyboardArrowDown
import androidx.compose.material.icons.filled.KeyboardArrowUp
import androidx.compose.material.icons.filled.Settings
import androidx.compose.material.icons.outlined.Share
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.focus.onFocusChanged
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.Path
import androidx.compose.ui.graphics.Shape
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalLifecycleOwner
import androidx.compose.ui.platform.LocalUriHandler
import androidx.compose.ui.platform.LocalView
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.text.font.Font
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.core.content.FileProvider
import androidx.core.view.WindowCompat
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.LifecycleEventObserver
import androidx.work.Constraints
import androidx.work.CoroutineWorker
import androidx.work.ExistingPeriodicWorkPolicy
import androidx.work.ExistingWorkPolicy
import androidx.work.NetworkType
import androidx.work.OneTimeWorkRequestBuilder
import androidx.work.PeriodicWorkRequestBuilder
import androidx.work.WorkManager
import androidx.work.WorkerParameters
import kotlinx.coroutines.*
import org.json.JSONArray
import org.json.JSONObject
import java.net.HttpURLConnection
import java.net.URL
import java.util.concurrent.TimeUnit

const val REPO_RELEASES = "https://github.com/dmitrystarosta/WhiteListCheck/releases"
const val RUSTORE_URL = "https://www.rustore.ru/catalog/app/ru.netstatus.app"
const val PLAY_URL = "https://play.google.com/store/apps/details?id=ru.netstatus.app"
const val SITE_URL = "https://belyjspisok.ru/"
const val REPO_URL = "https://github.com/dmitrystarosta/WhiteListCheck"

// ---------- Модель данных ----------

data class Probe(val name: String, val url: String)
data class ProbeResult(val probe: Probe, val ok: Boolean, val ms: Long, val note: String, val checking: Boolean = false)

// THROTTLED добавлен ПОСЛЕДНИМ и дописывается в конец намеренно: вердикты
// хранятся в prefs/журнале по .name (Verdict.valueOf), ordinal нигде не
// сохраняется, поэтому порядок старых значений менять нельзя. THROTTLED —
// это NORMAL по доступности (сайты отвечают), но с near-zero полосой вне
// белого списка; выводится пост-слоем applySpeedSignal, см. ниже. Визуально
// это сиблинг WHITELIST (та же иконка/цвет): троттлинг до нуля — та же
// механика белого списка, только через полосу, а не через блок.
enum class Verdict { NO_INTERNET, WHITELIST, NORMAL, VPN_OR_ABROAD, UNKNOWN, THROTTLED }

// Насколько «свежим» считаем показанный на экране результат. При открытии
// приложения, если результат старше этого, тихо перепроверяем — так экран
// всегда актуален, даже если систему выгрузила фон (по отзыву про убийство фона).
private const val RESUME_FRESH_MS = 2 * 60 * 1000L

// Откуда пришла проверка. label — короткое слово для второй строки «Истории»
// и для колонки «источник» в CSV; экран и выгрузка берут его отсюда, чтобы
// не расходиться. (Тихая пересинхронизация при возврате в приложение в журнал
// не пишется — она не самостоятельная проверка, а обновление карточек.)
enum class CheckSource(val label: String) {
    MANUAL("вручную"), BACKGROUND("фон"), WIDGET("виджет")
}

// Одна запись журнала. ts — момент получения результата (epoch, мс);
// net — тип сети на момент проверки; operator — оператор (только для мобильной,
// иначе пусто).
data class LogEntry(
    val ts: Long,
    val verdict: Verdict,
    val net: String,
    val operator: String,
    val source: CheckSource,
    // Замер полосы (v0.6.2), кбит/с; -1 — замер не проводился/не удался.
    // test — проба вне списка (группа B), ref — эталон (группа A).
    val testKbits: Long = -1L,
    val refKbits: Long = -1L,
    // Медиана пинга групп (мс); -1 — нет данных. Пишется на КАЖДОЙ проверке,
    // включая фон (пинг и так измеряется, стоит бесплатно) — это полевые данные
    // для калибровки порогов троттлинга по задержке.
    val testMs: Long = -1L,
    val refMs: Long = -1L
)

data class ScanState(
    val running: Boolean = false,
    val networkType: String = "",
    // Имя оператора мобильной сети; пусто, если сеть не мобильная или нет SIM.
    val operator: String = "",
    val verdict: Verdict? = null,
    val groupA: List<ProbeResult> = emptyList(), // белый список / всегда доступные
    val groupB: List<ProbeResult> = emptyList(), // обычный интернет вне списка
    val groupC: List<ProbeResult> = emptyList(), // заблокированные (контроль)
    val configSource: String = "встроенный список",
    // Ревизия списков сайтов, под которую собраны текущие карточки. Сверяем её
    // при возврате из «Списков сайтов»: если там что-то изменили, тихо
    // перепроверяем, чтобы правка «действовала сразу».
    val listsRev: Int = 0,
    // Время (мс), когда получен ЭТОТ результат. 0 = экран ещё ничего не показывал.
    // Нужен, чтобы при возврате в приложение отличить свежий внутренний результат
    // от более новой проверки, сделанной снаружи (виджет / фон).
    val checkedAt: Long = 0L,
    // Замер полосы (v0.6.2). Проводится только при base-вердикте NORMAL на
    // мобильной сети. speedChecked=false — замера не было (не тот случай, Wi-Fi,
    // тумблер выключен или нечего мерить). kbits = -1 — замер не удался/неинформативен.
    // ref — эталонная проба (группа A, оператором не режется), test — тестовая
    // (группа B, вне списка). Нужны для подписи «B ~0,1 против A ~140 Мбит/с».
    val speedChecked: Boolean = false,
    val speedRefKbits: Long = -1L,
    val speedTestKbits: Long = -1L,
    val speedRefName: String = "",
    val speedTestName: String = ""
)

// ---------- Конфигурация проб ----------

object ProbeConfig {
    // Базовый список зашит в приложение — работает даже когда сервер конфига недоступен.
    val defaultA = listOf(
        Probe("Яндекс", "https://ya.ru/favicon.ico"),
        Probe("ВКонтакте", "https://vk.com/favicon.ico"),
        Probe("Госуслуги", "https://www.gosuslugi.ru/favicon.ico"),
        Probe("Mail.ru", "https://mail.ru/favicon.ico")
    )
    val defaultB = listOf(
        Probe("Habr", "https://habr.com/favicon.ico"),
        Probe("4PDA", "https://4pda.to/favicon.ico"),
        Probe("Google", "https://www.google.com/favicon.ico"),
        Probe("Википедия", "https://ru.wikipedia.org/favicon.ico")
    )
    val defaultC = listOf(
        Probe("Instagram*", "https://www.instagram.com/favicon.ico"),
        Probe("X (Twitter)", "https://x.com/favicon.ico"),
        Probe("Rutracker", "https://rutracker.org/favicon.ico")
    )

    // URL обновляемого конфига. Разместите JSON на хостинге, который сам входит
    // в белый список, иначе в момент ограничений обновление не скачается.
    const val REMOTE_CONFIG_URL = ""

    // Формат JSON: {"a":[{"name":"...","url":"..."}], "b":[...], "c":[...]}
    fun parse(json: String): Triple<List<Probe>, List<Probe>, List<Probe>>? = try {
        val o = JSONObject(json)
        fun arr(key: String) = o.getJSONArray(key).let { a ->
            (0 until a.length()).map {
                val p = a.getJSONObject(it)
                Probe(p.getString("name"), p.getString("url"))
            }
        }
        Triple(arr("a"), arr("b"), arr("c"))
    } catch (e: Exception) { null }
}

// ---------- Пользовательские списки (хранятся в SharedPreferences) ----------

object ProbeStore {
    private const val PREFS = "netstatus"
    private const val KEY = "custom_lists"
    private const val REV_KEY = "lists_rev"

    // Возвращает пользовательские списки, а если их нет или они повреждены — встроенные.
    fun load(ctx: Context): Triple<List<Probe>, List<Probe>, List<Probe>> {
        val json = ctx.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
            .getString(KEY, null)
            ?: return Triple(ProbeConfig.defaultA, ProbeConfig.defaultB, ProbeConfig.defaultC)
        return ProbeConfig.parse(json)
            ?: Triple(ProbeConfig.defaultA, ProbeConfig.defaultB, ProbeConfig.defaultC)
    }

    fun save(ctx: Context, a: List<Probe>, b: List<Probe>, c: List<Probe>) {
        fun arr(list: List<Probe>) = JSONArray().apply {
            list.forEach { put(JSONObject().put("name", it.name).put("url", it.url)) }
        }
        val json = JSONObject().put("a", arr(a)).put("b", arr(b)).put("c", arr(c)).toString()
        val prefs = ctx.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
        prefs.edit()
            .putString(KEY, json)
            .putInt(REV_KEY, prefs.getInt(REV_KEY, 0) + 1)
            .apply()
    }

    fun reset(ctx: Context) {
        val prefs = ctx.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
        prefs.edit()
            .remove(KEY)
            .putInt(REV_KEY, prefs.getInt(REV_KEY, 0) + 1)
            .apply()
    }

    fun isCustom(ctx: Context): Boolean =
        ctx.getSharedPreferences(PREFS, Context.MODE_PRIVATE).contains(KEY)

    // Счётчик правок списков. Главный экран сверяет его при возврате из
    // «Списков сайтов», чтобы понять, изменились ли списки с последней проверки.
    fun rev(ctx: Context): Int =
        ctx.getSharedPreferences(PREFS, Context.MODE_PRIVATE).getInt(REV_KEY, 0)
}

// ---------- Журнал проверок (лог) ----------

// Хранит итог каждой проверки локально в том же SharedPreferences ("netstatus"),
// отдельным ключом. Формат — JSON-массив, новые записи в конце (при чтении
// переворачиваем — новые сверху). Храним RETENTION_DAYS суток, старое вытесняем
// при каждой записи. Объём невелик: ~100 проверок в сутки × 30 дней — доли
// мегабайта. Отправляется журнал только вручную (кнопкой «Поделиться»).
object CheckLog {
    private const val PREFS = "netstatus"
    private const val KEY = "check_log"
    const val RETENTION_DAYS = 30L
    private const val RETENTION_MS = RETENTION_DAYS * 24L * 60L * 60L * 1000L

    // Добавляет запись и подчищает всё старше RETENTION_DAYS.
    // @Synchronized: фоновый воркёр и виджет-воркёр могут записать одновременно,
    // а read-modify-write массива не атомарен — сериализуем в пределах процесса.
    // Вызов делает блокирующий разбор/сборку JSON — НЕ вызывать из UI-потока
    // (в runScan обёрнуто в Dispatchers.IO; воркёры и так не на Main).
    @Synchronized
    fun append(ctx: Context, e: LogEntry) {
        val prefs = ctx.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
        val arr = try { JSONArray(prefs.getString(KEY, "[]")) } catch (_: Exception) { JSONArray() }
        arr.put(
            JSONObject()
                .put("t", e.ts)
                .put("v", e.verdict.name)
                .put("n", e.net)
                .put("o", e.operator)
                .put("s", e.source.name)
                // Полоса (кбит/с); пишем только при реальном замере, чтобы не
                // раздувать старые записи. -1 при чтении — замера не было.
                .apply { if (e.testKbits >= 0) put("tk", e.testKbits) }
                .apply { if (e.refKbits >= 0) put("rk", e.refKbits) }
                // Пинг-медианы (мс); пишем, когда есть данные.
                .apply { if (e.testMs >= 0) put("tp", e.testMs) }
                .apply { if (e.refMs >= 0) put("rp", e.refMs) }
        )
        val cutoff = System.currentTimeMillis() - RETENTION_MS
        val kept = JSONArray()
        for (i in 0 until arr.length()) {
            val o = arr.optJSONObject(i) ?: continue
            if (o.optLong("t", 0L) >= cutoff) kept.put(o)
        }
        prefs.edit().putString(KEY, kept.toString()).apply()
    }

    // Все записи, новые сверху. Битые записи пропускаем, а не роняем журнал.
    fun load(ctx: Context): List<LogEntry> {
        val prefs = ctx.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
        val arr = try { JSONArray(prefs.getString(KEY, "[]")) } catch (_: Exception) { JSONArray() }
        val out = ArrayList<LogEntry>(arr.length())
        for (i in 0 until arr.length()) {
            val o = arr.optJSONObject(i) ?: continue
            val v = runCatching { Verdict.valueOf(o.getString("v")) }.getOrNull() ?: continue
            val s = runCatching { CheckSource.valueOf(o.getString("s")) }.getOrNull()
                ?: CheckSource.BACKGROUND
            out.add(LogEntry(
                o.optLong("t"), v, o.optString("n"), o.optString("o"), s,
                o.optLong("tk", -1L), o.optLong("rk", -1L),
                o.optLong("tp", -1L), o.optLong("rp", -1L)
            ))
        }
        out.reverse()
        return out
    }

    fun clear(ctx: Context) {
        ctx.getSharedPreferences(PREFS, Context.MODE_PRIVATE).edit().remove(KEY).apply()
    }
}

// Превращает введённый пользователем домен в пробу.
// Принимает «pikabu.ru», «https://pikabu.ru», «pikabu.ru/что-угодно».
// Возвращает null, если строка не похожа на домен.
fun probeFromDomain(input: String): Probe? {
    val d = input.trim().lowercase()
        .removePrefix("https://").removePrefix("http://")
        .removePrefix("www.").substringBefore("/")
    val domainRegex = Regex("^[a-z0-9]([a-z0-9-]*[a-z0-9])?(\\.[a-z0-9]([a-z0-9-]*[a-z0-9])?)+$")
    return if (domainRegex.matches(d)) Probe(d, "https://$d/favicon.ico") else null
}

// ---------- Сетевые проверки ----------

object Scanner {

    // Потолок ожидания одной пробы и всего скана (мс).
    // Зачем нужны: connectTimeout/readTimeout у HttpURLConnection НЕ покрывают
    // разрешение имени (DNS). Если линк есть, а выход наружу лежит (кабель воткнут,
    // но WAN мёртв — типовая ситуация на Android TV), резолвер может висеть
    // неограниченно долго. Блокирующий сокет корутиной не отменяется, поэтому
    // без этих потолков coroutineScope ждал пробы вечно и экран навсегда
    // застревал в «Сканирую…».
    const val PROBE_TIMEOUT_MS = 10_000L
    const val SCAN_TIMEOUT_MS = 25_000L
    const val TIMEOUT_NOTE = "нет ответа (таймаут)"

    // Отдельный scope для блокирующих проб. КРИТИЧНО: он НЕ дочерний тому, кто
    // вызывает check(). Если бы блокирующий withContext(Dispatchers.IO) был
    // ребёнком, withTimeoutOrNull всё равно ждал бы его завершения (структурная
    // конкурентность дожидается детей), и потолок не сработал бы. Здесь же
    // ожидание идёт через await() — обычную отменяемую приостановку, поэтому
    // вызывающий освобождается вовремя, а зависший поток доживает сам по себе
    // и тихо собирается сборщиком мусора. SupervisorJob: исключение брошенной
    // пробы остаётся в её Deferred и никого не роняет.
    private val probeScope = CoroutineScope(SupervisorJob() + Dispatchers.IO)

    // Лёгкий HTTPS-запрос с жёстким потолком времени.
    // public: runScan запускает пробы по одной, чтобы обновлять строки по мере ответа.
    suspend fun check(probe: Probe): ProbeResult {
        val start = System.currentTimeMillis()
        val work = probeScope.async { rawCheck(probe) }
        return withTimeoutOrNull(PROBE_TIMEOUT_MS) { work.await() }
            ?: ProbeResult(probe, false, System.currentTimeMillis() - start, TIMEOUT_NOTE)
    }

    // Сам сетевой запрос. Считаем сайт доступным, если получили любой HTTP-ответ.
    private suspend fun rawCheck(probe: Probe): ProbeResult = withContext(Dispatchers.IO) {
        val start = System.currentTimeMillis()
        try {
            val conn = URL(probe.url).openConnection() as HttpURLConnection
            conn.connectTimeout = 4000
            conn.readTimeout = 4000
            conn.requestMethod = "HEAD"
            conn.instanceFollowRedirects = false
            val code = conn.responseCode
            conn.disconnect()
            ProbeResult(probe, true, System.currentTimeMillis() - start, "HTTP $code")
        } catch (e: Exception) {
            ProbeResult(probe, false, System.currentTimeMillis() - start, humanError(e))
        }
    }

    // Переводим технические исключения на человеческий язык
    private fun humanError(e: Exception): String = when (e) {
        is java.net.UnknownHostException -> "адрес не найден (DNS)"
        is java.net.SocketTimeoutException -> "нет ответа (таймаут)"
        is java.net.ConnectException -> "соединение сброшено"
        is javax.net.ssl.SSLException -> "ошибка шифрования (TLS)"
        else -> e.javaClass.simpleName
    }

    // Групповая проверка для фона и виджета. Время ограничено сверху потолком
    // каждой пробы (PROBE_TIMEOUT_MS) — воркер больше не может зависнуть до
    // 10-минутного лимита WorkManager, как это было при мёртвом выходе в сеть.
    suspend fun scanGroup(probes: List<Probe>): List<ProbeResult> = coroutineScope {
        probes.map { async { check(it) } }.awaitAll()
    }

    fun networkType(context: Context): String {
        val cm = context.getSystemService(Context.CONNECTIVITY_SERVICE) as ConnectivityManager
        val caps = cm.getNetworkCapabilities(cm.activeNetwork) ?: return "нет сети"
        return when {
            // VPN проверяется ПЕРВЫМ: начиная с Android 12 сеть VPN сообщает
            // и свой «нижележащий» транспорт (Wi-Fi или мобильный), поэтому
            // при проверке в другом порядке ветка VPN никогда не сработает.
            caps.hasTransport(NetworkCapabilities.TRANSPORT_VPN) -> "VPN"
            caps.hasTransport(NetworkCapabilities.TRANSPORT_CELLULAR) -> "мобильный интернет"
            caps.hasTransport(NetworkCapabilities.TRANSPORT_WIFI) -> "Wi-Fi"
            caps.hasTransport(NetworkCapabilities.TRANSPORT_ETHERNET) -> "Ethernet (кабель)"
            else -> "другое"
        }
    }

    // Имя оператора мобильной сети (например «Tele2», «МТС»). Не требует
    // опасных разрешений — getNetworkOperatorName() доступен без READ_PHONE_STATE.
    // Возвращает имя ОБСЛУЖИВАЮЩЕЙ сети (учитывает роуминг), а не SIM.
    // ВАЖНО: вызывать только когда реально мобильный интернет — при Wi-Fi
    // со вставленной SIM метод всё равно вернёт оператора, и он ложно вылез бы
    // в чипе. Гейт по типу сети делается на стороне вызова (см. runScan).
    fun operatorName(context: Context): String = try {
        val tm = context.getSystemService(Context.TELEPHONY_SERVICE) as TelephonyManager
        tm.networkOperatorName?.trim().orEmpty()
    } catch (e: Exception) { "" }

    // Вердикт по большинству: один упавший сайт не должен давать ложную тревогу.
    fun verdict(a: List<ProbeResult>, b: List<ProbeResult>, c: List<ProbeResult>): Verdict {
        val aOk = a.count { it.ok } >= (a.size + 1) / 2
        val bOk = b.count { it.ok } >= (b.size + 1) / 2
        val cOk = c.count { it.ok } >= (c.size + 1) / 2
        return when {
            !aOk && !bOk -> Verdict.NO_INTERNET
            aOk && bOk && cOk -> Verdict.VPN_OR_ABROAD // даже заблокированные открылись
            aOk && !bOk -> Verdict.WHITELIST
            aOk && bOk -> Verdict.NORMAL
            else -> Verdict.UNKNOWN
        }
    }

    // ---------- Замер реальной полосы (v0.6.2) ----------
    //
    // Повод: при «белом списке» оператор не блокирует сайты вне списка, а режет
    // их скорость почти до нуля (~128 кбит/с). Лёгкий HEAD-запрос пролезает —
    // verdict() выдаёт NORMAL, хотя интернет вне списка непригоден (замеры Антона:
    // 0,04–0,12 Мбит/с вне списка против 138 Мбит/с на Яндексе). Reachability не
    // отличает «работает» от «задушено до нуля» — нужен замер пропускной способности.
    //
    // Приватность: качаем payload с ТЕХ ЖЕ сайтов групп A/B, что и так пробятся;
    // считаем локально; наружу ничего нового не уходит. Без серверов и GeoIP.

    const val SPEED_BUDGET_MS = 3_000L            // сколько максимум качаем одну пробу
    const val SPEED_CAP_BYTES = 512 * 1024        // и не больше стольки байт (кэп)
    const val SPEED_MIN_SAMPLE_BYTES = 24 * 1024  // меньше на эталоне => замер неинформативен
    const val SPEED_TEST_MAX_KBITS = 500L         // тест на/ниже этого — полоса near-zero
    const val SPEED_REF_MIN_KBITS = 2_000L        // эталон выше этого — сеть явно здорова
    const val SPEED_ASYMMETRY = 6L                // эталон должен быть >= 6x теста

    // Результат замера одной пробы. kbits = -1 — замерить не удалось
    // (ошибка сети или слишком мало байт); такой результат в решение не идёт.
    data class SpeedSample(val name: String, val kbits: Long)

    // Замер полосы одной пробы. КРИТИЧНО (тот же урок, что в check()):
    // блокирующее чтение потока корутиной НЕ отменяется, поэтому идёт в
    // НЕ-дочернем probeScope и ожидается через await() — иначе структурная
    // конкурентность дождалась бы блокирующего ребёнка и потолок не сработал бы.
    suspend fun measureThroughput(probe: Probe): SpeedSample {
        val host = try { URL(probe.url).host } catch (e: Exception) { return SpeedSample(probe.name, -1L) }
        val work = probeScope.async { rawMeasure("https://$host/") }
        // Потолок = бюджет чтения + запас на connect(4с)/first-byte(4с)/DNS,
        // чтобы медленная-но-рабочая линия не обрезалась раньше времени.
        val kbits = withTimeoutOrNull(SPEED_BUDGET_MS + 9_000L) { work.await() } ?: -1L
        return SpeedSample(probe.name, kbits)
    }

    // Сам замер: GET корня сайта, читаем поток не дольше SPEED_BUDGET_MS и не
    // больше SPEED_CAP_BYTES, возвращаем кбит/с (bytes*8/ms == кбит/с). Время
    // считаем от ПЕРВОГО байта: латентность connect/first-byte (её при белом
    // списке тоже раздувает) из полосы исключаем — режут именно устойчивый поток.
    private suspend fun rawMeasure(url: String): Long = withContext(Dispatchers.IO) {
        var conn: HttpURLConnection? = null
        var total = 0L
        var started = 0L
        var hitDeadline = false
        try {
            conn = (URL(url).openConnection() as HttpURLConnection).apply {
                connectTimeout = 4000
                readTimeout = 4000
                requestMethod = "GET"
                instanceFollowRedirects = true  // дойти до реального контента
                // Range — вежливо ограничиваем объём; сервер вправе отдать 200 с
                // полным телом — тогда просто читаем до кэпа и обрываем.
                setRequestProperty("Range", "bytes=0-${SPEED_CAP_BYTES - 1}")
                setRequestProperty("Cache-Control", "no-cache")
                // identity — без gzip: меряем реальные байты по сети, а не
                // распакованный объём (иначе полоса завышалась бы в разы).
                setRequestProperty("Accept-Encoding", "identity")
            }
            conn.connect()
            val input = conn.inputStream
            val buf = ByteArray(16 * 1024)
            val deadline = System.currentTimeMillis() + SPEED_BUDGET_MS
            try {
                while (true) {
                    val n = input.read(buf)
                    if (n < 0) break
                    if (started == 0L) started = System.currentTimeMillis()
                    total += n
                    if (total >= SPEED_CAP_BYTES) break
                    if (System.currentTimeMillis() >= deadline) { hitDeadline = true; break }
                }
            } catch (e: Exception) {
                // Поток оборвался посреди чтения (reset/timeout). Это тоже результат:
                // при жёстком троттлинге вне списка канал рвётся на нескольких КБ
                // (замеры: 200 КБ → обрыв на 5–7 КБ). Сохраняем, сколько успели.
            }
            input.close()
        } catch (e: Exception) {
            // connect/заголовки не удались — ни байта (started останется 0).
        } finally {
            conn?.disconnect()
        }
        val elapsed = (System.currentTimeMillis() - started).coerceAtLeast(1L)
        when {
            started == 0L -> -1L                       // ни байта — провал/недоступен (решает reachability)
            total >= SPEED_MIN_SAMPLE_BYTES -> total * 8L / elapsed   // данных хватает — надёжно
            // Мало байт. Если ВРЕМЯ потрачено (упёрлись в бюджет, либо поток встал/
            // оборвался спустя секунду+) — это near-zero троттлинг, отдаём реальную
            // (низкую) скорость. Если же быстро пришёл EOF — просто короткий ответ,
            // замер неинформативен. Этот случай и ловит самый жёсткий троттлинг,
            // который прежний guard «< MIN_SAMPLE → -1» ошибочно прятал.
            hitDeadline || elapsed >= 1000L -> total * 8L / elapsed
            else -> -1L
        }
    }

    // Выбираем первую ДОСТУПНУЮ пробу каждой группы как цель замера (работает
    // и с пользовательскими списками), меряем ПОСЛЕДОВАТЕЛЬНО: два параллельных
    // потока на мобильной сети делили бы полосу и искажали измерение друг друга.
    // Возвращаем (ref=группа A, test=группа B); нечего мерить => kbits=-1.
    suspend fun measureSpeed(
        aRes: List<ProbeResult>, bRes: List<ProbeResult>
    ): Pair<SpeedSample, SpeedSample> {
        val aProbe = aRes.firstOrNull { it.ok }?.probe
        val bProbe = bRes.firstOrNull { it.ok }?.probe
        if (aProbe == null || bProbe == null) return SpeedSample("", -1L) to SpeedSample("", -1L)
        val ref = measureThroughput(aProbe)
        var test = measureThroughput(bProbe)
        // Внутрисканный best-of: если тест выглядит near-zero, подтверждаем
        // повтором — единичное невезучее чтение не должно поднимать тревогу.
        // Берём ЛУЧШИЙ из двух (консервативно: любой здоровый замер снимает флаг).
        if (test.kbits in 0..SPEED_TEST_MAX_KBITS) {
            val again = measureThroughput(bProbe)
            if (again.kbits > test.kbits) test = again
        }
        return ref to test
    }

    // Пост-слой над reachability-вердиктом: поднимает NORMAL -> THROTTLED только
    // при АСИММЕТРИИ «эталон быстрый, тест near-zero». Любой другой вердикт и любой
    // неинформативный/симметричный замер оставляем как есть. verdict() не трогаем.
    // Защита от ложных срабатываний (слабый сигнал/перегруженная сота): там
    // медленны ОБЕ группы, отношение мало -> не флагуем; если эталон сам медленный
    // (< REF_MIN) — замер неинформативен, тоже не флагуем.
    fun applySpeedSignal(base: Verdict, ref: SpeedSample, test: SpeedSample): Verdict {
        if (base != Verdict.NORMAL) return base
        if (ref.kbits < 0 || test.kbits < 0) return base
        if (ref.kbits < SPEED_REF_MIN_KBITS) return base
        if (test.kbits > SPEED_TEST_MAX_KBITS) return base
        if (test.kbits > 0 && ref.kbits / test.kbits < SPEED_ASYMMETRY) return base
        return Verdict.THROTTLED
    }

    // ---------- Сигнал по пингу (задержке), v0.6.2 ----------
    //
    // Повод: отзыв — «10–20× разница в пинге между белосписковыми и обычными
    // сайтами, а показывает „без ограничений“; при 5000 мс сайтом не пользоваться».
    // Пинг мы УЖЕ меряем (ms у каждой пробы) — сигнал бесплатен по трафику и
    // работает в фоне, в отличие от замера скорости. Признак тот же — АСИММЕТРИЯ:
    // эталон (A) быстрый, тест (B) болезненно медленный. Медленны обе группы —
    // слабый сигнал/сота, не флагуем.
    //
    // Оговорка: наш ms — время лёгкого HEAD, т.е. НИЖНЯЯ оценка реальной задержки
    // (полную страницу по задушенному каналу раздувает сильнее, а при ~5000 мс
    // HEAD вообще отвалится по таймауту в недоступность). Поэтому замер скорости
    // остаётся более точным подтверждением, а пинг — бесплатным фоновым сигналом.
    //
    // Открытые данные (дек 2026): при белых списках скорость вне списка режут до
    // ~14–128 кбит/с, падение в ~17–18×; эти пороги уверенно под это попадают.
    const val LAT_TEST_MIN_MS = 1_500L   // медиана B на/выше — болезненно медленно
    const val LAT_REF_MAX_MS  = 700L     // медиана A на/ниже — эталон здоров
    const val LAT_ASYMMETRY   = 5L       // медиана B >= 5x медианы A
    const val RED_MS          = 1_500L   // порог покраснения «мс» у строки сайта

    fun medianMs(res: List<ProbeResult>): Long {
        val v = res.filter { it.ok }.map { it.ms }.sorted()
        return if (v.isEmpty()) -1L else v[v.size / 2]
    }

    // Пост-слой: поднимает NORMAL -> THROTTLED по асимметрии пинга. Бесплатно по
    // трафику, поэтому применяется ВЕЗДЕ (ручная/виджет/фон). verdict() не трогаем.
    fun applyLatencySignal(base: Verdict, aRes: List<ProbeResult>, bRes: List<ProbeResult>): Verdict {
        if (base != Verdict.NORMAL) return base
        // Нужно хотя бы по 2 живых сайта в группе — иначе медиана ненадёжна.
        if (aRes.count { it.ok } < 2 || bRes.count { it.ok } < 2) return base
        val a = medianMs(aRes); val b = medianMs(bRes)
        if (a < 0 || b < 0) return base
        if (a > LAT_REF_MAX_MS) return base      // эталон сам медленный => слабый сигнал/сота
        if (b < LAT_TEST_MIN_MS) return base     // тест не болезненно медленный
        if (a > 0 && b / a < LAT_ASYMMETRY) return base
        return Verdict.THROTTLED
    }
}

// ---------- Антифлап вердикта (гистерезис) ----------
// Повод: на слабом мобильном сигнале (баг Андрея, TECNO) reachability-пробы
// отваливаются по таймауту, перебивают порог большинства, и вердикт скачет;
// замер скорости на той же слабой сети тоже шумит. Решение — применять новый
// вердикт только после 2 подряд одинаковых. Применяется ТОЛЬКО в фоне
// (CheckWorker): там нет пользователя, флап меняет виджет и шлёт спам-уведомления.
// Ручная проверка и тап по виджету показывают результат СРАЗУ (пользователь сам
// инициировал и видит замеры — может перепроверить).
object Hysteresis {
    private const val PENDING = "pending_verdict"
    private const val PENDING_N = "pending_verdict_n"
    const val NEEDED = 2

    // Возвращает вердикт, который можно показать/сохранить: пока новый вердикт
    // не подтверждён NEEDED раз подряд, держим прежний сохранённый (last_verdict).
    fun settle(prefs: android.content.SharedPreferences, fresh: Verdict): Verdict {
        val last = prefs.getString("last_verdict", null)
            ?.let { runCatching { Verdict.valueOf(it) }.getOrNull() }
        if (fresh == last) {                       // совпал с показываемым — сброс
            prefs.edit().remove(PENDING).remove(PENDING_N).apply()
            return fresh
        }
        val pend = prefs.getString(PENDING, null)
            ?.let { runCatching { Verdict.valueOf(it) }.getOrNull() }
        val n = if (pend == fresh) prefs.getInt(PENDING_N, 0) + 1 else 1
        if (n >= NEEDED) {                         // подтверждён — применяем
            prefs.edit().remove(PENDING).remove(PENDING_N).apply()
            return fresh
        }
        prefs.edit().putString(PENDING, fresh.name).putInt(PENDING_N, n).apply()
        return last ?: fresh                       // держим прежний; нет прежнего — отдаём новый
    }
}

// ---------- Фоновая проверка (WorkManager) ----------

// ---------- Виджет-индикатор на рабочем столе ----------

// Обновляет все размещённые виджеты по данным из SharedPreferences
// (last_verdict + last_check_ts). Вызывается после каждой проверки —
// ручной, фоновой и запущенной тапом по виджету — а также по системному
// расписанию и в onResume приложения.
object StatusWidgetUpdater {

    // Иконка-логотип в цвете последнего вердикта.
    private fun iconFor(verdictName: String?): Int = when (verdictName) {
        Verdict.NORMAL.name -> R.drawable.widget_logo_normal
        Verdict.WHITELIST.name -> R.drawable.widget_logo_whitelist
        // THROTTLED — сиблинг WHITELIST: та же иконка (отдельный drawable не заводим).
        Verdict.THROTTLED.name -> R.drawable.widget_logo_whitelist
        Verdict.VPN_OR_ABROAD.name -> R.drawable.widget_logo_vpn
        Verdict.NO_INTERNET.name -> R.drawable.widget_logo_nonet
        else -> R.drawable.widget_logo_neutral  // не проверялось / UNKNOWN
    }

    // Тап по виджету НЕ открывает приложение, а запускает проверку в фоне
    // (широковещательное сообщение самому себе → StatusWidget.onReceive).
    // Так виджет становится кнопкой «перепроверить», а не дублёром иконки.
    private fun scanPendingIntent(ctx: Context): PendingIntent {
        val intent = Intent(ctx, StatusWidget::class.java)
            .setAction(StatusWidget.ACTION_WIDGET_SCAN)
        return PendingIntent.getBroadcast(
            ctx, 0, intent,
            PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT
        )
    }

    fun update(ctx: Context) {
        val mgr = AppWidgetManager.getInstance(ctx)
        val ids = mgr.getAppWidgetIds(ComponentName(ctx, StatusWidget::class.java))
        if (ids.isEmpty()) return  // виджет не добавлен на стол — нечего обновлять

        val prefs = ctx.getSharedPreferences("netstatus", Context.MODE_PRIVATE)
        val verdictName = prefs.getString("last_verdict", null)
        val ts = prefs.getLong("last_check_ts", 0L)
        val icon = iconFor(verdictName)

        // АБСОЛЮТНОЕ время последней проверки («9:15»), а не «N мин назад».
        // RemoteViews — статический снимок: относительный счётчик сам по себе
        // не «тикает», ему нужно перерисовываться каждую минуту, а MIUI такие
        // фоновые обновления душит (отсюда прежнее вечное «сейчас»).
        // Часы же остаются верны без единого обновления.
        val timeText = when {
            ts == 0L || verdictName == null -> "нажмите"
            else -> DateFormat.format("H:mm", ts).toString()
        }
        // Данные старше часа считаем устаревшими: виджет бледнеет, время
        // подсвечивается янтарным (MIUI мог убить фоновый воркер).
        val ageMin = if (ts == 0L) -1L else (System.currentTimeMillis() - ts) / 60000L
        val stale = ts != 0L && ageMin >= 60

        for (id in ids) {
            val rv = RemoteViews(ctx.packageName, R.layout.widget_status)
            rv.setImageViewResource(R.id.widget_icon, icon)
            rv.setTextViewText(R.id.widget_time, timeText)
            rv.setInt(R.id.widget_icon, "setImageAlpha", if (stale) 130 else 255)
            rv.setTextColor(
                R.id.widget_time,
                if (stale) 0xFFFFD180.toInt() else 0xFFEAD9CF.toInt()
            )
            // Обычное состояние: видно время, спиннер скрыт (на случай, если
            // предыдущий кадр был «идёт проверка»).
            rv.setViewVisibility(R.id.widget_time, View.VISIBLE)
            rv.setViewVisibility(R.id.widget_progress, View.GONE)
            rv.setOnClickPendingIntent(R.id.widget_root, scanPendingIntent(ctx))
            mgr.updateAppWidget(id, rv)
        }
    }

    // Мгновенная обратная связь на тап: вместо подписи времени показываем
    // крутящийся индикатор (штатный ProgressBar анимируется сам). Цвет
    // иконки оставляем прежним (перечитываем вердикт из prefs), чтобы
    // логотип не мигал в нейтральный на время проверки.
    fun showChecking(ctx: Context) {
        val mgr = AppWidgetManager.getInstance(ctx)
        val ids = mgr.getAppWidgetIds(ComponentName(ctx, StatusWidget::class.java))
        if (ids.isEmpty()) return

        val prefs = ctx.getSharedPreferences("netstatus", Context.MODE_PRIVATE)
        val icon = iconFor(prefs.getString("last_verdict", null))

        for (id in ids) {
            val rv = RemoteViews(ctx.packageName, R.layout.widget_status)
            rv.setImageViewResource(R.id.widget_icon, icon)
            rv.setInt(R.id.widget_icon, "setImageAlpha", 255)
            rv.setViewVisibility(R.id.widget_time, View.GONE)
            rv.setViewVisibility(R.id.widget_progress, View.VISIBLE)
            rv.setOnClickPendingIntent(R.id.widget_root, scanPendingIntent(ctx))
            mgr.updateAppWidget(id, rv)
        }
    }
}

// Приёмник системных событий виджета: добавление на стол, периодическое
// обновление по updatePeriodMillis из widget_info.xml, и наш тап-по-виджету
// (ACTION_WIDGET_SCAN) — запуск разовой проверки в фоне.
class StatusWidget : AppWidgetProvider() {
    override fun onUpdate(
        context: Context,
        appWidgetManager: AppWidgetManager,
        appWidgetIds: IntArray
    ) {
        StatusWidgetUpdater.update(context)
    }

    override fun onReceive(context: Context, intent: Intent) {
        super.onReceive(context, intent)  // не ломаем штатную обработку onUpdate/onDeleted
        if (intent.action == ACTION_WIDGET_SCAN) {
            // Сразу показываем крутящийся индикатор, затем запускаем разовый
            // воркер. Без сетевых ограничений (constraint): при отсутствии сети
            // воркер сам быстро вернёт «нет сети», иначе спиннер крутился бы вечно.
            StatusWidgetUpdater.showChecking(context)
            val req = OneTimeWorkRequestBuilder<WidgetScanWorker>().build()
            WorkManager.getInstance(context).enqueueUniqueWork(
                "widgetscan", ExistingWorkPolicy.REPLACE, req
            )
        }
    }

    companion object {
        const val ACTION_WIDGET_SCAN = "ru.netstatus.app.WIDGET_SCAN"
    }
}

// Разовая проверка, запускаемая тапом по виджету. В отличие от фонового
// CheckWorker, НИКОГДА не шлёт уведомление (пользователь и так смотрит
// на виджет) и всегда записывает результат + время и обновляет виджет,
// включая случай «нет сети» (как ручная проверка в приложении).
class WidgetScanWorker(ctx: Context, params: WorkerParameters) : CoroutineWorker(ctx, params) {
    override suspend fun doWork(): Result {
        val ctx = applicationContext
        val prefs = ctx.getSharedPreferences("netstatus", Context.MODE_PRIVATE)
        val net = Scanner.networkType(ctx)

        if (net == "нет сети") {
            val now = System.currentTimeMillis()
            prefs.edit()
                .putString("last_verdict", Verdict.NO_INTERNET.name)
                .putLong("last_check_ts", now)
                .putString("last_net", net)
                .putString("last_operator", "")
                .apply()
            CheckLog.append(ctx, LogEntry(now, Verdict.NO_INTERNET, net, "", CheckSource.WIDGET))
            StatusWidgetUpdater.update(ctx)
            return Result.success()
        }

        val (la, lb, lc) = ProbeStore.load(ctx)
        val a = Scanner.scanGroup(la)
        val b = Scanner.scanGroup(lb)
        val c = Scanner.scanGroup(lc)
        val base = Scanner.verdict(a, b, c)
        // Доп. сигнал скорости — при NORMAL на мобильной сети (см. Scanner). Тап
        // по виджету инициирует пользователь, поэтому гистерезис НЕ применяем —
        // показываем результат сразу (как ручная проверка).
        // Сигнал по пингу — бесплатный, применяем всегда. Скорость — только если
        // пинг не флагнул (тап по виджету инициирует пользователь, гистерезис не нужен).
        val lat = Scanner.applyLatencySignal(base, a, b)
        var ref = Scanner.SpeedSample("", -1L)
        var test = Scanner.SpeedSample("", -1L)
        val verdict = if (lat == Verdict.NORMAL && net == "мобильный интернет") {
            val (r, t) = Scanner.measureSpeed(a, b)
            ref = r; test = t
            Scanner.applySpeedSignal(lat, r, t)
        } else lat
        val operator = if (net == "мобильный интернет") Scanner.operatorName(ctx) else ""
        val now = System.currentTimeMillis()

        prefs.edit()
            .putString("last_verdict", verdict.name)
            .putLong("last_check_ts", now)
            .putString("last_net", net)
            .putString("last_operator", operator)
            .apply()
        CheckLog.append(ctx, LogEntry(
            now, verdict, net, operator, CheckSource.WIDGET, test.kbits, ref.kbits,
            Scanner.medianMs(b), Scanner.medianMs(a)
        ))
        StatusWidgetUpdater.update(ctx)
        return Result.success()
    }
}

class CheckWorker(ctx: Context, params: WorkerParameters) : CoroutineWorker(ctx, params) {
    override suspend fun doWork(): Result {
        val ctx = applicationContext
        val net = Scanner.networkType(ctx)
        if (net == "нет сети") {
            // Офлайн: вердикт/виджет/уведомление НЕ трогаем (как и раньше — чтобы
            // не плодить ложные «нет сети» на пересменке радио при плановом
            // пробуждении), но сам факт проверки пишем в журнал. По нему видно,
            // что воркёр отработал, — в отличие от «дырки», когда его убила система.
            CheckLog.append(
                ctx,
                LogEntry(System.currentTimeMillis(), Verdict.NO_INTERNET, net, "", CheckSource.BACKGROUND)
            )
            return Result.success()
        }
        // Фоновая проверка использует те же списки, что и ручная,
        // включая пользовательские правки.
        val (la, lb, lc) = ProbeStore.load(ctx)
        val a = Scanner.scanGroup(la)
        val b = Scanner.scanGroup(lb)
        val c = Scanner.scanGroup(lc)
        val base = Scanner.verdict(a, b, c)
        val operator = if (net == "мобильный интернет") Scanner.operatorName(ctx) else ""
        val now = System.currentTimeMillis()

        val prefs = ctx.getSharedPreferences("netstatus", Context.MODE_PRIVATE)

        // Фон применяет сигнал по ПИНГУ (бесплатно по трафику) — так троттлинг
        // снова ловится автоматически и шлётся уведомление. Скорость фон НЕ меряет:
        // на мобильной это ~1 МБ на проверку каждые ~15 мин — набегал бы заметный
        // трафик; точный замер скорости остаётся в ручной проверке и по тапу
        // виджета. Гистерезис ниже гасит флап на слабом сигнале.
        val fresh = Scanner.applyLatencySignal(base, a, b)

        // Антифлап: в фоне (без пользователя) меняем сохранённый вердикт и шлём
        // уведомление только после 2 подряд одинаковых — иначе на слабом сигнале
        // вердикт скачет и сыплются уведомления. Пока ново не подтверждено,
        // settle() держит прежний сохранённый вердикт.
        val prev = prefs.getString("last_verdict", null)
        val verdict = Hysteresis.settle(prefs, fresh)
        if (prev != null && prev != verdict.name) {
            notifyChange(ctx, verdict)
        }
        prefs.edit()
            .putString("last_verdict", verdict.name)
            .putLong("last_check_ts", now)
            .putString("last_net", net)
            .putString("last_operator", operator)
            .apply()
        CheckLog.append(ctx, LogEntry(
            now, verdict, net, operator, CheckSource.BACKGROUND,
            testMs = Scanner.medianMs(b), refMs = Scanner.medianMs(a)
        ))
        StatusWidgetUpdater.update(ctx)
        return Result.success()
    }

    private fun notifyChange(ctx: Context, v: Verdict) {
        if (Build.VERSION.SDK_INT >= 33 &&
            ctx.checkSelfPermission(Manifest.permission.POST_NOTIFICATIONS)
            != PackageManager.PERMISSION_GRANTED
        ) return

        val text = when (v) {
            Verdict.WHITELIST -> "Похоже, включён режим белого списка"
            Verdict.THROTTLED -> "Сайты отвечают, но скорость вне белого списка почти нулевая"
            Verdict.NORMAL -> "Ограничения сняты: интернет работает как обычно"
            Verdict.NO_INTERNET -> "Интернет пропал полностью"
            Verdict.VPN_OR_ABROAD -> "Открывается всё подряд: похоже, включён VPN"
            else -> "Режим сети изменился"
        }
        val nm = ctx.getSystemService(Context.NOTIFICATION_SERVICE) as NotificationManager
        nm.createNotificationChannel(
            NotificationChannel("netmode", "Режим сети", NotificationManager.IMPORTANCE_DEFAULT)
        )
        // Открываем приложение ТЕМ ЖЕ intent'ом, что и иконка в лаунчере
        // (ACTION_MAIN/LAUNCHER + флаги RESET_TASK_IF_NEEDED): существующая
        // задача поднимается на передний план без пересоздания — результаты
        // прошлой проверки сохраняются. Прямой Intent(MainActivity) этого
        // не гарантировал и открывал экран в сброшенном виде.
        val launch = ctx.packageManager.getLaunchIntentForPackage(ctx.packageName)
            ?: Intent(ctx, MainActivity::class.java)
        val pi = PendingIntent.getActivity(
            ctx, 0, launch, PendingIntent.FLAG_IMMUTABLE
        )
        val notif = android.app.Notification.Builder(ctx, "netmode")
            .setSmallIcon(R.drawable.ic_launcher)
            .setContentTitle("Белый список?")
            .setContentText(text)
            .setContentIntent(pi)
            .setAutoCancel(true)
            .build()
        nm.notify(1, notif)
    }
}

fun scheduleBackground(ctx: Context) {
    val request = PeriodicWorkRequestBuilder<CheckWorker>(15, TimeUnit.MINUTES)
        .setConstraints(
            Constraints.Builder().setRequiredNetworkType(NetworkType.CONNECTED).build()
        )
        .build()
    WorkManager.getInstance(ctx).enqueueUniquePeriodicWork(
        "netcheck", ExistingPeriodicWorkPolicy.UPDATE, request
    )
}

fun cancelBackground(ctx: Context) {
    WorkManager.getInstance(ctx).cancelUniqueWork("netcheck")
}

// ---------- Тема оформления (v0.4) ----------
// Палитра выведена из фирменной иконки «чебурнет»: тёплые коричневые тона.
// Шрифт — Golos Text (файлы в res/font, лицензия OFL, FONT_LICENSE.txt в корне).

val Golos = FontFamily(
    Font(R.font.golos_text_regular, FontWeight.Normal),
    Font(R.font.golos_text_medium, FontWeight.Medium),
    Font(R.font.golos_text_semibold, FontWeight.SemiBold),
    Font(R.font.golos_text_bold, FontWeight.Bold)
)

private fun golosTypography(): Typography {
    val b = Typography()
    return Typography(
        displayLarge = b.displayLarge.copy(fontFamily = Golos),
        displayMedium = b.displayMedium.copy(fontFamily = Golos),
        displaySmall = b.displaySmall.copy(fontFamily = Golos),
        headlineLarge = b.headlineLarge.copy(fontFamily = Golos),
        headlineMedium = b.headlineMedium.copy(fontFamily = Golos),
        headlineSmall = b.headlineSmall.copy(fontFamily = Golos),
        titleLarge = b.titleLarge.copy(fontFamily = Golos),
        titleMedium = b.titleMedium.copy(fontFamily = Golos),
        titleSmall = b.titleSmall.copy(fontFamily = Golos),
        bodyLarge = b.bodyLarge.copy(fontFamily = Golos),
        bodyMedium = b.bodyMedium.copy(fontFamily = Golos),
        bodySmall = b.bodySmall.copy(fontFamily = Golos),
        labelLarge = b.labelLarge.copy(fontFamily = Golos),
        labelMedium = b.labelMedium.copy(fontFamily = Golos),
        labelSmall = b.labelSmall.copy(fontFamily = Golos)
    )
}

private val LightColors = lightColorScheme(
    primary = Color(0xFF6D4C41),
    onPrimary = Color(0xFFFFFFFF),
    primaryContainer = Color(0xFFFFDBCB),
    onPrimaryContainer = Color(0xFF33150A),
    secondary = Color(0xFF77574A),
    onSecondary = Color(0xFFFFFFFF),
    background = Color(0xFFFFF8F5),
    onBackground = Color(0xFF221A16),
    surface = Color(0xFFFFF8F5),
    onSurface = Color(0xFF221A16),
    surfaceVariant = Color(0xFFF4E4DC),
    onSurfaceVariant = Color(0xFF52443C),
    outline = Color(0xFF85736B)
)

private val DarkColors = darkColorScheme(
    primary = Color(0xFFE8BBA4),
    onPrimary = Color(0xFF44291B),
    primaryContainer = Color(0xFF5D4037),
    onPrimaryContainer = Color(0xFFFFDBCB),
    secondary = Color(0xFFE7BDAD),
    onSecondary = Color(0xFF44291E),
    background = Color(0xFF1A120E),
    onBackground = Color(0xFFF0DFD7),
    surface = Color(0xFF1A120E),
    onSurface = Color(0xFFF0DFD7),
    surfaceVariant = Color(0xFF2A201B),
    onSurfaceVariant = Color(0xFFD7C2B8),
    outline = Color(0xFFA08D84)
)

// Пары «текст + фон» для статусов; свои для светлой и тёмной темы.
data class StatusColors(val content: Color, val container: Color)

// Единый ответ на вопрос «показывать ли тёмную тему».
// На Android TV тема всегда тёмная: у многих ТВ нет системного тёмного
// режима, а белый экран на большой диагонали некомфортен.
// На телефоне — по системной настройке, как раньше.
@Composable
fun isAppDark(): Boolean {
    val context = LocalContext.current
    val isTv = remember {
        context.packageManager.hasSystemFeature(PackageManager.FEATURE_LEANBACK)
    }
    return isTv || isSystemInDarkTheme()
}

@Composable
fun verdictColors(v: Verdict?): StatusColors {
    val dark = isAppDark()
    return when (v) {
        Verdict.NORMAL ->
            if (dark) StatusColors(Color(0xFF8BD49C), Color(0xFF1E3B26))
            else StatusColors(Color(0xFF1E6B2A), Color(0xFFDDF3DF))
        // THROTTLED делит цвет с WHITELIST (та же «ограничительная» семантика).
        Verdict.WHITELIST, Verdict.THROTTLED ->
            if (dark) StatusColors(Color(0xFFF2A099), Color(0xFF4A201C))
            else StatusColors(Color(0xFFB3241E), Color(0xFFFBE2E0))
        Verdict.NO_INTERNET ->
            if (dark) StatusColors(Color(0xFFBDBDBD), Color(0xFF2C2C2C))
            else StatusColors(Color(0xFF5A5A5A), Color(0xFFECECEC))
        Verdict.VPN_OR_ABROAD ->
            if (dark) StatusColors(Color(0xFF9CC3F5), Color(0xFF1D3250))
            else StatusColors(Color(0xFF175CA8), Color(0xFFE0ECFA))
        Verdict.UNKNOWN ->
            if (dark) StatusColors(Color(0xFFF2CE6B), Color(0xFF42371A))
            else StatusColors(Color(0xFF8A6A00), Color(0xFFF6EBCF))
        null -> StatusColors(
            MaterialTheme.colorScheme.onSurfaceVariant,
            MaterialTheme.colorScheme.surfaceVariant
        )
    }
}

// Цвета круглого значка статуса сайта (галочка / крестик)
@Composable
fun statusBadgeColors(ok: Boolean): StatusColors {
    val dark = isAppDark()
    return if (ok) {
        if (dark) StatusColors(Color(0xFF8BD49C), Color(0xFF1E3B26))
        else StatusColors(Color(0xFF1E6B2A), Color(0xFFDDF3DF))
    } else {
        if (dark) StatusColors(Color(0xFFF2A099), Color(0xFF4A201C))
        else StatusColors(Color(0xFFB3241E), Color(0xFFFBE2E0))
    }
}

@Composable
fun warnColor(): Color =
    if (isAppDark()) Color(0xFFF2CE6B) else Color(0xFF8A6A00)

@Composable
fun dangerColor(): Color =
    if (isAppDark()) Color(0xFFF2A099) else Color(0xFFB3241E)

@Composable
fun AppTheme(content: @Composable () -> Unit) {
    val dark = isAppDark()
    val colors = if (dark) DarkColors else LightColors
    val view = LocalView.current
    if (!view.isInEditMode) {
        SideEffect {
            val window = (view.context as? Activity)?.window
            if (window != null) {
                // Цвета системных панелей больше не задаём: начиная с Android 15
                // window.statusBarColor / navigationBarColor не действуют, а при
                // targetSdk 36 приложение всегда рисуется под панелями (edge-to-edge
                // отключить нельзя). Фон под панелями даёт Surface приложения.
                // Здесь остаётся только выбор светлых/тёмных значков панелей —
                // он работает на всех версиях.
                val insets = WindowCompat.getInsetsController(window, view)
                insets.isAppearanceLightStatusBars = !dark
                insets.isAppearanceLightNavigationBars = !dark
            }
        }
    }
    MaterialTheme(colorScheme = colors, typography = golosTypography(), content = content)
}

// ---------- Подсветка фокуса для пульта (Android TV) ----------
// Выбранный пультом элемент получает заметную рамку и лёгкий фон.
// На телефоне не проявляется: там фокус не «ходит» стрелками.
// onFocusChanged должен стоять ДО clickable в цепочке модификаторов.

@Composable
fun Modifier.tvFocusHighlight(shape: Shape = RoundedCornerShape(10.dp)): Modifier {
    var focused by remember { mutableStateOf(false) }
    val accent = MaterialTheme.colorScheme.primary
    return this
        .onFocusChanged { focused = it.isFocused || it.hasFocus }
        .then(
            if (focused)
                Modifier
                    .border(2.dp, accent, shape)
                    .background(accent.copy(alpha = 0.12f), shape)
            else Modifier
        )
}

// ---------- UI ----------

class MainActivity : ComponentActivity() {
    override fun onCreate(savedInstanceState: Bundle?) {
        // Явный edge-to-edge: на Android 15+ с targetSdk 35+ система включает его
        // сама и отключить нельзя, а вызов здесь делает поведение одинаковым и на
        // более старых версиях — то, что видно на телефоне, будет видно и на ТВ.
        // Отступы на высоту системных панелей даёт safeDrawingPadding() в App().
        enableEdgeToEdge()
        super.onCreate(savedInstanceState)
        setContent { AppTheme { App() } }
    }

    // Каждое открытие приложения освежает виджет (третий канал обновления
    // надписи времени — помимо проверок и системного тика раз в 30 мин).
    override fun onResume() {
        super.onResume()
        StatusWidgetUpdater.update(this)
    }
}

@Composable
fun App() {
    val context = LocalContext.current
    val prefs = remember { context.getSharedPreferences("netstatus", Context.MODE_PRIVATE) }
    var showSettings by remember { mutableStateOf(false) }
    // Экран «Как остаться на связи?» — переоткрывается из подвала (та же
    // инструкция, что и второй шаг онбординга).
    var showHelp by remember { mutableStateOf(false) }
    // Экран «История» — журнал проверок; открывается кружком-входом с главной.
    var showHistory by remember { mutableStateOf(false) }
    // Онбординг — только на по-настоящему первой установке и только один раз.
    // Показываем, пока не выставлен флаг onboarded. Флаг живёт в SharedPreferences,
    // а прежняя проверка «свежести» по времени установки (firstInstallTime ==
    // lastUpdateTime) убрана: она была костылём против восстановления prefs из
    // системного бэкапа, но сама ложно срабатывала (на части прошивок времена
    // различаются даже на чистой установке, и очистка данных их не сбрасывает —
    // онбординг не показывался). Теперь бэкап отключён в манифесте
    // (allowBackup="false"), поэтому при удалении/очистке данных prefs реально
    // стираются, флаг onboarded обнуляется и логика работает предсказуемо:
    // чистая установка или очистка данных → онбординг; обновление поверх → нет.
    // На Android TV не показываем вовсе (экран рассчитан на телефон; пультом
    // разрешение уведомлений и настройки батареи вводить неудобно).
    val isTv = remember {
        context.packageManager.hasSystemFeature(PackageManager.FEATURE_LEANBACK)
    }
    var showOnboarding by remember {
        mutableStateOf(!prefs.getBoolean("onboarded", false) && !isTv)
    }
    // Состояние проверки живёт на уровне App, а НЕ внутри MainScreen:
    // при переходе в «Списки сайтов» MainScreen целиком покидает композицию,
    // и всё его remember-состояние уничтожается. Если бы результаты хранились
    // в MainScreen, они сбрасывались бы при каждом заходе в настройки.
    val scanState = remember { mutableStateOf(ScanState()) }
    // Scope для сканирования — тоже уровня App: rememberCoroutineScope
    // внутри MainScreen отменяется вместе с его уходом из композиции,
    // и запущенная проверка обрывалась бы на полпути, оставив вечное
    // «Проверяю…» (running=true снять было бы уже некому). Со scope уровня
    // App проверка спокойно доработает, пока пользователь в настройках.
    val appScope = rememberCoroutineScope()
    // Surface закрашивает весь экран, включая области под системными панелями:
    // при edge-to-edge приложение рисуется от края до края, и без сплошного фона
    // за статус-баром просвечивал бы белый фон окна (в тёмной теме — заметно).
    // Содержимое при этом отодвинуто от панелей внутренним Box с
    // safeDrawingPadding(): шапка не уезжает под часы, подвал — под навигационную
    // полосу. safeDrawing учитывает также вырез камеры и клавиатуру.
    Surface(Modifier.fillMaxSize(), color = MaterialTheme.colorScheme.background) {
      Box(Modifier.fillMaxSize().safeDrawingPadding()) {
        when {
            showOnboarding -> OnboardingFlow(
                onFinish = {
                    prefs.edit().putBoolean("onboarded", true).apply()
                    showOnboarding = false
                }
            )
            showSettings -> SettingsScreen(onBack = { showSettings = false })
            showHelp -> ConnectivityHelpScreen(onDone = { showHelp = false }, showBack = true)
            showHistory -> HistoryScreen(onBack = { showHistory = false })
            else -> MainScreen(
                scanState = scanState,
                scope = appScope,
                onOpenSettings = { showSettings = true },
                onOpenHelp = { showHelp = true },
                onOpenHistory = { showHistory = true }
            )
        }
      }
    }
}

@Composable
fun MainScreen(
    scanState: MutableState<ScanState>,
    scope: CoroutineScope,
    onOpenSettings: () -> Unit,
    onOpenHelp: () -> Unit,
    onOpenHistory: () -> Unit
) {
    val context = LocalContext.current
    var state by scanState
    val prefs = remember { context.getSharedPreferences("netstatus", Context.MODE_PRIVATE) }
    var bgEnabled by remember { mutableStateOf(prefs.getBoolean("bg_enabled", false)) }

    // Состояния «развёрнуто» сворачиваемых блоков подняты на уровень экрана,
    // а НЕ хранятся внутри элементов LazyColumn. Уехавший за нижний край
    // элемент LazyColumn уничтожается вместе со своим remember-состоянием, и
    // его rememberSaveable восстанавливался неодинаково: на ТВ блок сворачивался
    // сразу при прокрутке за экран, на телефоне слетал после сворачивания
    // приложения. Чип сети «держался» лишь потому, что он первый элемент списка
    // и почти не уезжает. На уровне экрана состояние живёт стабильно — переживает
    // и прокрутку (в т.ч. фокусом пульта на ТВ), и возврат в приложение.
    // netExpanded ключуется типом сети: при смене сети пояснение сворачивается.
    var netExpanded by rememberSaveable(state.networkType) { mutableStateOf(false) }
    var whyExpanded by rememberSaveable { mutableStateOf(false) }
    var expA by rememberSaveable { mutableStateOf(true) }
    var expB by rememberSaveable { mutableStateOf(true) }
    var expC by rememberSaveable { mutableStateOf(true) }

    val permLauncher = rememberLauncherForActivityResult(
        ActivityResultContracts.RequestPermission()
    ) { /* результат не критичен: без разрешения просто не будет уведомлений */ }

    // countsForReview: пользовательская проверка (кнопка «Проверить») увеличивает
    // счётчик для блока «Отзывы». Тихая пересинхронизация при возврате в приложение
    // вызывает runScan(false) — она не должна накручивать счётчик.
    fun runScan(countsForReview: Boolean = true) {
        scope.launch {
            state = state.copy(running = true, verdict = null)
            try {
                var a = ProbeConfig.defaultA
                var b = ProbeConfig.defaultB
                var c = ProbeConfig.defaultC
                var source = "встроенный список"

                // Ревизия списков на момент этой проверки — ею пометим карточки,
                // чтобы при возврате из «Списков сайтов» понять, не устарели ли они.
                val listsRev = ProbeStore.rev(context)

                // load() сам отдаёт встроенные списки, если пользовательских нет
                // или они повреждены. Подпись «Конфиг» определяем по фактическому
                // содержимому, а не по наличию ключа: иначе ярлык мог врать
                // (списки встроенные, а подпись «пользовательский»).
                val (ca, cb, cc) = ProbeStore.load(context)
                val isUserLists = ca != ProbeConfig.defaultA ||
                    cb != ProbeConfig.defaultB ||
                    cc != ProbeConfig.defaultC
                if (isUserLists) {
                    a = ca; b = cb; c = cc
                    source = "пользовательский список"
                } else if (ProbeConfig.REMOTE_CONFIG_URL.isNotBlank()) {
                    withContext(Dispatchers.IO) {
                        try {
                            val json = URL(ProbeConfig.REMOTE_CONFIG_URL).readText()
                            ProbeConfig.parse(json)?.let { (na, nb, nc) ->
                                a = na; b = nb; c = nc
                                source = "обновлён с сервера"
                            }
                        } catch (_: Exception) { }
                    }
                }

                val net = Scanner.networkType(context)

                // Быстрый путь: сети нет — сетевые запросы не запускаем вовсе.
                // Без сети DNS-разрешение может висеть дольше connect-таймаута
                // (особенно на MIUI), что замораживало экран в «Сканирую…».
                if (net == "нет сети") {
                    val mark = { p: Probe -> ProbeResult(p, false, 0L, "нет сети") }
                    val now = System.currentTimeMillis()
                    val editor = prefs.edit()
                        .putString("last_verdict", Verdict.NO_INTERNET.name)
                        .putLong("last_check_ts", now)
                        .putString("last_net", net)
                        .putString("last_operator", "")
                    // Счётчик для блока «Отзывы» — только на пользовательские проверки.
                    if (countsForReview) {
                        editor.putInt("scan_count", prefs.getInt("scan_count", 0) + 1)
                    }
                    editor.apply()
                    StatusWidgetUpdater.update(context)
                    // Журнал — только на пользовательскую проверку (та же граница,
                    // что и у счётчика «Отзывы»): тихую пересинхронизацию не пишем.
                    if (countsForReview) {
                        val entry = LogEntry(now, Verdict.NO_INTERNET, net, "", CheckSource.MANUAL)
                        withContext(Dispatchers.IO) { CheckLog.append(context, entry) }
                    }
                    state = ScanState(
                        running = false,
                        networkType = net,
                        verdict = Verdict.NO_INTERNET,
                        groupA = a.map(mark), groupB = b.map(mark), groupC = c.map(mark),
                        configSource = source,
                        listsRev = listsRev,
                        checkedAt = now
                    )
                    return@launch
                }

                // Оператор читаем только для мобильной сети (на Wi-Fi со вставленной
                // SIM метод вернул бы имя, и оно ложно вылезло бы в чипе).
                val operator = if (net == "мобильный интернет") Scanner.operatorName(context) else ""

                // Показываем карточки групп СРАЗУ: каждый сайт помечен «проверяется»
                // (checking=true) — справа от названия крутится индикатор. Проверка
                // параллельная (как и была); по мере ответа каждого сайта его строка
                // обновляется, и крутилка сменяется галочкой/крестиком.
                fun seed(list: List<Probe>) =
                    list.map { ProbeResult(it, false, 0L, "", checking = true) }
                state = state.copy(
                    running = true,
                    verdict = null,
                    networkType = net,
                    operator = operator,
                    groupA = seed(a), groupB = seed(b), groupC = seed(c),
                    configSource = source,
                    listsRev = listsRev
                )

                // Запускаем все пробы разом. Каждая по завершении обновляет СВОЮ
                // строку в state (крутилка → результат). Мы на Main-диспетчере, а
                // read-modify-write состояния синхронный (без suspend внутри), поэтому
                // параллельные обновления не теряются.
                // Общий потолок на весь скан — вторая линия обороны поверх потолка
                // каждой пробы. Внутри мы ждём Scanner.check(), а это обычная
                // отменяемая приостановка, поэтому таймаут снимает ожидание честно.
                withTimeoutOrNull(Scanner.SCAN_TIMEOUT_MS) {
                    coroutineScope {
                        val groups = listOf('A' to a, 'B' to b, 'C' to c)
                        for ((key, probes) in groups) {
                            for (probe in probes) {
                                launch {
                                    val r = Scanner.check(probe)
                                    fun upd(list: List<ProbeResult>) = list.map {
                                        if (it.probe.url == r.probe.url && it.checking) r else it
                                    }
                                    state = when (key) {
                                        'A' -> state.copy(groupA = upd(state.groupA))
                                        'B' -> state.copy(groupB = upd(state.groupB))
                                        else -> state.copy(groupC = upd(state.groupC))
                                    }
                                }
                            }
                        }
                    }
                }

                // Добиваем строки, не успевшие ответить к общему потолку: крутилка
                // не должна остаться висеть. Для вердикта такая строка = недоступен.
                fun sweep(list: List<ProbeResult>) = list.map {
                    if (it.checking) it.copy(
                        checking = false,
                        ok = false,
                        ms = Scanner.SCAN_TIMEOUT_MS,
                        note = Scanner.TIMEOUT_NOTE
                    ) else it
                }
                state = state.copy(
                    groupA = sweep(state.groupA),
                    groupB = sweep(state.groupB),
                    groupC = sweep(state.groupC)
                )

                // Все строки разрешены — берём финальные результаты из state.
                val ra = state.groupA
                val rb = state.groupB
                val rc = state.groupC
                val baseVerdict = Scanner.verdict(ra, rb, rc)

                // Сигнал по пингу — бесплатный по трафику, применяем всегда (ловит
                // асимметрию задержки «эталон быстрый, тест болезненно медленный»).
                val latVerdict = Scanner.applyLatencySignal(baseVerdict, ra, rb)

                // Доп. сигнал скорости: при NORMAL на мобильной сети лёгкий HEAD
                // не отличает «работает» от «задушено до нуля». Меряем скорость,
                // только если пинг ещё НЕ флагнул троттлинг (экономим ~1 МБ трафика).
                // Ручная проверка показывает THROTTLED СРАЗУ, без гистерезиса: её
                // инициировал пользователь и видит цифры. Пока идёт замер, карточка
                // остаётся «Проверяю…» (verdict ещё null), это несколько секунд.
                var verdict = latVerdict
                var speedRef = Scanner.SpeedSample("", -1L)
                var speedTest = Scanner.SpeedSample("", -1L)
                val speedRan = latVerdict == Verdict.NORMAL && net == "мобильный интернет"
                if (speedRan) {
                    val (r, t) = Scanner.measureSpeed(ra, rb)
                    speedRef = r; speedTest = t
                    verdict = Scanner.applySpeedSignal(latVerdict, r, t)
                }

                // Запоминаем вердикт (для сравнения фоновой проверкой) и время
                // проверки (для виджета), затем обновляем виджет на рабочем столе.
                val now = System.currentTimeMillis()
                val editor = prefs.edit()
                    .putString("last_verdict", verdict.name)
                    .putLong("last_check_ts", now)
                    // Сеть и оператор — чтобы на холодном старте восстановить чип
                    // вместе с вердиктом (см. восстановление в MainScreen).
                    .putString("last_net", net)
                    .putString("last_operator", operator)
                // Счётчик для блока «Отзывы» — только на пользовательские проверки.
                if (countsForReview) {
                    editor.putInt("scan_count", prefs.getInt("scan_count", 0) + 1)
                }
                editor.apply()
                StatusWidgetUpdater.update(context)

                // Журнал — только на пользовательскую проверку (см. выше).
                if (countsForReview) {
                    val entry = LogEntry(
                        now, verdict, net, operator, CheckSource.MANUAL,
                        speedTest.kbits, speedRef.kbits,
                        Scanner.medianMs(rb), Scanner.medianMs(ra)
                    )
                    withContext(Dispatchers.IO) { CheckLog.append(context, entry) }
                }

                state = state.copy(
                    running = false,
                    verdict = verdict,
                    checkedAt = now,
                    speedChecked = speedRan && (speedRef.kbits >= 0 || speedTest.kbits >= 0),
                    speedRefKbits = speedRef.kbits,
                    speedTestKbits = speedTest.kbits,
                    speedRefName = speedRef.name,
                    speedTestName = speedTest.name
                )
            } finally {
                // Страховка: что бы ни случилось выше (исключение, отмена),
                // флаг «идёт проверка» снимается — экран не может навсегда
                // зависнуть в «Сканирую…».
                if (state.running) state = state.copy(running = false)
            }
        }
    }

    // Холодный старт: процесс был убит системой (частое на MIUI/старых прошивках),
    // состояние пустое. Подтягиваем последний результат из хранилища, чтобы главный
    // экран не открывался пустым и сразу был виден вход в «Историю». Детали по сайтам
    // не храним — карточки групп просто не показываются до следующей проверки, а
    // карточка вердикта и чип сети восстанавливаются. Сеть берём сохранённую; если её
    // нет (журнал от прошлой версии), читаем текущую — иначе не покажется ряд с чипом.
    LaunchedEffect(Unit) {
        if (state.verdict == null && !state.running) {
            val v = prefs.getString("last_verdict", null)
                ?.let { runCatching { Verdict.valueOf(it) }.getOrNull() }
            if (v != null) {
                var net = prefs.getString("last_net", "") ?: ""
                var op = prefs.getString("last_operator", "") ?: ""
                if (net.isEmpty()) {
                    net = Scanner.networkType(context)
                    op = if (net == "мобильный интернет") Scanner.operatorName(context) else ""
                }
                state = state.copy(
                    verdict = v,
                    networkType = net,
                    operator = op,
                    checkedAt = prefs.getLong("last_check_ts", 0L)
                )
            }
        }
    }

    // Возврат из «Списков сайтов»: при заходе туда MainScreen покидает
    // композицию, а при возврате пересобирается — этот эффект срабатывает снова.
    // Если списки изменили (ревизия не совпала с той, под которую собраны
    // карточки), тихо перепроверяем: вердикт и карточки обновятся под новый
    // список, а добавленный сайт сразу появится со своим результатом. Счётчик
    // «Отзывов» и журнал не трогаем — это не ручная проверка.
    LaunchedEffect(Unit) {
        if (!state.running && state.verdict != null &&
            state.listsRev != ProbeStore.rev(context)
        ) {
            runScan(countsForReview = false)
        }
    }

    // При возврате в приложение держим экран актуальным. Тихо перепроверяем, если:
    //  — показанный результат устарел (старше RESUME_FRESH_MS) или его ещё нет:
    //    систему иногда выгружает фон, и на экране может висеть старый вердикт —
    //    а человек смотрит именно сейчас, значит результат должен быть свежим
    //    (по отзыву про убийство фона на части прошивок); либо
    //  — снаружи (виджет/фон) была более свежая проверка с ДРУГИМ вердиктом
    //    (например, тап по виджету в авиарежиме дал «нет сети», а на экране
    //    висит «всё в норме») — тогда экран врёт.
    // Это не пользовательская проверка — счётчик блока «Отзывы» не трогаем.
    val lifecycleOwner = LocalLifecycleOwner.current
    DisposableEffect(lifecycleOwner) {
        val obs = LifecycleEventObserver { _, event ->
            if (event == Lifecycle.Event.ON_RESUME) {
                val now = System.currentTimeMillis()
                val storedTs = prefs.getLong("last_check_ts", 0L)
                val storedV = prefs.getString("last_verdict", null)
                val cur = state
                val stale = cur.checkedAt == 0L || now - cur.checkedAt > RESUME_FRESH_MS
                val externalNewer = storedV != null && storedTs > cur.checkedAt &&
                    storedV != cur.verdict?.name
                if (!cur.running && (stale || externalNewer)) {
                    runScan(countsForReview = false)
                }
            }
        }
        lifecycleOwner.lifecycle.addObserver(obs)
        onDispose { lifecycleOwner.lifecycle.removeObserver(obs) }
    }

    // Компактная шапка и карточка вердикта закреплены сверху,
    // всё остальное прокручивается единым списком (фикс «трети экрана»).
    Column(Modifier.fillMaxSize().padding(horizontal = 20.dp)) {
        Spacer(Modifier.height(10.dp))

        Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
            Text(
                "Я в белых списках?",
                style = MaterialTheme.typography.titleLarge,
                fontWeight = FontWeight.Bold,
                color = MaterialTheme.colorScheme.onBackground,
                modifier = Modifier.weight(1f)
            )
            IconButton(
                onClick = onOpenSettings,
                // Сдвиг на 12dp вправо компенсирует внутренние поля IconButton
                // (значок 24dp в области 48dp): видимый край шестерёнки встаёт
                // на одну вертикаль с кнопкой «поделиться» и краем карточек.
                modifier = Modifier
                    .offset(x = 12.dp)
                    .tvFocusHighlight(CircleShape)
            ) {
                Icon(
                    Icons.Filled.Settings,
                    contentDescription = "Настройки списков",
                    tint = MaterialTheme.colorScheme.onSurfaceVariant
                )
            }
        }

        Spacer(Modifier.height(8.dp))

        VerdictCard(state)

        Spacer(Modifier.height(12.dp))

        LazyColumn(Modifier.fillMaxWidth().weight(1f)) {
            // Чип сети скрыт во время проверки: тип сети в этот момент
            // перепроверяется, показывать старое значение нелогично.
            if (state.networkType.isNotEmpty() && !state.running) {
                item {
                    // Чип сети слева, кнопка «поделиться» справа.
                    // Alignment.Top — чтобы кнопка не уезжала вниз,
                    // когда раскрывается пояснение чипа.
                    Row(
                        Modifier.fillMaxWidth(),
                        verticalAlignment = Alignment.Top
                    ) {
                        Box(Modifier.weight(1f).align(Alignment.CenterVertically)) {
                            NetworkChip(state.networkType, state.operator, netExpanded) { netExpanded = !netExpanded }
                        }
                        // Вход в «Историю» — всегда, когда виден этот ряд; «Поделиться
                        // вердиктом» — только когда есть что шарить (вердикт получен).
                        HistoryButton(onOpenHistory)
                        if (state.verdict != null) {
                            Spacer(Modifier.width(8.dp))
                            ShareVerdictButton(state)
                        }
                    }
                }
            }
            item {
                Button(
                    onClick = { runScan() },
                    enabled = !state.running,
                    shape = RoundedCornerShape(14.dp),
                    modifier = Modifier
                        .fillMaxWidth()
                        .padding(top = 12.dp)
                        .height(52.dp)
                        .tvFocusHighlight(RoundedCornerShape(14.dp))
                ) {
                    Text(
                        if (state.running) "Сканирую…" else "Проверить",
                        style = MaterialTheme.typography.titleMedium,
                        fontWeight = FontWeight.SemiBold
                    )
                }
            }
            if (state.verdict != null) {
                item {
                    Text(
                        "Конфиг: ${state.configSource}",
                        style = MaterialTheme.typography.labelSmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                        textAlign = TextAlign.Center,
                        modifier = Modifier.fillMaxWidth().padding(top = 6.dp)
                    )
                }
            }
            item {
                Row(
                    verticalAlignment = Alignment.CenterVertically,
                    modifier = Modifier.padding(top = 6.dp)
                ) {
                    Switch(
                        checked = bgEnabled,
                        modifier = Modifier.tvFocusHighlight(CircleShape),
                        onCheckedChange = { on ->
                            bgEnabled = on
                            prefs.edit().putBoolean("bg_enabled", on).apply()
                            if (on) {
                                if (Build.VERSION.SDK_INT >= 33) {
                                    permLauncher.launch(Manifest.permission.POST_NOTIFICATIONS)
                                }
                                scheduleBackground(context)
                            } else {
                                cancelBackground(context)
                            }
                        }
                    )
                    Spacer(Modifier.width(8.dp))
                    Text(
                        "Фоновая проверка и уведомления",
                        style = MaterialTheme.typography.bodyMedium,
                        color = MaterialTheme.colorScheme.onBackground
                    )
                }
            }
            if (state.groupA.isNotEmpty()) {
                item { GroupCard("Белый список (эталон доступности)", state.groupA, expA) { expA = !expA } }
            }
            if (state.groupB.isNotEmpty()) {
                item { GroupCard("Обычный интернет (вне списка)", state.groupB, expB) { expB = !expB } }
            }
            if (state.groupC.isNotEmpty()) {
                item { GroupCard("Заблокированные в РФ (контроль)", state.groupC, expC) { expC = !expC } }
                item { Footnote(whyExpanded) { whyExpanded = !whyExpanded } }
            }
            item { AppFooter(onOpenHelp, state.checkedAt) }
        }
    }
}

// Чип типа сети. Если для сети есть пояснение — рядом значок ⓘ,
// по тапу пояснение разворачивается и сворачивается.
@Composable
fun NetworkChip(networkType: String, operator: String, expanded: Boolean, onToggle: () -> Unit) {

    val detail: String?
    val color: Color
    when (networkType) {
        "нет сети" -> {
            detail = "Проверьте наличие интернета на вашем устройстве."
            color = dangerColor()
        }
        "VPN" -> {
            detail = "Похоже, включён VPN — проверка показывает то, что видно " +
                "через него, а не напрямую через вашего оператора. Чтобы узнать " +
                "реальное состояние сети, отключите VPN и повторите проверку."
            color = warnColor()
        }
        "Wi-Fi" -> {
            detail = "Белые списки обычно действуют на мобильном интернете. " +
                "Но если ваш Wi-Fi раздаёт 3G/4G-роутер, ограничения касаются и его."
            color = warnColor()
        }
        "Ethernet (кабель)" -> {
            detail = "Это домашний интернет, белые списки обычно действуют " +
                "на мобильном. Результат показывает состояние именно кабельного " +
                "подключения."
            color = warnColor()
        }
        else -> {
            detail = null
            color = MaterialTheme.colorScheme.onSurfaceVariant
        }
    }

    // Для мобильной сети дописываем оператора: «моб. интернет · Tele2».
    // Сокращаем только ПОКАЗ: логика сравнивает полную строку networkType.
    val shown = if (networkType == "мобильный интернет") "моб. интернет" else networkType
    val label = if (operator.isNotBlank()) "Сеть: $shown · $operator"
                else "Сеть: $shown"

    Column {
        Surface(
            shape = RoundedCornerShape(50),
            color = Color.Transparent,
            border = BorderStroke(1.dp, color.copy(alpha = 0.5f)),
            modifier = Modifier
                .tvFocusHighlight(RoundedCornerShape(50))
                .clickable(enabled = detail != null) { onToggle() }
        ) {
            Row(
                verticalAlignment = Alignment.CenterVertically,
                modifier = Modifier.padding(horizontal = 12.dp, vertical = 6.dp)
            ) {
                Text(
                    label,
                    style = MaterialTheme.typography.bodySmall,
                    color = color
                )
                if (detail != null) {
                    Spacer(Modifier.width(4.dp))
                    Icon(
                        Icons.Filled.Info,
                        contentDescription = if (expanded) "Скрыть пояснение" else "Показать пояснение",
                        tint = color,
                        modifier = Modifier.size(16.dp)
                    )
                }
            }
        }
        if (expanded && detail != null) {
            Text(
                detail,
                style = MaterialTheme.typography.bodySmall,
                color = color,
                modifier = Modifier.padding(top = 6.dp)
            )
        }
    }
}

// ---------- Кнопка «поделиться вердиктом» ----------

// Собирает человекочитаемый текст результата и открывает системное
// меню «Поделиться» (Telegram, WhatsApp, SMS и т.д.).
fun shareVerdict(context: Context, state: ScanState) {
    val verdictText = when (state.verdict) {
        Verdict.NORMAL -> "Всё в норме: ограничений не видно"
        Verdict.WHITELIST -> "Похоже, включён БЕЛЫЙ СПИСОК"
        Verdict.THROTTLED -> "Сайты открываются, но скорость вне белого списка почти нулевая — вероятен троттлинг"
        Verdict.NO_INTERNET -> "Интернет недоступен вообще"
        Verdict.VPN_OR_ABROAD -> "Открывается всё подряд: похоже, включён VPN или вы вне РФ"
        else -> "Непонятная ситуация"
    }
    // К троттлингу прикладываем сами цифры асимметрии — ценный сигнал для
    // отчётов из регионов (видно «B near-zero против A быстрого»).
    val speedText = if (state.verdict == Verdict.THROTTLED && state.speedChecked)
        " (${state.speedTestName} ~${speedHuman(state.speedTestKbits)}" +
        " против ${state.speedRefName} ~${speedHuman(state.speedRefKbits)})"
    else ""
    val time = java.text.SimpleDateFormat("dd.MM.yyyy 'в' HH:mm", java.util.Locale("ru"))
        .format(java.util.Date())
    // Сеть в том же виде, что и в чипе: «мобильный интернет · Tele2».
    // Оператор есть только для мобильной сети; иначе строка без него.
    val net = if (state.operator.isNotBlank()) "${state.networkType} · ${state.operator}"
              else state.networkType
    val text = "$verdictText$speedText. Сеть: $net. " +
        "Проверено $time приложением „Белый список?“: $SITE_URL"
    val intent = Intent(Intent.ACTION_SEND).apply {
        type = "text/plain"
        putExtra(Intent.EXTRA_TEXT, text)
    }
    context.startActivity(Intent.createChooser(intent, "Поделиться"))
}

// Круглая кнопка в стиле чипа сети: тонкая обводка, значок в цвете primary.
@Composable
fun ShareVerdictButton(state: ScanState) {
    val context = LocalContext.current
    Box(
        Modifier
            .tvFocusHighlight(CircleShape)
            .size(32.dp)
            .clip(CircleShape)
            .border(1.dp, MaterialTheme.colorScheme.primary.copy(alpha = 0.5f), CircleShape)
            .clickable { shareVerdict(context, state) },
        contentAlignment = Alignment.Center
    ) {
        Icon(
            Icons.Outlined.Share,
            contentDescription = "Поделиться вердиктом",
            tint = MaterialTheme.colorScheme.primary,
            // Сдвиг на 1dp влево — оптическая центровка: у глифа «поделиться»
            // справа два узла, слева один, без сдвига он кажется смещённым вправо.
            modifier = Modifier.size(16.dp).offset(x = (-1).dp)
        )
    }
}

// ---------- Экран «История» (журнал проверок) ----------

// Короткая подпись вердикта — одна и та же для строки лога и для колонки CSV,
// чтобы экран и выгрузка не расходились.
fun verdictLabel(v: Verdict): String = when (v) {
    Verdict.NORMAL -> "Всё в норме"
    Verdict.WHITELIST -> "Белый список"
    Verdict.THROTTLED -> "Скорость ограничена"
    Verdict.NO_INTERNET -> "Нет интернета"
    Verdict.VPN_OR_ABROAD -> "VPN / вне РФ"
    Verdict.UNKNOWN -> "Непонятно"
}

// Полоса в человеческий вид: «0,1 Мбит/с» / «450 кбит/с» / «—» (нет замера).
fun speedHuman(kbits: Long): String = when {
    kbits < 0 -> "—"
    // \u00A0 — неразрывный пробел: число и единица никогда не разрываются переносом.
    kbits >= 1000 -> java.text.DecimalFormat(
        "0.#", java.text.DecimalFormatSymbols(java.util.Locale("ru"))
    ).format(kbits / 1000.0) + "\u00A0Мбит/с"
    else -> "$kbits\u00A0кбит/с"
}

// Компактная скорость для журнала: только число в Мбит/с с одним знаком, через
// запятую, без единиц. В строке идёт как «тест/эталон»: «2,1/5,5» — коротко,
// чтобы строка не переносилась (единицы подразумеваются, на карточке они есть).
fun speedShort(kbits: Long): String =
    java.text.DecimalFormat("0.#", java.text.DecimalFormatSymbols(java.util.Locale("ru")))
        .format(kbits / 1000.0)

// Вторая строка: «сеть · оператор · источник [· скорость]». «мобильный интернет»
// сокращаем до «моб.» — только для показа; в CSV уходит полный вид сети.
private fun logContextLine(e: LogEntry): String {
    val net = if (e.net == "мобильный интернет") "моб." else e.net
    val parts = ArrayList<String>(4)
    parts.add(net)
    if (e.operator.isNotBlank()) parts.add(e.operator)
    parts.add(e.source.label)
    // Скорость в журнале — компактно, только цифрами «тест/эталон», когда замер был.
    if (e.testKbits >= 0) {
        val ref = if (e.refKbits >= 0) "/${speedShort(e.refKbits)}" else ""
        parts.add("${speedShort(e.testKbits)}$ref")
    }
    return parts.joinToString(" · ")
}

// «10.10.2026» — и подпись даты в разделителе, и ключ дня для группировки.
private fun logDay(ts: Long): String =
    java.text.SimpleDateFormat("dd.MM.yyyy", java.util.Locale("ru")).format(java.util.Date(ts))

// Начало суток (мс) в местном часовом поясе — ключ дня для окон «Истории».
private fun startOfDay(ts: Long): Long {
    val cal = java.util.Calendar.getInstance()
    cal.timeInMillis = ts
    cal.set(java.util.Calendar.HOUR_OF_DAY, 0)
    cal.set(java.util.Calendar.MINUTE, 0)
    cal.set(java.util.Calendar.SECOND, 0)
    cal.set(java.util.Calendar.MILLISECOND, 0)
    return cal.timeInMillis
}

// Экранирование ячейки CSV: если внутри разделитель/кавычка/перенос — в кавычки.
private fun csvCell(s: String): String =
    if (s.any { it == ';' || it == '"' || it == '\n' || it == '\r' })
        "\"" + s.replace("\"", "\"\"") + "\"" else s

// Выгрузка журнала в CSV и системное «Поделиться». Разделитель «;» и BOM UTF-8 —
// чтобы русский Excel не ломал кириллицу и сам разложил по столбцам. Даты полные,
// с годом. Файл кладём в cache/export и отдаём через FileProvider.
// Готовит CSV журнала в cache/export и возвращает его Uri (или null + тост, если
// журнал пуст или файл не записался). Общий код для «Поделиться» и «Отправить лог».
private fun prepareLogCsv(context: Context): android.net.Uri? {
    val entries = CheckLog.load(context) // новые сверху
    if (entries.isEmpty()) {
        Toast.makeText(context, "Журнал пуст", Toast.LENGTH_SHORT).show()
        return null
    }
    val fmtDate = java.text.SimpleDateFormat("dd.MM.yyyy", java.util.Locale("ru"))
    val fmtTime = java.text.SimpleDateFormat("HH:mm:ss", java.util.Locale("ru"))
    val sb = StringBuilder()
    sb.append('\uFEFF') // BOM
    // Две колонки полосы (кбит/с) — для калибровки порогов троттлинга. Пусто,
    // если замера не было (не NORMAL/не мобильная/выключено/не удалось).
    sb.append("Дата;Время;Вердикт;Сеть;Оператор;Источник;Полоса вне списка (кбит/с);Полоса эталон (кбит/с);Пинг вне списка (мс);Пинг эталон (мс)\r\n")
    fun numCell(k: Long) = if (k >= 0) k.toString() else ""
    for (e in entries) {
        val d = java.util.Date(e.ts)
        sb.append(fmtDate.format(d)).append(';')
            .append(fmtTime.format(d)).append(';')
            .append(csvCell(verdictLabel(e.verdict))).append(';')
            .append(csvCell(e.net)).append(';')
            .append(csvCell(e.operator)).append(';')
            .append(csvCell(e.source.label)).append(';')
            .append(numCell(e.testKbits)).append(';')
            .append(numCell(e.refKbits)).append(';')
            .append(numCell(e.testMs)).append(';')
            .append(numCell(e.refMs)).append("\r\n")
    }
    return try {
        val dir = java.io.File(context.cacheDir, "export").apply { mkdirs() }
        dir.listFiles()?.forEach { it.delete() }   // старые выгрузки чистим
        // Дата и время в имени (ДД-ММ-ГГГГ_ЧЧ-ММ, без двоеточий — они недопустимы).
        val stamp = java.text.SimpleDateFormat("dd-MM-yyyy_HH-mm", java.util.Locale("ru"))
            .format(java.util.Date())
        val file = java.io.File(dir, "belyj-spisok-log_$stamp.csv")
        file.writeText(sb.toString(), Charsets.UTF_8)
        FileProvider.getUriForFile(context, "${context.packageName}.fileprovider", file)
    } catch (_: Exception) {
        Toast.makeText(context, "Не удалось подготовить файл", Toast.LENGTH_SHORT).show()
        null
    }
}

// Выгрузка журнала в CSV и системное «Поделиться».
fun shareLogCsv(context: Context) {
    val uri = prepareLogCsv(context) ?: return
    val intent = Intent(Intent.ACTION_SEND).apply {
        type = "text/csv"
        putExtra(Intent.EXTRA_STREAM, uri)
        addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
    }
    context.startActivity(Intent.createChooser(intent, "Поделиться журналом"))
}

// Отправка журнала разработчику: получатель и тема уже подставлены, файл приложен —
// пользователю остаётся нажать «Отправить» в своём почтовом клиенте. Ничего не
// уходит само: отправку подтверждает пользователь (принцип «ничего без ведома»).
fun sendLogToDeveloper(context: Context) {
    val uri = prepareLogCsv(context) ?: return
    val intent = Intent(Intent.ACTION_SEND).apply {
        type = "message/rfc822"
        putExtra(Intent.EXTRA_EMAIL, arrayOf("belyjspisok@starosta.ru"))
        putExtra(Intent.EXTRA_SUBJECT, "Лог «Белый список?»")
        putExtra(Intent.EXTRA_TEXT, "Прикладываю журнал проверок для настройки приложения.")
        putExtra(Intent.EXTRA_STREAM, uri)
        addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
    }
    try {
        context.startActivity(Intent.createChooser(intent, "Отправить лог разработчику"))
    } catch (_: Exception) {
        Toast.makeText(context, "Не найден почтовый клиент", Toast.LENGTH_SHORT).show()
    }
}

// Круглая кнопка-вход в «Историю» — рядом с «Поделиться», в том же стиле.
@Composable
fun HistoryButton(onOpen: () -> Unit) {
    Box(
        Modifier
            .tvFocusHighlight(CircleShape)
            .size(32.dp)
            .clip(CircleShape)
            .border(1.dp, MaterialTheme.colorScheme.primary.copy(alpha = 0.5f), CircleShape)
            .clickable { onOpen() },
        contentAlignment = Alignment.Center
    ) {
        Icon(
            Icons.AutoMirrored.Outlined.List,
            contentDescription = "История проверок",
            tint = MaterialTheme.colorScheme.primary,
            modifier = Modifier.size(16.dp)
        )
    }
}

@Composable
fun HistoryScreen(onBack: () -> Unit) {
    val context = LocalContext.current
    // reloadKey дёргаем после «Очистить», чтобы перечитать журнал.
    var reloadKey by remember { mutableStateOf(0) }
    // Чтение журнала (разбор JSON) уводим с главного потока — на большом логе
    // парсинг заметен; пока грузится, показываем индикатор.
    val entries by produceState<List<LogEntry>?>(initialValue = null, reloadKey) {
        value = withContext(Dispatchers.IO) { CheckLog.load(context) }
    }
    var showClearConfirm by remember { mutableStateOf(false) }
    // Сколько окон по 3 дня раскрыто. 1 = последние 3 дня (с записями).
    var windows by rememberSaveable { mutableStateOf(1) }

    BackHandler { onBack() }

    Column(Modifier.fillMaxSize().padding(horizontal = 20.dp)) {
        Spacer(Modifier.height(10.dp))
        // Шапка: назад + «История», справа — Поделиться и Очистить (закреплены
        // сверху: до низа длинного лога не долистать).
        Row(verticalAlignment = Alignment.CenterVertically) {
            IconButton(
                onClick = onBack,
                modifier = Modifier.offset(x = (-12).dp).tvFocusHighlight(CircleShape)
            ) {
                Icon(
                    Icons.Filled.ArrowBack,
                    contentDescription = "Назад",
                    tint = MaterialTheme.colorScheme.onBackground
                )
            }
            Text(
                "История",
                style = MaterialTheme.typography.titleLarge,
                fontWeight = FontWeight.Bold,
                color = MaterialTheme.colorScheme.onBackground
            )
            Spacer(Modifier.weight(1f))
            if (!entries.isNullOrEmpty()) {
                IconButton(
                    onClick = { shareLogCsv(context) },
                    modifier = Modifier.tvFocusHighlight(CircleShape)
                ) {
                    Icon(
                        Icons.Outlined.Share,
                        contentDescription = "Поделиться журналом (CSV)",
                        tint = MaterialTheme.colorScheme.onBackground
                    )
                }
                IconButton(
                    onClick = { showClearConfirm = true },
                    modifier = Modifier.tvFocusHighlight(CircleShape)
                ) {
                    Icon(
                        Icons.Filled.Delete,
                        contentDescription = "Очистить журнал",
                        tint = MaterialTheme.colorScheme.onBackground
                    )
                }
            }
        }

        val list = entries
        when {
            list == null -> {
                Box(Modifier.fillMaxSize(), contentAlignment = Alignment.Center) {
                    CircularProgressIndicator(color = MaterialTheme.colorScheme.primary)
                }
            }
            list.isEmpty() -> {
                Box(Modifier.fillMaxSize(), contentAlignment = Alignment.Center) {
                    Text(
                        "Журнал пуст.\nЗдесь будут появляться результаты проверок —\nручных, фоновых и по тапу на виджет.",
                        style = MaterialTheme.typography.bodyMedium,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                        textAlign = TextAlign.Center,
                        lineHeight = 22.sp
                    )
                }
            }
            else -> {
                // Показываем записи за последние windows×3 суток (считаем по дням,
                // в которые есть записи, чтобы «следующие 3 суток» всегда что-то
                // добавляли). Каждый тап раскрывает следующие три таких дня.
                // «X из N»: X — сколько добавит следующее окно, N — сколько записей
                // ещё скрыто (всего минус показанные); N убывает к нулю, а на
                // последнем шаге X == N (окно открывает весь остаток).
                val dayKeys = list.map { startOfDay(it.ts) }.distinct().sortedDescending()
                val shown = (3 * windows).coerceAtMost(dayKeys.size)
                val shownSet = dayKeys.take(shown).toHashSet()
                val nextSet = dayKeys.drop(shown).take(3).toHashSet()
                val visible = list.filter { startOfDay(it.ts) in shownSet }
                val nextChunk = list.count { startOfDay(it.ts) in nextSet }
                val hidden = list.size - visible.size
                val hasEarlier = dayKeys.size > shown
                LazyColumn(Modifier.weight(1f)) {
                    itemsIndexed(visible) { i, e ->
                        val day = logDay(e.ts)
                        val prevDay = if (i == 0) null else logDay(visible[i - 1].ts)
                        if (day != prevDay) DayDivider(day)
                        LogRow(e)
                    }
                    if (hasEarlier) {
                        item {
                            TextButton(
                                onClick = { windows++ },
                                modifier = Modifier
                                    .fillMaxWidth()
                                    .padding(vertical = 8.dp)
                                    .tvFocusHighlight(RoundedCornerShape(12.dp))
                            ) { Text("Показать более ранние ($nextChunk из $hidden)") }
                        }
                    }
                }
                Text(
                    "Журнал хранится только на устройстве",
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                    textAlign = TextAlign.Center,
                    modifier = Modifier.fillMaxWidth().padding(top = 8.dp, bottom = 16.dp)
                )
            }
        }
    }

    if (showClearConfirm) {
        AlertDialog(
            onDismissRequest = { showClearConfirm = false },
            title = { Text("Очистить журнал?") },
            text = { Text("Все записи журнала будут удалены без возможности восстановления.") },
            confirmButton = {
                TextButton(onClick = {
                    CheckLog.clear(context)
                    windows = 1
                    showClearConfirm = false
                    reloadKey++
                }) { Text("Очистить") }
            },
            dismissButton = {
                TextButton(onClick = { showClearConfirm = false }) { Text("Отмена") }
            }
        )
    }
}

// Разделитель дня: монохромная марка и дата справа от неё — единым блоком по
// центру страницы, выровнены по вертикали. Сбалансированно и не обрезается.
@Composable
fun DayDivider(dateText: String) {
    Row(
        Modifier.fillMaxWidth().padding(top = 20.dp, bottom = 10.dp),
        horizontalArrangement = Arrangement.Center,
        verticalAlignment = Alignment.CenterVertically
    ) {
        AppLogoMark(Modifier.size(26.dp))
        Spacer(Modifier.width(10.dp))
        Text(
            dateText,
            style = MaterialTheme.typography.titleMedium,
            fontWeight = FontWeight.Bold,
            color = MaterialTheme.colorScheme.onBackground,
            maxLines = 1
        )
    }
}

// Одна строка журнала: цветной маркер + вердикт (цвет по вердикту) и время
// справа; ниже — «сеть · оператор · источник» мелким приглушённым шрифтом.
@Composable
fun LogRow(e: LogEntry) {
    val color = verdictColors(e.verdict).content
    Row(Modifier.fillMaxWidth().padding(vertical = 6.dp), verticalAlignment = Alignment.Top) {
        Box(
            Modifier
                .padding(top = 7.dp, end = 10.dp)
                .size(8.dp)
                .background(color, CircleShape)
        )
        Column(Modifier.weight(1f)) {
            Row(verticalAlignment = Alignment.CenterVertically) {
                Text(
                    verdictLabel(e.verdict),
                    style = MaterialTheme.typography.bodyLarge,
                    fontWeight = FontWeight.SemiBold,
                    color = color,
                    modifier = Modifier.weight(1f)
                )
                Text(
                    DateFormat.format("H:mm", e.ts).toString(),
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant
                )
            }
            Text(
                logContextLine(e),
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant
            )
        }
    }
}

// Сворачиваемая карточка группы сайтов со строкой-сводкой («3/4 доступны»).
@Composable
fun GroupCard(title: String, rows: List<ProbeResult>, expanded: Boolean, onToggle: () -> Unit) {
    val ok = rows.count { it.ok }
    val checking = rows.any { it.checking }
    Surface(
        Modifier.fillMaxWidth().padding(top = 12.dp),
        shape = RoundedCornerShape(16.dp),
        color = MaterialTheme.colorScheme.surfaceVariant
    ) {
        Column(Modifier.padding(horizontal = 14.dp, vertical = 10.dp)) {
            Row(
                verticalAlignment = Alignment.CenterVertically,
                modifier = Modifier
                    .fillMaxWidth()
                    .tvFocusHighlight()
                    .clickable { onToggle() }
            ) {
                Column(Modifier.weight(1f)) {
                    Text(
                        title,
                        style = MaterialTheme.typography.labelLarge,
                        fontWeight = FontWeight.SemiBold,
                        color = MaterialTheme.colorScheme.onSurfaceVariant
                    )
                    Text(
                        if (checking) "проверка…" else "$ok/${rows.size} доступны",
                        style = MaterialTheme.typography.labelMedium,
                        color = MaterialTheme.colorScheme.onSurfaceVariant
                    )
                }
                Icon(
                    if (expanded) Icons.Filled.KeyboardArrowUp
                    else Icons.Filled.KeyboardArrowDown,
                    contentDescription = if (expanded) "Свернуть группу" else "Развернуть группу",
                    tint = MaterialTheme.colorScheme.onSurfaceVariant
                )
            }
            if (expanded) {
                Spacer(Modifier.height(4.dp))
                rows.forEach { ProbeRow(it) }
            }
        }
    }
}

// ---------- Экран настроек списков ----------

@Composable
fun SettingsScreen(onBack: () -> Unit) {
    val context = LocalContext.current
    var lists by remember { mutableStateOf(ProbeStore.load(context)) }

    // Системная кнопка «назад» возвращает на главный экран, а не закрывает приложение
    BackHandler { onBack() }

    fun apply(a: List<Probe>, b: List<Probe>, c: List<Probe>) {
        ProbeStore.save(context, a, b, c)
        lists = Triple(a, b, c)
    }

    Column(Modifier.fillMaxSize().padding(horizontal = 20.dp)) {
        Spacer(Modifier.height(10.dp))
        Row(verticalAlignment = Alignment.CenterVertically) {
            IconButton(
                onClick = onBack,
                // Сдвиг на 12dp влево компенсирует внутренние поля IconButton:
                // видимая стрелка встаёт на одну вертикаль с краем контента,
                // как принято для кнопки «назад».
                modifier = Modifier
                    .offset(x = (-12).dp)
                    .tvFocusHighlight(CircleShape)
            ) {
                Icon(
                    Icons.Filled.ArrowBack,
                    contentDescription = "Назад",
                    tint = MaterialTheme.colorScheme.onBackground
                )
            }
            Text(
                "Списки сайтов",
                style = MaterialTheme.typography.titleLarge,
                fontWeight = FontWeight.Bold,
                color = MaterialTheme.colorScheme.onBackground
            )
        }
        Text(
            "Изменения сохраняются сразу и действуют для ручной и фоновой проверки. " +
                "Вводите домен латиницей, например pikabu.ru.",
            style = MaterialTheme.typography.bodySmall,
            color = MaterialTheme.colorScheme.onSurfaceVariant,
            modifier = Modifier.padding(bottom = 4.dp)
        )
        LazyColumn(Modifier.weight(1f)) {
            item {
                EditableGroup(
                    "Белый список (эталон доступности)", lists.first,
                    confirmQuestion = { d ->
                        "Вы уверены, что сайт $d точно входит в белые списки? " +
                            "Если это не так, при ограничениях приложение может ошибочно " +
                            "решить, что интернет пропал целиком."
                    }
                ) { apply(it, lists.second, lists.third) }
            }
            item {
                EditableGroup(
                    "Обычный интернет (вне списка)", lists.second,
                    confirmQuestion = { d ->
                        "Вы уверены, что сайт $d обычно НЕ открывается при включённом " +
                            "белом списке в вашем регионе? Если он есть в списках, " +
                            "приложение может не заметить ограничения."
                    }
                ) { apply(lists.first, it, lists.third) }
            }
            item {
                EditableGroup(
                    "Заблокированные в РФ (контроль)", lists.third,
                    confirmQuestion = { d ->
                        "Вы уверены, что сайт $d заблокирован в РФ и не открывается " +
                            "в обычном интернете без VPN? Иначе приложение может " +
                            "ошибочно сообщать о включённом VPN."
                    }
                ) { apply(lists.first, lists.second, it) }
            }
            item {
                OutlinedButton(
                    onClick = {
                        ProbeStore.reset(context)
                        lists = ProbeStore.load(context)
                    },
                    shape = RoundedCornerShape(14.dp),
                    modifier = Modifier
                        .fillMaxWidth()
                        .padding(top = 16.dp, bottom = 24.dp)
                        .tvFocusHighlight(RoundedCornerShape(14.dp))
                ) {
                    Text("Сбросить к стандартным спискам")
                }
            }
        }
    }
}

@Composable
fun EditableGroup(
    title: String,
    probes: List<Probe>,
    confirmQuestion: (String) -> String,
    onChange: (List<Probe>) -> Unit
) {
    var input by remember { mutableStateOf("") }
    var error by remember { mutableStateOf<String?>(null) }
    var pending by remember { mutableStateOf<Probe?>(null) }

    Surface(
        Modifier.fillMaxWidth().padding(top = 12.dp),
        shape = RoundedCornerShape(16.dp),
        color = MaterialTheme.colorScheme.surfaceVariant
    ) {
        Column(Modifier.padding(horizontal = 14.dp, vertical = 10.dp)) {
            Text(
                title,
                style = MaterialTheme.typography.labelLarge,
                fontWeight = FontWeight.SemiBold,
                color = MaterialTheme.colorScheme.onSurfaceVariant
            )
            Spacer(Modifier.height(4.dp))
            probes.forEach { p ->
                Row(
                    Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.SpaceBetween,
                    verticalAlignment = Alignment.CenterVertically
                ) {
                    Text(
                        p.name,
                        style = MaterialTheme.typography.bodyLarge,
                        color = MaterialTheme.colorScheme.onSurface
                    )
                    IconButton(
                        modifier = Modifier.tvFocusHighlight(CircleShape),
                        onClick = {
                            if (probes.size <= 1) {
                                error = "В группе должен остаться хотя бы один сайт"
                            } else {
                                error = null
                                onChange(probes - p)
                            }
                        }) {
                        Icon(
                            Icons.Filled.Close,
                            contentDescription = "Удалить ${p.name}",
                            tint = MaterialTheme.colorScheme.onSurfaceVariant
                        )
                    }
                }
            }
            Row(verticalAlignment = Alignment.CenterVertically) {
                OutlinedTextField(
                    value = input,
                    onValueChange = { input = it; error = null },
                    placeholder = {
                        Text("домен, например pikabu.ru", fontSize = 14.sp)
                    },
                    singleLine = true,
                    modifier = Modifier.weight(1f)
                )
                Spacer(Modifier.width(8.dp))
                Button(
                    shape = RoundedCornerShape(12.dp),
                    modifier = Modifier.tvFocusHighlight(RoundedCornerShape(12.dp)),
                    onClick = {
                        val p = probeFromDomain(input)
                        when {
                            p == null -> error = "Похоже, это не домен. Пример: pikabu.ru"
                            probes.any { it.url == p.url } -> error = "Такой сайт уже есть в группе"
                            else -> {
                                error = null
                                pending = p
                            }
                        }
                    }) { Text("Добавить") }
            }
            error?.let {
                Text(
                    it,
                    color = dangerColor(),
                    style = MaterialTheme.typography.bodySmall,
                    modifier = Modifier.padding(top = 2.dp)
                )
            }
        }
    }

    // Подтверждение: неверно размещённый сайт ломает логику вердиктов,
    // поэтому перед добавлением переспрашиваем.
    pending?.let { p ->
        AlertDialog(
            onDismissRequest = { pending = null },
            title = { Text("Добавить ${p.name}?") },
            text = { Text(confirmQuestion(p.name)) },
            confirmButton = {
                TextButton(onClick = {
                    onChange(probes + p)
                    pending = null
                    input = ""
                }) { Text("Да, добавить") }
            },
            dismissButton = {
                TextButton(onClick = { pending = null }) { Text("Отмена") }
            }
        )
    }
}

@Composable
fun VerdictCard(state: ScanState) {
    // Короткие вердикты разбиты на две строки вручную — так карточка
    // читается как заголовок. Длинные переносятся сами.
    val text = when (state.verdict) {
        Verdict.NORMAL -> "Всё в норме:\nограничений не видно"
        Verdict.WHITELIST -> "Похоже, включён\nБЕЛЫЙ СПИСОК"
        Verdict.THROTTLED -> "Сайты открываются,\nно скорость вне белого списка почти нулевая"
        Verdict.NO_INTERNET -> "Интернет недоступен вообще"
        Verdict.VPN_OR_ABROAD -> "Открывается всё подряд: похоже, включён VPN или вы вне РФ"
        Verdict.UNKNOWN -> "Непонятная ситуация, попробуйте ещё раз"
        null -> if (state.running) "Проверяю…" else "Нажмите «Проверить»"
    }
    val colors = verdictColors(state.verdict)
    // Подпись с замерами — всегда, когда замер проводился (не только THROTTLED):
    // при NORMAL показывает, что скорость в норме и что замер реально работает,
    // при THROTTLED — асимметрию, ради которой вердикт поднят. Формат:
    // «вне списка B ~X · эталон A ~Y».
    // Замеры — каждый на своей строке: длинные имена сайтов (домен, добавленный
    // вручную, или «Википедия») больше не ломают общую строку с «·» посередине.
    // Тест (вне списка) сверху, эталон снизу.
    val speedTestLine = if (state.speedChecked)
        "${state.speedTestName} ~${speedHuman(state.speedTestKbits)}" else null
    val speedRefLine = if (state.speedChecked)
        "${state.speedRefName} ~${speedHuman(state.speedRefKbits)}" else null
    Surface(
        Modifier.fillMaxWidth(),
        shape = RoundedCornerShape(20.dp),
        color = colors.container
    ) {
        Column(
            Modifier.fillMaxWidth().padding(horizontal = 20.dp, vertical = 24.dp),
            horizontalAlignment = Alignment.CenterHorizontally
        ) {
            Text(
                text,
                color = colors.content,
                style = MaterialTheme.typography.titleLarge,
                fontWeight = FontWeight.SemiBold,
                textAlign = TextAlign.Center,
                lineHeight = 26.sp,
                modifier = Modifier.fillMaxWidth()
            )
            if (speedTestLine != null) {
                Spacer(Modifier.height(8.dp))
                Text(
                    speedTestLine,
                    color = colors.content,
                    style = MaterialTheme.typography.bodyMedium,
                    textAlign = TextAlign.Center,
                    modifier = Modifier.fillMaxWidth()
                )
                Text(
                    speedRefLine ?: "",
                    color = colors.content,
                    style = MaterialTheme.typography.bodyMedium,
                    textAlign = TextAlign.Center,
                    modifier = Modifier.fillMaxWidth()
                )
            }
            // Плашка «Помогите проекту» — только при ограничительных вердиктах
            // (белый список / скорость ограничена), где лог ценен. Заголовок и
            // кнопка по центру (Column уже центрирует). «Скрыть» прячет плашку
            // навсегда (log_invite_dismissed), по образцу блока оценки. Не push:
            // человек видит её, только когда сам упёрся в ограничение и открыл экран.
            if (state.verdict == Verdict.WHITELIST || state.verdict == Verdict.THROTTLED) {
                val ctx = LocalContext.current
                val prefs = remember { ctx.getSharedPreferences("netstatus", Context.MODE_PRIVATE) }
                var dismissed by remember { mutableStateOf(prefs.getBoolean("log_invite_dismissed", false)) }
                if (!dismissed) {
                    Spacer(Modifier.height(16.dp))
                    HorizontalDivider(
                        color = colors.content.copy(alpha = 0.25f),
                        modifier = Modifier.fillMaxWidth(0.9f)
                    )
                    Spacer(Modifier.height(12.dp))
                    Text(
                        "Помогите проекту — пришлите лог",
                        color = colors.content,
                        style = MaterialTheme.typography.bodyMedium,
                        textAlign = TextAlign.Center,
                        modifier = Modifier.fillMaxWidth()
                    )
                    Spacer(Modifier.height(10.dp))
                    OutlinedButton(
                        onClick = { sendLogToDeveloper(ctx) },
                        shape = RoundedCornerShape(12.dp),
                        colors = ButtonDefaults.outlinedButtonColors(contentColor = colors.content),
                        border = BorderStroke(1.5.dp, colors.content),
                        modifier = Modifier.tvFocusHighlight(RoundedCornerShape(12.dp))
                    ) { Text("Отправить лог разработчику") }
                    Spacer(Modifier.height(6.dp))
                    // Компактный «Скрыть» вместо TextButton: у кнопки своя высота,
                    // из-за неё снизу карточки получался отступ больше, чем сверху.
                    Text(
                        "Скрыть",
                        color = colors.content.copy(alpha = 0.7f),
                        style = MaterialTheme.typography.bodySmall,
                        modifier = Modifier
                            .clickable {
                                dismissed = true
                                prefs.edit().putBoolean("log_invite_dismissed", true).apply()
                            }
                            .padding(horizontal = 16.dp, vertical = 4.dp)
                    )
                }
            }
        }
    }
}

// Круглый значок статуса сайта: галочка (доступен) или крестик (недоступен).
// Кружок с контурной обводкой и мягкой заливкой — как в согласованном макете.
@Composable
fun StatusBadge(ok: Boolean) {
    val c = statusBadgeColors(ok)
    Box(
        Modifier
            .size(22.dp)
            .background(c.container, CircleShape)
            .border(1.5.dp, c.content.copy(alpha = 0.85f), CircleShape),
        contentAlignment = Alignment.Center
    ) {
        Icon(
            if (ok) Icons.Filled.Check else Icons.Filled.Close,
            contentDescription = if (ok) "Доступен" else "Недоступен",
            tint = c.content,
            modifier = Modifier.size(13.dp)
        )
    }
}

@Composable
fun ProbeRow(r: ProbeResult) {
    val uriHandler = LocalUriHandler.current
    val site = "https://" + URL(r.probe.url).host
    Row(
        Modifier.fillMaxWidth().padding(vertical = 3.dp),
        verticalAlignment = Alignment.CenterVertically
    ) {
        // Пока сайт проверяется — крутящийся индикатор на месте значка; как только
        // приходит ответ, checking=false и на его месте появляется галочка/крестик.
        if (r.checking) {
            Box(Modifier.size(22.dp), contentAlignment = Alignment.Center) {
                CircularProgressIndicator(
                    modifier = Modifier.size(16.dp),
                    strokeWidth = 2.dp,
                    color = MaterialTheme.colorScheme.primary
                )
            }
        } else {
            StatusBadge(r.ok)
        }
        Spacer(Modifier.width(8.dp))
        Text(
            r.probe.name,
            style = MaterialTheme.typography.bodyLarge,
            color = MaterialTheme.colorScheme.primary,
            modifier = Modifier
                .tvFocusHighlight()
                .padding(horizontal = 4.dp, vertical = 2.dp)
                .clickable { uriHandler.openUri(site) }
        )
        // weight(1f) отдаёт тексту всё оставшееся место, textAlign = End
        // прижимает к правому краю обе строки, если текст ошибки перенёсся.
        // «Болезненный» пинг (>= RED_MS) — красным и жирным: наглядно у самого
        // сайта, какой тормозит. Красный — акцент поверх читаемой цифры, плюс
        // жирность, чтобы сигнал различался и без различения оттенка (дальтонизм).
        val slow = r.ok && r.ms >= Scanner.RED_MS
        Text(
            if (r.checking) "проверка…" else if (r.ok) "${r.ms} мс" else r.note,
            style = MaterialTheme.typography.bodySmall,
            color = if (slow) MaterialTheme.colorScheme.error
                    else MaterialTheme.colorScheme.onSurfaceVariant,
            fontWeight = if (slow) FontWeight.Bold else null,
            textAlign = TextAlign.End,
            modifier = Modifier.weight(1f).padding(start = 8.dp)
        )
    }
}

// Расшифровка ошибок спрятана за значок ⓘ (по образцу чипа сети).
// Пометка про Instagram видна всегда — прятать её нельзя.
@Composable
fun Footnote(expanded: Boolean, onToggle: () -> Unit) {
    Column(Modifier.padding(top = 16.dp, bottom = 8.dp)) {
        Row(
            verticalAlignment = Alignment.CenterVertically,
            modifier = Modifier
                // Сдвиг на 4dp влево компенсирует внутренний отступ (padding ниже),
                // который нужен для рамки ТВ-фокуса: видимый текст встаёт
                // на одну вертикаль с краем контента и абзацами расшифровки.
                .offset(x = (-4).dp)
                .tvFocusHighlight()
                .clickable { onToggle() }
                .padding(horizontal = 4.dp, vertical = 2.dp)
        ) {
            Text(
                "Почему ошибки разные",
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant
            )
            Spacer(Modifier.width(4.dp))
            Icon(
                Icons.Filled.Info,
                contentDescription = if (expanded) "Скрыть расшифровку ошибок"
                    else "Показать расшифровку ошибок",
                tint = MaterialTheme.colorScheme.onSurfaceVariant,
                modifier = Modifier.size(16.dp)
            )
        }
        if (expanded) {
            // Иерархия отступов: абзацы одной темы (расшифровка ошибок)
            // ближе друг к другу (6dp), чем к соседней теме про Instagram (14dp).
            Text(
                "«Адрес не найден (DNS)» — оператор не сообщил адрес сайта, будто " +
                    "его не существует; «нет ответа (таймаут)» — запрос ушёл, но ответ " +
                    "так и не вернулся; «соединение сброшено» — подключение разорвано " +
                    "оборудованием оператора. Это три разных механизма блокировки.",
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
                modifier = Modifier.padding(top = 4.dp)
            )
            Text(
                "«Ошибка шифрования (TLS)» — защищённое соединение не установилось. " +
                    "На старых устройствах это обычно означает устаревшие системные " +
                    "сертификаты, а не блокировку — такой сайт не учитывайте в оценке.",
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
                modifier = Modifier.padding(top = 6.dp)
            )
        }
        Spacer(Modifier.height(14.dp))
        Text(
            "* Instagram принадлежит компании Meta, признанной экстремистской " +
                "организацией и запрещённой на территории РФ.",
            style = MaterialTheme.typography.bodySmall,
            color = MaterialTheme.colorScheme.onSurfaceVariant
        )
    }
}

// Векторный знак приложения («уши + глобус») без плитки-фона. Рисуется
// в Canvas: круги ушей и глобуса заливаются цветом ФОНА экрана, поэтому
// нижние дуги ушей корректно перекрываются глобусом (как в иконке), а
// видны только линии. Цвет линий берётся из темы (коричневый на светлой,
// светло-бежевый на тёмной) — знак сам подстраивается под тему.
@Composable
fun AppLogoMark(modifier: Modifier = Modifier) {
    val ink = MaterialTheme.colorScheme.primary
    val fill = MaterialTheme.colorScheme.background
    Canvas(modifier) {
        // Габарит знака в координатах иконки (viewport 220): x[18..202], y[44..180]
        val vbW = 184f; val vbH = 136f
        val scale = minOf(size.width / vbW, size.height / vbH)
        val ox = (size.width - vbW * scale) / 2f
        val oy = (size.height - vbH * scale) / 2f
        fun tx(x: Float) = ox + (x - 18f) * scale
        fun ty(y: Float) = oy + (y - 44f) * scale
        val sw6 = 6f * scale
        val sw4 = 4f * scale
        // уши (заливка фоном + контур)
        for (cx in listOf(52f, 168f)) {
            val c = Offset(tx(cx), ty(78f)); val r = 34f * scale
            drawCircle(fill, r, c)
            drawCircle(ink, r, c, style = Stroke(sw6))
        }
        // глобус поверх ушей
        val gc = Offset(tx(110f), ty(122f)); val gr = 58f * scale
        drawCircle(fill, gr, gc)
        drawCircle(ink, gr, gc, style = Stroke(sw6))
        // меридиан (эллипс), экватор, две широты — только линии
        val mrx = 26f * scale; val mry = 58f * scale
        drawOval(ink, topLeft = Offset(gc.x - mrx, gc.y - mry),
            size = Size(mrx * 2, mry * 2), style = Stroke(sw4))
        drawLine(ink, Offset(tx(52f), ty(122f)), Offset(tx(168f), ty(122f)), strokeWidth = sw4)
        drawPath(Path().apply {
            moveTo(tx(60f), ty(92f)); quadraticBezierTo(tx(110f), ty(72f), tx(160f), ty(92f))
        }, ink, style = Stroke(sw4))
        drawPath(Path().apply {
            moveTo(tx(60f), ty(152f)); quadraticBezierTo(tx(110f), ty(172f), tx(160f), ty(152f))
        }, ink, style = Stroke(sw4))
    }
}

@Composable
fun AppFooter(onOpenHelp: () -> Unit, scanTick: Long) {
    val uriHandler = LocalUriHandler.current
    val context = LocalContext.current
    val version = remember {
        try {
            context.packageManager.getPackageInfo(context.packageName, 0).versionName
        } catch (e: Exception) { "?" }
    }
    // Просьба об отзыве — ПО ТРИГГЕРУ и в ОКНЕ: показываем на 3-й, 4-й и 5-й
    // завершённой проверке (человек уже распробовал приложение). Если к 6-й
    // так и не кликнул — прячем сами, чтобы не надоедать. Клик по RuStore/GitHub
    // ставит review_dismissed и закрывает сразу. На ТВ не показываем вовсе —
    // оставить отзыв там неудобно (нет нормального браузера/клавиатуры).
    // scanTick = state.checkedAt: меняется после каждой проверки и заставляет
    // футер перечитать scan_count (иначе Compose мог бы пропустить рекомпозицию
    // и не показать/не скрыть карточку в нужный момент).
    val prefs = remember { context.getSharedPreferences("netstatus", Context.MODE_PRIVATE) }
    val isTv = remember { context.packageManager.hasSystemFeature(PackageManager.FEATURE_LEANBACK) }
    var reviewDismissed by remember { mutableStateOf(prefs.getBoolean("review_dismissed", false)) }
    val scanCount = remember(scanTick) { prefs.getInt("scan_count", 0) }
    val showReview = scanCount in 3..5 && !reviewDismissed && !isTv
    Column(
        Modifier.fillMaxWidth().padding(top = 14.dp, bottom = 24.dp),
        horizontalAlignment = Alignment.CenterHorizontally
    ) {
        // Карточка «нет рекламы» + просьба об отзыве. Показываем по триггеру
        // (см. showReview выше). Нажатие на любую кнопку прячет карточку навсегда.
        if (showReview) {
            ReviewCard(onEngaged = {
                prefs.edit().putBoolean("review_dismissed", true).apply()
                reviewDismissed = true
            })
            // Отступ до логотипа — только когда карточка показана.
            Spacer(Modifier.height(22.dp))
        }
        // Небольшой логотип приложения — ненавязчивая подпись бренда.
        // Векторный знак без плитки, подстраивается под тему. Тап —
        // открывает сайт приложения.
        AppLogoMark(
            modifier = Modifier
                .size(52.dp)
                .tvFocusHighlight()
                .clip(RoundedCornerShape(10.dp))
                .clickable(onClickLabel = "Открыть сайт приложения") {
                    uriHandler.openUri(SITE_URL)
                }
                .padding(6.dp)
        )
        Spacer(Modifier.height(22.dp))
        // Копирайт стоит ВЫШЕ ссылок намеренно: на Android TV прокрутка
        // следует за фокусом пульта и доезжает до последнего фокусируемого
        // элемента. Нефокусируемый копирайт ниже ссылок остался бы за краем.
        Text(
            "© 2026 · Dmitry Starosta",
            style = MaterialTheme.typography.bodySmall,
            color = MaterialTheme.colorScheme.onSurfaceVariant
        )
        Spacer(Modifier.height(2.dp))
        Text(
            "Версия $version · проверить обновления",
            style = MaterialTheme.typography.bodySmall,
            color = MaterialTheme.colorScheme.primary,
            modifier = Modifier
                .tvFocusHighlight()
                .padding(horizontal = 6.dp, vertical = 2.dp)
                .clickable { uriHandler.openUri(REPO_RELEASES) }
        )
        Spacer(Modifier.height(2.dp))
        // Значок ⓘ вместо «?» — единообразно с чипом сети и «Почему ошибки».
        Row(
            verticalAlignment = Alignment.CenterVertically,
            modifier = Modifier
                .tvFocusHighlight()
                .clickable { onOpenHelp() }
                .padding(horizontal = 6.dp, vertical = 2.dp)
        ) {
            Text(
                "Как остаться на связи",
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.primary
            )
            Spacer(Modifier.width(4.dp))
            Icon(
                Icons.Filled.Info,
                contentDescription = null,
                tint = MaterialTheme.colorScheme.primary,
                modifier = Modifier.size(16.dp)
            )
        }
    }
}

// Карточка «в приложении нет рекламы» с двумя одинаковыми по форме
// кнопками-ссылками: RuStore (отзыв и оценка) и GitHub (звезда репозиторию).
// Логотипы в родных цветах: иконка RuStore — как есть (Image, без тонировки),
// марка GitHub — тонируется темой (Icon + tint), чтобы быть видимой и на
// светлой, и на тёмной теме.
@Composable
fun ReviewCard(onEngaged: () -> Unit) {
    val uriHandler = LocalUriHandler.current
    Surface(
        Modifier.fillMaxWidth(),
        shape = RoundedCornerShape(18.dp),
        color = MaterialTheme.colorScheme.surfaceVariant
    ) {
        Column(Modifier.padding(16.dp)) {
            Text(
                "В приложении нет рекламы. Новые функции появляются благодаря " +
                    "вашим отзывам и письмам. Будем рады оценке.",
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant
            )
            Spacer(Modifier.height(12.dp))
            // Верхний ряд: RuStore слева, Google Play справа.
            Row {
                OutlinedButton(
                    onClick = { onEngaged(); uriHandler.openUri(RUSTORE_URL) },
                    shape = RoundedCornerShape(12.dp),
                    contentPadding = PaddingValues(horizontal = 10.dp, vertical = 8.dp),
                    modifier = Modifier.weight(1f).tvFocusHighlight(RoundedCornerShape(12.dp))
                ) {
                    Image(
                        painter = painterResource(R.drawable.ic_rustore),
                        contentDescription = null,
                        modifier = Modifier.size(20.dp)
                    )
                    Spacer(Modifier.width(8.dp))
                    Text("RuStore")
                }
                Spacer(Modifier.width(10.dp))
                OutlinedButton(
                    onClick = { onEngaged(); uriHandler.openUri(PLAY_URL) },
                    shape = RoundedCornerShape(12.dp),
                    contentPadding = PaddingValues(horizontal = 10.dp, vertical = 8.dp),
                    modifier = Modifier.weight(1f).tvFocusHighlight(RoundedCornerShape(12.dp))
                ) {
                    // Google Play — многоцветный логотип, НЕ тонируем (как RuStore).
                    Image(
                        painter = painterResource(R.drawable.ic_googleplay),
                        contentDescription = null,
                        modifier = Modifier.size(20.dp)
                    )
                    Spacer(Modifier.width(8.dp))
                    Text("Google Play")
                }
            }
            Spacer(Modifier.height(10.dp))
            // Ниже — GitHub на всю ширину.
            OutlinedButton(
                onClick = { onEngaged(); uriHandler.openUri(REPO_URL) },
                shape = RoundedCornerShape(12.dp),
                contentPadding = PaddingValues(horizontal = 10.dp, vertical = 8.dp),
                modifier = Modifier.fillMaxWidth().tvFocusHighlight(RoundedCornerShape(12.dp))
            ) {
                Icon(
                    painter = painterResource(R.drawable.ic_github),
                    contentDescription = null,
                    tint = MaterialTheme.colorScheme.onSurface,
                    modifier = Modifier.size(20.dp)
                )
                Spacer(Modifier.width(8.dp))
                Text("GitHub")
            }
        }
    }
}

// Открывает системный экран настроек ЭТОГО приложения (там на большинстве
// прошивок, включая MIUI/HyperOS, доступны «Автозапуск» и «Батарея»).
// Никаких данных не читаем и не меняем — только навигация; тумблеры жмёт
// сам пользователь. Разрешений не требует.
private fun openAppSettings(ctx: Context) {
    try {
        ctx.startActivity(
            Intent(
                Settings.ACTION_APPLICATION_DETAILS_SETTINGS,
                Uri.fromParts("package", ctx.packageName, null)
            ).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
        )
    } catch (_: Exception) {
        try {
            ctx.startActivity(
                Intent(Settings.ACTION_SETTINGS).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
            )
        } catch (_: Exception) { }
    }
}

// ---------- Онбординг первого запуска (v0.5.3) ----------

// Два шага: приветствие с ненавязчивым предложением фоновой проверки, затем
// «Как остаться на связи» (те же настройки телефона, что переоткрываются из
// подвала). «Позже» на первом шаге завершает онбординг без второго экрана.
@Composable
fun OnboardingFlow(onFinish: () -> Unit) {
    val context = LocalContext.current
    val prefs = remember { context.getSharedPreferences("netstatus", Context.MODE_PRIVATE) }
    var step by remember { mutableStateOf(1) }

    if (step == 1) {
        // Назад на первом экране = пропустить онбординг.
        BackHandler { onFinish() }
        OnboardingWelcome(
            onEnable = {
                // Включаем фоновую проверку и ведём на второй экран, где
                // пользователь сам разрешит уведомления (кнопка «Разрешить»)
                // и настроит батарею/автозапуск. Разрешение запрашиваем ТОЛЬКО
                // там — иначе статус «Разрешено» на втором экране не совпадал бы
                // с реальностью (запрос шёл из первого экрана мимо него).
                prefs.edit().putBoolean("bg_enabled", true).apply()
                scheduleBackground(context)
                step = 2
            },
            onLater = onFinish
        )
    } else {
        BackHandler { step = 1 }
        ConnectivityHelpScreen(onDone = onFinish, showBack = false)
    }
}

@Composable
fun OnboardingWelcome(onEnable: () -> Unit, onLater: () -> Unit) {
    Column(
        Modifier.fillMaxSize().padding(horizontal = 24.dp),
        horizontalAlignment = Alignment.CenterHorizontally
    ) {
        // Контент прокручивается: на маленьких экранах (напр. HTC U11) и при
        // крупном системном шрифте он больше не упирается в кнопку «Включить».
        // Кнопки «Включить»/«Позже» закреплены снизу (см. ниже).
        Column(
            Modifier
                .weight(1f)
                .fillMaxWidth()
                .verticalScroll(rememberScrollState()),
            horizontalAlignment = Alignment.CenterHorizontally
        ) {
        Spacer(Modifier.height(48.dp))
        AppLogoMark(Modifier.size(96.dp))
        Spacer(Modifier.height(16.dp))
        Text(
            "Белый список?",
            style = MaterialTheme.typography.headlineSmall,
            fontWeight = FontWeight.Bold,
            color = MaterialTheme.colorScheme.onBackground
        )
        Spacer(Modifier.height(8.dp))
        Text(
            "Покажет, что сейчас с интернетом: всё работает, включён белый " +
                "список или пропал сигнал.",
            style = MaterialTheme.typography.bodyLarge,
            color = MaterialTheme.colorScheme.onSurfaceVariant,
            textAlign = TextAlign.Center
        )
        Spacer(Modifier.height(24.dp))
        Surface(
            Modifier.fillMaxWidth(),
            shape = RoundedCornerShape(18.dp),
            color = MaterialTheme.colorScheme.surfaceVariant
        ) {
            Column(Modifier.padding(16.dp)) {
                Text(
                    "Фоновая проверка и уведомления",
                    style = MaterialTheme.typography.titleMedium,
                    fontWeight = FontWeight.SemiBold,
                    color = MaterialTheme.colorScheme.onSurface
                )
                Spacer(Modifier.height(8.dp))
                Text(
                    "Будем сами проверять состояние сети и предупредим, когда начнётся " +
                        "ограничение — даже если приложение закрыто. Можно включить " +
                        "сейчас или позже.",
                    style = MaterialTheme.typography.bodyLarge,
                    color = MaterialTheme.colorScheme.onSurfaceVariant
                )
            }
        }
            // Нижний отступ внутри прокрутки, чтобы карточка не прилипала к кнопке.
            Spacer(Modifier.height(20.dp))
        }

        // Кнопки закреплены снизу — всегда видны, не наезжают на текст.
        Button(
            onClick = onEnable,
            shape = RoundedCornerShape(14.dp),
            modifier = Modifier
                .fillMaxWidth()
                .height(52.dp)
                .tvFocusHighlight(RoundedCornerShape(14.dp))
        ) {
            Text(
                "Включить",
                style = MaterialTheme.typography.titleMedium,
                fontWeight = FontWeight.SemiBold
            )
        }
        TextButton(
            onClick = onLater,
            modifier = Modifier.padding(top = 2.dp, bottom = 20.dp).tvFocusHighlight()
        ) {
            Text("Позже")
        }
    }
}

// Экран «Как остаться на связи»: разрешение на уведомления + переход в
// системные настройки для автозапуска/батареи. Используется и как второй
// шаг онбординга (showBack=false, снизу кнопка «Готово»), и как
// переоткрываемая из подвала инструкция (showBack=true, сверху стрелка).
@Composable
fun ConnectivityHelpScreen(onDone: () -> Unit, showBack: Boolean) {
    val context = LocalContext.current
    val prefs = remember { context.getSharedPreferences("netstatus", Context.MODE_PRIVATE) }
    val isTv = remember { context.packageManager.hasSystemFeature(PackageManager.FEATURE_LEANBACK) }
    val initiallyGranted = Build.VERSION.SDK_INT < 33 ||
        context.checkSelfPermission(Manifest.permission.POST_NOTIFICATIONS) ==
        PackageManager.PERMISSION_GRANTED
    var granted by remember { mutableStateOf(initiallyGranted) }
    val permLauncher = rememberLauncherForActivityResult(
        ActivityResultContracts.RequestPermission()
    ) { ok -> if (ok) granted = true }

    BackHandler { onDone() }

    Column(Modifier.fillMaxSize().padding(horizontal = 20.dp)) {
        Spacer(Modifier.height(10.dp))
        // Заголовок закреплён СВЕРХУ (не скроллится) — только когда экран открыт
        // из подвала. Стиль один в один со «Списками сайтов»: стрелка со сдвигом
        // -12dp + название titleLarge Bold. Общий вид у всех экранов с «назад».
        if (showBack) {
            Row(verticalAlignment = Alignment.CenterVertically) {
                IconButton(
                    onClick = onDone,
                    modifier = Modifier.offset(x = (-12).dp).tvFocusHighlight(CircleShape)
                ) {
                    Icon(
                        Icons.Filled.ArrowBack,
                        contentDescription = "Назад",
                        tint = MaterialTheme.colorScheme.onBackground
                    )
                }
                Text(
                    "Как остаться на связи?",
                    style = MaterialTheme.typography.titleLarge,
                    fontWeight = FontWeight.Bold,
                    color = MaterialTheme.colorScheme.onBackground
                )
            }
            Spacer(Modifier.height(8.dp))
        }

        // Прокручиваемая область: весь длинный контент едет здесь, поэтому текст
        // больше не уезжает под кнопку, а блок отзыва достаётся скроллом. weight(1f)
        // отдаёт ей всё место между закреплённым заголовком и кнопкой «Готово».
        Column(
            Modifier
                .weight(1f)
                .verticalScroll(rememberScrollState())
        ) {
            // На онбординге (без стрелки «назад») крупный заголовок едет вместе
            // с контентом — это приветственный экран, прибивать нечего.
            if (!showBack) {
                Spacer(Modifier.height(20.dp))
                Text(
                    "Чтобы проверка не выключалась",
                    style = MaterialTheme.typography.headlineSmall,
                    fontWeight = FontWeight.Bold,
                    color = MaterialTheme.colorScheme.onBackground
                )
                Spacer(Modifier.height(8.dp))
            }
            Text(
                "Телефон может сам останавливать приложения, которые работают в " +
                    "фоне. Пара настроек — и «Белый список?» продолжит проверять " +
                    "состояние сети в фоне.",
                style = MaterialTheme.typography.bodyMedium,
                color = MaterialTheme.colorScheme.onSurfaceVariant
            )

        Surface(
            Modifier.fillMaxWidth().padding(top = 12.dp),
            shape = RoundedCornerShape(16.dp),
            color = MaterialTheme.colorScheme.surfaceVariant
        ) {
            Column(Modifier.padding(14.dp)) {
                Text(
                    "Уведомления",
                    style = MaterialTheme.typography.titleMedium,
                    fontWeight = FontWeight.SemiBold,
                    color = MaterialTheme.colorScheme.onSurface
                )
                Spacer(Modifier.height(4.dp))
                Text(
                    "Разрешите, чтобы получать предупреждение о начале ограничения.",
                    style = MaterialTheme.typography.bodyMedium,
                    color = MaterialTheme.colorScheme.onSurfaceVariant
                )
                Spacer(Modifier.height(8.dp))
                if (granted) {
                    Row(verticalAlignment = Alignment.CenterVertically) {
                        Icon(
                            Icons.Filled.Check,
                            contentDescription = null,
                            tint = verdictColors(Verdict.NORMAL).content,
                            modifier = Modifier.size(16.dp)
                        )
                        Spacer(Modifier.width(6.dp))
                        Text(
                            "Разрешено",
                            style = MaterialTheme.typography.bodyMedium,
                            fontWeight = FontWeight.Bold,
                            color = verdictColors(Verdict.NORMAL).content
                        )
                    }
                } else {
                    OutlinedButton(
                        onClick = {
                            if (Build.VERSION.SDK_INT >= 33)
                                permLauncher.launch(Manifest.permission.POST_NOTIFICATIONS)
                            else granted = true
                        },
                        shape = RoundedCornerShape(12.dp),
                        modifier = Modifier.tvFocusHighlight(RoundedCornerShape(12.dp))
                    ) { Text("Разрешить") }
                }
            }
        }

        Surface(
            Modifier.fillMaxWidth().padding(top = 12.dp),
            shape = RoundedCornerShape(16.dp),
            color = MaterialTheme.colorScheme.surfaceVariant
        ) {
            Column(Modifier.padding(14.dp)) {
                Text(
                    "Работа в фоне",
                    style = MaterialTheme.typography.titleMedium,
                    fontWeight = FontWeight.SemiBold,
                    color = MaterialTheme.colorScheme.onSurface
                )
                Spacer(Modifier.height(4.dp))
                Text(
                    "Откройте настройки приложения и разрешите автозапуск и работу " +
                        "без ограничений батареи.",
                    style = MaterialTheme.typography.bodyMedium,
                    color = MaterialTheme.colorScheme.onSurfaceVariant
                )
                Spacer(Modifier.height(8.dp))
                OutlinedButton(
                    onClick = { openAppSettings(context) },
                    shape = RoundedCornerShape(12.dp),
                    modifier = Modifier.tvFocusHighlight(RoundedCornerShape(12.dp))
                ) { Text("Открыть настройки") }
            }
        }

        Text(
            "На разных телефонах этот экран выглядит по-разному — это нормально. " +
                "Если что-то не открылось, найдите приложение в настройках вручную.",
            style = MaterialTheme.typography.bodyMedium,
            color = MaterialTheme.colorScheme.onSurfaceVariant,
            modifier = Modifier.padding(top = 14.dp)
        )

        // Блок «Помочь проекту» — отправка журнала разработчику. Отдельным блоком,
        // рядом с блоком оценки. Только из подвала (showBack), не на онбординге и
        // не на ТВ. Заметен не всем — но «замерщики» найдут.
        if (showBack && !isTv) {
            Spacer(Modifier.height(28.dp))
            Surface(
                Modifier.fillMaxWidth(),
                shape = RoundedCornerShape(16.dp),
                color = MaterialTheme.colorScheme.surfaceVariant
            ) {
                Column(Modifier.padding(14.dp)) {
                    Text(
                        "Помочь проекту",
                        style = MaterialTheme.typography.titleMedium,
                        fontWeight = FontWeight.SemiBold,
                        color = MaterialTheme.colorScheme.onSurface
                    )
                    Spacer(Modifier.height(4.dp))
                    Text(
                        "Если у вас включают белые списки — пришлите журнал проверок: " +
                            "по нему я настраиваю, как приложение распознаёт ограничения. " +
                            "Письмо откроется с уже вложенным файлом, останется нажать «Отправить».",
                        style = MaterialTheme.typography.bodyMedium,
                        color = MaterialTheme.colorScheme.onSurfaceVariant
                    )
                    Spacer(Modifier.height(8.dp))
                    OutlinedButton(
                        onClick = { sendLogToDeveloper(context) },
                        shape = RoundedCornerShape(12.dp),
                        modifier = Modifier.tvFocusHighlight(RoundedCornerShape(12.dp))
                    ) { Text("Отправить лог разработчику") }
                }
            }
        }

        // Блок «нет рекламы» + оценка — только из подвала (showBack), не на
        // онбординге: на первом запуске просить оценку ещё не о чем. Не на ТВ.
        // Клик ставит review_dismissed — тогда и карточка на главной не появится.
        if (showBack && !isTv) {
            Spacer(Modifier.height(28.dp))
            ReviewCard(onEngaged = {
                prefs.edit().putBoolean("review_dismissed", true).apply()
            })
        }

            // Нижний отступ внутри прокрутки, чтобы последний блок не прилипал
            // к краю (или к кнопке «Готово») при докрутке донизу.
            Spacer(Modifier.height(20.dp))
        }

        // Кнопка «Готово» ЗАКРЕПЛЕНА снизу (только на онбординге): всегда видна
        // и не наезжает на текст — текст теперь скроллится над ней.
        if (!showBack) {
            Spacer(Modifier.height(12.dp))
            Button(
                onClick = onDone,
                shape = RoundedCornerShape(14.dp),
                modifier = Modifier
                    .fillMaxWidth()
                    .height(52.dp)
                    .tvFocusHighlight(RoundedCornerShape(14.dp))
            ) {
                Text(
                    "Готово",
                    style = MaterialTheme.typography.titleMedium,
                    fontWeight = FontWeight.SemiBold
                )
            }
            Spacer(Modifier.height(20.dp))
        }
    }
}

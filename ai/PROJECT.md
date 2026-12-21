# PROJECT.md

Техническая документация проекта WhiteListCheck. Меняется редко.
Актуально на v0.6.2 (versionCode 20).

## Описание проекта

«Белый список?» — Android-приложение для диагностики режима «белого списка»
мобильного интернета в РФ. Определяет по доступности трёх групп сайтов
(плюс замер скорости/пинга вне списка, v0.6.2), что происходит с сетью:
норма / белый список / скорость ограничена (троттлинг) / нет интернета / VPN.

- Репозиторий: https://github.com/dmitrystarosta/WhiteListCheck
  (переименован из NetStatus; старые ссылки работают через редирект GitHub)
- Релизы: https://github.com/dmitrystarosta/WhiteListCheck/releases
- Сайт: https://belyjspisok.ru/
- RuStore: https://www.rustore.ru/catalog/app/ru.netstatus.app
- Почта проекта: belyjspisok@starosta.ru
- Лицензия: MIT, © 2026 Dmitry Starosta (шрифт Golos Text — OFL)
- Название приложения на устройстве: «Белый список?»
- Имя APK-файла: WhiteListCheck_v<версия>.apk

## Архитектура

Одна Activity (MainActivity), UI на Jetpack Compose, весь код в одном
Kotlin-файле (~3255 строк на v0.6.2). Виджет — на RemoteViews (Compose
в виджетах не работает в принципе). Логические блоки внутри MainActivity.kt
в порядке следования:

**Константы и модель данных**
- `REPO_RELEASES`, `RUSTORE_URL`, `REPO_URL`, `SITE_URL` — ссылки для
  подвала, кнопки «поделиться» и блока отзыва
- `Probe`, `ProbeResult`, `Verdict`, `ScanState` — модель. В ScanState
  есть поле `checkedAt` (время получения показанного результата) — нужно
  для синхронизации с виджетом, см. ниже — и `operator` (имя мобильного
  оператора, v0.5.4). `ProbeResult` имеет флаг `checking` (v0.5.4) — строка
  «проверяется», рисуется крутилкой до прихода ответа
- `Verdict` (v0.6.2) — enum из 6 значений: NO_INTERNET, WHITELIST, NORMAL,
  VPN_OR_ABROAD, UNKNOWN, **THROTTLED** («скорость ограничена»). THROTTLED
  добавлен ПОСЛЕДНИМ намеренно: вердикт хранится в prefs по `.name`, порядок
  старых значений менять нельзя. По смыслу THROTTLED — сиблинг WHITELIST
  (та же иконка/цвет): троттлинг до нуля вне списка = та же недоступность,
  только мягче.
- `LogEntry` (v0.6.0; расширен v0.6.2) — += `testKbits/refKbits/testMs/refMs`
  (скорость и медианный пинг вне списка/эталона; дефолт -1L). Ключи
  сериализации: `tk/rk/tp/rp`. Пишутся в «Историю» и CSV (10 колонок).

**Списки сайтов**
- `ProbeConfig` — встроенные списки (defaultA/B/C), константа
  REMOTE_CONFIG_URL и парсер JSON `{"a":[{"name","url"}],"b":[...],"c":[...]}`
  для будущего удалённого обновления (сейчас URL пуст)
- `ProbeStore` — пользовательские списки в SharedPreferences
  ("netstatus" / "custom_lists"); приоритет над REMOTE_CONFIG_URL
- `probeFromDomain` — разбор введённого домена в Probe

**Сканирование**
- `Scanner` — object: параллельные HEAD-запросы к favicon.ico
  (HttpURLConnection, таймаут 4000 мс, редиректы выкл.; «доступен» =
  получен любой HTTP-код), перевод исключений в русские сообщения
  (humanError), определение типа сети через ConnectivityManager /
  NetworkCapabilities (**TRANSPORT_VPN проверяется ПЕРВЫМ** — с Android 12
  VPN-сеть сообщает и нижележащий транспорт), вычисление вердикта
  по большинству
- **Детект троттлинга (v0.6.2), сигналы поверх доступности:**
  - `measureSpeed` → `rawMeasure`/`measureThroughput` — замер скорости вне
    списка: GET корня ПЕРВОЙ ответившей вне-списочной пробы (работает и с
    пользовательскими списками), чтение потока ≤ `SPEED_BUDGET_MS=3000 мс`
    и ≤ `SPEED_CAP_BYTES=512 КБ`, результат кбит/с (`bytes*8/ms`).
    **Near-zero фикс:** мало данных + потрачено время → низкая скорость,
    а не «неинформативно» (иначе жёсткий троттлинг до 5–7 КБ маскировался).
  - `applySpeedSignal` — флаг THROTTLED только если тест ≤ `SPEED_TEST_MAX_KBITS=500`,
    эталон (А) ≥ `SPEED_REF_MIN_KBITS=2000` и асимметрия ≥ `SPEED_ASYMMETRY=6×`.
    Скорость меряется ТОЛЬКО при ручной проверке/виджете (в фоне дорого
    по трафику).
  - `medianMs` (public) + `applyLatencySignal` — распознавание по асимметрии
    пинга (работает и в фоне, бесплатно): флаг если медиана Б ≥ `LAT_TEST_MIN_MS=1500`,
    медиана А ≤ `LAT_REF_MAX_MS=700` и Б ≥ `LAT_ASYMMETRY=5×` А. `RED_MS=1500` —
    порог покраснения «мс» у строки сайта.
- `object Hysteresis` (v0.6.2) — `settle()` (NEEDED=2): антифлап, вердикт
  меняется только после 2 подряд одинаковых результатов. **Только фон**
  (ручную проверку пользователь инициирует сам). Лечит скачки на слабом сигнале.

**Виджет (v0.5)**
- `StatusWidgetUpdater` — object: `update()` перерисовывает все
  размещённые виджеты по last_verdict + last_check_ts;
  `showChecking()` показывает спиннер на время проверки;
  `iconFor()` — вердикт → drawable; `scanPendingIntent()` — тап
- `StatusWidget` (AppWidgetProvider) — onUpdate (система) и onReceive
  (наш ACTION_WIDGET_SCAN = тап по виджету)
- `WidgetScanWorker` (CoroutineWorker) — разовая проверка по тапу;
  уведомлений НЕ шлёт, всегда пишет результат и обновляет виджет

**Фон**
- `CheckWorker` (CoroutineWorker) — периодическая проверка: пропускает
  «нет сети», сравнивает вердикт с сохранённым, при изменении шлёт
  уведомление (канал "netmode", PendingIntent через
  getLaunchIntentForPackage); на API 33+ проверяет POST_NOTIFICATIONS
- `scheduleBackground` / `cancelBackground` — PeriodicWorkRequest 15 мин,
  constraint NetworkType.CONNECTED, уникальное имя "netcheck",
  ExistingPeriodicWorkPolicy.UPDATE

**Оформление**
- `golosTypography()` — Typography на шрифте Golos Text (4 начертания)
- `isAppDark()` — FEATURE_LEANBACK (ТВ всегда тёмный) || системная тема
- `verdictColors`, `statusBadgeColors`, `warnColor`, `dangerColor`,
  `StatusColors` — палитра, ВСЕ завязаны на isAppDark()
- `AppTheme` — обёртка MaterialTheme
- `Modifier.tvFocusHighlight()` — подсветка фокуса D-pad
  (onFocusChanged ДО clickable, иначе не работает)

**UI (Composable)**
- `App` — держит ScanState и CoroutineScope сканирования, переключает
  главный экран / настройки
- `MainScreen` — закреплённые шапка и карточка вердикта + LazyColumn;
  функция runScan(); DisposableEffect с LifecycleEventObserver
  для синхронизации с виджетом
- `NetworkChip` — чип «Сеть: … ⓘ» с пояснениями
- `ShareVerdictButton` / `shareVerdict` — отправка вердикта в мессенджер
- `GroupCard` — сворачиваемая карточка группы со сводкой «N/M доступны»
- `SettingsScreen` / `EditableGroup` — экран «Списки сайтов»
- `VerdictCard`, `StatusBadge`, `ProbeRow` (кликабельное имя →
  LocalUriHandler), `Footnote` (расшифровка ошибок + сноска про Instagram)
- `AppLogoMark` (v0.5.2) — Canvas-знак «уши+глобус» без плитки: линии
  цветом primary, заливка кругов цветом фона (нижние дуги ушей
  перекрываются глобусом, видны только линии); адаптивен по теме
- `AppFooter` — логотип-ссылка на сайт (SITE_URL), версия из PackageManager
  (ссылка REPO_RELEASES), копирайт, `ReviewCard`, ссылка
  «Как остаться на связи ⓘ»
- `ReviewCard` (v0.5.3; `onEngaged` v0.5.4) — блок «в приложении нет рекламы»
  + две кнопки: RuStore (Image, ic_rustore.xml, без тонировки) и GitHub
  (Icon с tint по теме, ic_github.xml). Показ по триггеру (см. scan_count);
  в подвале главной и на «Как остаться на связи» из подвала; не на ТВ (v0.5.4)
- `OnboardingFlow` / `OnboardingWelcome` / `ConnectivityHelpScreen`
  (v0.5.3) — онбординг первого запуска и переоткрываемая из подвала
  инструкция; `openAppSettings` — переход в настройки приложения. Все длинные
  экраны прокручиваются (`weight(1f)+verticalScroll`), кнопки закреплены;
  на ТВ онбординг не показывается (v0.5.4). На «Как остаться на связи?»
  (v0.6.2) — кнопка «Отправить лог разработчику» (`sendLogToDeveloper`)
- `CheckSource` / `LogEntry` / `object CheckLog` (v0.6.0) — локальный лог
  проверок в SharedPreferences (JSON), хранение 30 дней; `HistoryScreen` +
  `LogRow` + `DayDivider` — экран «История» (цветные строки по вердикту,
  разделители дней, список новыми сверху); `shareLogCsv` (FileProvider,
  `file_paths.xml`) — выгрузка CSV. В v0.6.2 добавлены `prepareLogCsv`,
  `sendLogToDeveloper` (ACTION_SEND message/rfc822 на belyjspisok@starosta.ru
  с CSV во вложении), колонки скорости/пинга (CSV 10 колонок)
- **Плашка «Помогите проекту»** (v0.6.2) — inline на карточках вердиктов
  WHITELIST/THROTTLED: текст + кнопка «Отправить лог разработчику» + «Скрыть»
  (`log_invite_dismissed`). В `VerdictCard` скорость показана двумя
  центрированными строками (тест/эталон) под именами сайтов; `speedHuman`
  использует неразрывный пробел `\u00A0` перед единицами

## Ключевые решения по состоянию (не ломать)

- **ScanState и CoroutineScope сканирования живут в `App`,
  не в `MainScreen`** (v0.4.3). MainScreen покидает композицию при
  переходе в настройки: remember-состояние уничтожалось вместе
  с результатами, а scope отменялся — проверка обрывалась и
  running=true оставался навсегда («вечное Проверяю…»).
- **Раскрывашки — на rememberSaveable**, не remember (v0.4.2):
  LazyColumn уничтожает уехавшие за экран элементы.
- **Синхронизация с виджетом** (v0.5.1): виджет и фон пишут вердикт
  в prefs, но экран об этом не знает. На ON_RESUME сверяем
  last_check_ts с ScanState.checkedAt — если снаружи проверка новее
  И вердикт другой, перезапускаем runScan(). Совпадающий вердикт
  не трогаем. LocalLifecycleOwner берётся из
  androidx.compose.ui.platform (в Compose 1.7+ переехал
  в androidx.lifecycle.compose).
- **Онбординг — по флагу `onboarded` + `allowBackup="false"`** (v0.5.4,
  ЗАМЕНЯЕТ подход v0.5.3). Раньше показ определялся по
  `firstInstallTime == lastUpdateTime` — на части прошивок это давало `false`
  даже на чистой установке (и очистка данных не сбрасывала времена), из-за
  чего онбординг не появлялся. Теперь бэкап отключён в манифесте
  (`android:allowBackup="false"`) — prefs реально стираются при удалении/
  очистке и НЕ восстанавливаются, — а показ гейтится просто по флагу
  `onboarded` (+ `!isTv`). Чистая установка/очистка → онбординг; обновление
  поверх → нет. Разрешение уведомлений запрашивается только на 2-м экране
  онбординга (иначе статус «Разрешено» не совпадал бы с реальностью).
- **Оператор — отдельное поле `ScanState.operator`** (v0.5.4), НЕ склеивать
  в `networkType`: иначе ломается `when(networkType)` (цвет/пояснение чипа).
  Читать только когда `net == "мобильный интернет"` (на Wi-Fi с SIM метод
  вернул бы имя ложно). Тот же формат — в `shareVerdict`.
- **Живая индикация — обновления строк на Main-диспетчере** (v0.5.4):
  `runScan` засеивает сайты `checking=true` и апдейтит каждую строку по мере
  ответа пробы. `state = state.copy(...)` синхронный (без suspend) на
  Main-scope → параллельные апдейты не теряются. `scanGroup` (bulk) оставлен
  для фона/виджета, где поштучная индикация не нужна.
- **Счётчик отзыва `scan_count` — только пользовательские проверки** (v0.5.4):
  инкремент лишь в `runScan(countsForReview=true)` от кнопки «Проверить»;
  фон/виджет и тихая ON_RESUME-пересинхронизация (`countsForReview=false`)
  не считаются. Блок виден в окне `scan_count in 3..5`, прячется после 6 или
  по клику (`review_dismissed`).
- **`Verdict.THROTTLED` добавлять только В КОНЕЦ enum** (v0.6.2): вердикт
  хранится в prefs по `.name` — переупорядочивание сломает чтение сохранённых
  значений у существующих пользователей. Новые вердикты — всегда последними.
- **Скорость меряется только при ручной проверке/виджете, не в фоне** (v0.6.2):
  замер скорости — это ~1 МБ на проверку, в фоне (96 раз/сутки) это дорого по
  трафику. В фоне троттлинг ловится по асимметрии пинга (бесплатно, пинг и так
  измеряется). Не добавлять `measureSpeed` в `CheckWorker`.
- **Антифлап-гистерезис — только фон** (v0.6.2): `Hysteresis.settle` держит
  прежний вердикт до 2 подряд одинаковых. Ручную проверку НЕ гистерезить —
  пользователь ждёт мгновенной реакции на свой тап.

## SharedPreferences "netstatus"

| Ключ | Смысл |
|---|---|
| bg_enabled | включена ли фоновая проверка |
| last_verdict | имя последнего вердикта (Verdict.name) |
| last_check_ts | время последней проверки, мс — для виджета и синхронизации |
| custom_lists | пользовательские списки сайтов (JSON) |
| onboarded | показан ли онбординг первого запуска (v0.5.3) |
| scan_count | счётчик пользовательских проверок на главной — для триггера блока отзыва (v0.5.4) |
| review_dismissed | скрыт ли блок отзыва навсегда после клика по RuStore/GitHub (v0.5.4) |
| log_invite_dismissed | скрыта ли плашка «Помогите проекту / Отправить лог» на карточке вердикта (v0.6.2) |
| (лог проверок) | записи «Истории» хранит `object CheckLog` (JSON, 30 дней); в v0.6.2 запись += скорость/пинг (`tk/rk/tp/rp`) |

`last_verdict` / `last_check_ts` пишут все три пути проверки: ручная
(runScan), фоновая (CheckWorker) и виджет (WidgetScanWorker). `scan_count`
пишет только ручная проверка от кнопки (см. «Ключевые решения»).
Примечание: `allowBackup="false"` (v0.5.4) — эти prefs НЕ переживают
удаление/очистку данных и переустановку (бэкап отключён намеренно).

## Структура каталогов

```
WhiteListCheck/
├── .github/workflows/build.yml
├── app/
│   ├── build.gradle.kts
│   ├── proguard-rules.pro               # правила R8 (minify, v0.6.1)
│   └── src/main/
│       ├── AndroidManifest.xml
│       ├── java/ru/netstatus/app/MainActivity.kt   # ВЕСЬ код
│       └── res/
│           ├── drawable/ic_launcher.xml
│           ├── drawable/ic_rustore.xml             # синяя иконка RuStore
│           ├── drawable/ic_github.xml              # марка GitHub (Octocat)
│           ├── drawable/banner.xml                 # баннер Android TV
│           ├── drawable/widget_bg.xml
│           ├── drawable/widget_logo_normal.xml
│           ├── drawable/widget_logo_whitelist.xml
│           ├── drawable/widget_logo_vpn.xml
│           ├── drawable/widget_logo_nonet.xml
│           ├── drawable/widget_logo_neutral.xml
│           ├── font/golos_text_*.ttf               # regular/medium/semibold/bold
│           ├── layout/widget_status.xml
│           ├── xml/widget_info.xml
│           └── xml/file_paths.xml               # FileProvider для выгрузки CSV (v0.6.0)
├── fastlane/metadata/android/{ru-RU,en-US}/     # описания + changelogs/<vc>.txt для F-Droid
├── docs/badges/                     # картинки для README (кнопки, виджет)
├── build.gradle.kts
├── settings.gradle.kts
├── gradle.properties
├── LICENSE
├── FONT_LICENSE.txt
├── PRIVACY.md
├── README.md
├── AI_CONTEXT.md · PROJECT.md · STATE.md · TODO.md
```

## Описание основных файлов

- **MainActivity.kt** — весь код приложения (см. Архитектура).
- **AndroidManifest.xml** — разрешения INTERNET, ACCESS_NETWORK_STATE,
  POST_NOTIFICATIONS; label «Белый список?»; icon @drawable/ic_launcher;
  banner для ТВ; theme @android:style/Theme.Material.Light.NoActionBar;
  usesCleartextTraffic="false"; **`allowBackup="false"`** (v0.5.4 — prefs не
  восстанавливаются из системного бэкапа, показ онбординга предсказуем);
  **configChanges="uiMode|orientation|screenSize"** (смена темы и поворот
  не пересоздают Activity); LEANBACK_LAUNCHER + uses-feature required=false
  (Android TV); receiver StatusWidget с APPWIDGET_UPDATE и meta-data widget_info.
- **widget_status.xml** — разметка виджета. ТОЛЬКО RemoteViews-
  совместимые view: LinearLayout, ImageView (widget_icon), TextView
  (widget_time), ProgressBar (widget_progress, indeterminate, скрыт
  по умолчанию).
- **widget_info.xml** — 1×1 (minWidth/minHeight 40dp), resizeMode
  horizontal|vertical, updatePeriodMillis 30 мин (подстраховка;
  основные обновления шлёт приложение).
- **ic_launcher.xml** — векторная иконка «чебурнет» (глобус с ушами):
  фон #4E342E, заливка #6D4C41, контуры #FFCCBC, viewport 220.
  Без узнаваемого персонажа (авторские права). Для магазинов есть
  растровая icon_512.png из тех же координат.
- **app/build.gradle.kts** — versionCode/versionName; compileSdk 36,
  targetSdk 36, minSdk 26 (с ветки `sdk36`, v0.6.0); зависимости
  (Compose BOM, activity-compose, material3, coroutines,
  work-runtime-ktx); signingConfig "release", читающий
  keystore.properties из корня (файл создаётся только в CI из секретов);
  applicationId ru.netstatus.app; buildTypes.release: **minify ВКЛ**
  (`isMinifyEnabled = true` + `isShrinkResources = true` +
  `proguard-rules.pro`, с v0.6.1 — APK меньше, сборка F-Droid остаётся
  воспроизводимой), debuggable выкл.
- **gradle.properties** — android.useAndroidX=true, jvmargs, code style.
- **settings.gradle.kts** — rootProject.name = "netstatus"
  (внутреннее имя, наружу не видно).
- **README.md** — описание, «Когда пригодится» с ключевыми фразами
  для поиска, таблица групп, вердикты, виджет + легенда цветов,
  установка, сборка, планы, обратная связь, сноска про Instagram.

## Принцип работы приложения

1. Пользователь жмёт «Проверить», тапает виджет или срабатывает
   фоновый воркер.
2. Списки берутся из ProbeStore (пользовательские) или встроенные;
   если задан REMOTE_CONFIG_URL — попытка скачать свежие (не критично).
3. Параллельные HEAD-запросы ко всем сайтам трёх групп.
4. Подсчёт «большинства живых» в каждой группе → базовый вердикт.
   Затем сигналы троттлинга (v0.6.2): при ручной проверке/виджете —
   замер скорости вне списка (`applySpeedSignal`), всегда — асимметрия
   пинга (`applyLatencySignal`); если вне списка near-zero при здоровом
   эталоне → вердикт `THROTTLED` «скорость ограничена». Цветная карточка;
   вердикт, время, скорость/пинг пишутся в prefs и лог, виджет
   перерисовывается.
5. Фон: `applyLatencySignal` (пинг) + `Hysteresis.settle` (антифлап);
   вердикт сравнивается с прошлым; отличие → push-уведомление.
6. Возврат в приложение: если снаружи была более свежая проверка
   с другим вердиктом — экран сам перепроверяет сеть.

## Процесс сборки

Локальная сборка не используется. Всё собирает GitHub Actions на каждый
push в main (плюс ручной запуск workflow_dispatch). Готовый APK —
в Artifacts сборки. Релиз оформляется вручную через GitHub Releases
(тег vX.Y.Z, приложить APK, Set as the latest release).

## GitHub Actions (.github/workflows/build.yml)

1. checkout, JDK 17 (temurin)
2. Prepare keystore: `echo "$KEYSTORE_BASE64" | base64 -d > release.jks`;
   генерация keystore.properties (storeFile=../release.jks + пароли/алиас
   из секретов)
3. Build: если нет gradlew — `gradle wrapper --gradle-version 8.7`;
   `./gradlew assembleRelease`
4. Rename: app-release.apk → WhiteListCheck_v<версия>.apk
   (archivesBaseName в Gradle не работает — не повторять)
5. upload-artifact

Секреты: KEYSTORE_BASE64, KEYSTORE_PASSWORD, KEY_ALIAS, KEY_PASSWORD.

## Подпись APK

- Release-ключ: локально у владельца C:\AndroidKeys\whitelistcheck-release.jks,
  алиас whitelistcheck, RSA 4096, validity 10000 дней; копия файла и пароль —
  в облаке владельца. Пароль ключа = паролю хранилища.
  Один и тот же ключ служит upload-ключом И app signing key в Google Play
  (там он показан как SHA-256 `5844d6…` и SHA-1 `FB:7B:97…`), и значится
  в `AllowedAPKSigningKeys` F-Droid. То есть подпись действительно единая.
- В CI ключ восстанавливается из секрета KEYSTORE_BASE64.
- История: первый ключ скомпрометирован (keystore.properties с паролями
  закоммичен в публичный репозиторий) и заменён 06.07.2026. Правило:
  ключи и пароли в репозиторий не попадают никогда; git хранит историю.
- Потеря ключа = невозможность обновлять приложение в магазине.
- Из-за смены ключа обновление поверх версий ≤0.2 невозможно —
  старую версию нужно удалять.

## Особенности публикации в RuStore

- Аккаунт физлица: бесплатно, вход через VK ID, верификация по паспорту
  (фото + лицо), без УКЭП. Аккаунт зарегистрирован и верифицирован.
- Требуется: release-подписанный APK, иконка 512×512, минимум
  2 скриншота, краткое + полное описание, ссылка на политику
  конфиденциальности, категория (Инструменты), возраст (0+).
- versionCode должен строго расти; занятый номер магазин отклонит.
- Скриншоты для карточки подготовлены БЕЗ упоминания Instagram
  (обрезаны выше блока «Заблокированные в РФ») — чтобы не смущать
  модерацию. В описании карточки заблокированные ресурсы тоже
  не называются: «контрольная группа ресурсов с ограниченной
  доступностью».
- Консоль: console.rustore.ru. Модерация — от часов до пары дней.

## Публикация в F-Droid

**Опубликовано 20.11.2026:** https://f-droid.org/packages/ru.netstatus.app/
(v0.6.1, versionCode 19). MR !46918 смёржен мейнтейнером linsui 16.11.2026.

Каталог F-Droid — отдельный GitLab-репозиторий gitlab.com/fdroid/fdroiddata;
приложение добавлено через merge request (!46918), файл метаданных
metadata/ru.netstatus.app.yml. F-Droid собирает приложение из исходников САМ,
из строго указанного коммита (commit:), и при совпадении с публичным релизом
раздаёт APK с подписью автора (reproducible build). Для этого в репозиторий
закоммичен Gradle wrapper (иначе сборка падает: «No suitable gradle version»).
Обновления теперь идут автоматически по тегам (`UpdateCheckMode: Tags`); рецепт
трогать не нужно, пока не меняется структурное. Примечание: поле `AutoName` в
рецепте оставить — мейнтейнер его сознательно вернул. История, правила, хроника
финального ревью и текущий yml — в ai/FDROID.md.

## История принятых технических решений

- **Однофайловый код** — осознанно: владелец правит файлы через
  веб-GitHub, один файл проще заменять целиком.
- **HttpURLConnection вместо OkHttp** — ноль лишних зависимостей.
- **HEAD к favicon.ico, «жив = любой HTTP-ответ»** — отличает реальную
  доступность (TLS + ответ) от DNS-заглушек и сбросов соединения.
- **Вердикт по большинству** — один лежащий сайт не даёт ложной тревоги.
- **Тема @android:style/...** — библиотека тем Material3 не подключена;
  две сборки падали на Theme.Material3.DayNight.NoActionBar.
- **material-icons-extended не подключать** — тяжёлый; в базовом наборе
  нет Icons.Filled.Cancel (используются Check/Close).
- **gradle.properties добавлен после падения** checkDebugAarMetadata
  (android.useAndroidX=true).
- **Имя пакета ru.netstatus.app сохранено** при переименовании
  репозитория: смена пакета = другое приложение для Android.
- **Иконка вектором в XML** — рисуется текстом через веб-редактор,
  весит <1 КБ, масштабируется.
- **Ошибки по-русски + сноска** — вместо имён исключений; три разных
  механизма блокировок наглядно различимы.
- **МосКостюмер добавлен в группу B, затем удалён** (v0.2) — слишком
  нишевый сайт. **Drive2 и Banki.ru убраны** (v0.2.1) — открывались
  при белом списке.
- **VPN проверяется первым** в networkType (v0.4.1) — с Android 12
  VPN-сеть сообщает и нижележащий транспорт.
- **Виджет: абсолютное время вместо относительного счётчика** (v0.5) —
  RemoteViews статичен, счётчику нужна перерисовка каждую минуту,
  MIUI её душит → вечное «сейчас». Часы верны без обновлений.
- **Тап по виджету = проверка, а не открытие приложения** (v0.5) —
  иначе виджет дублирует иконку. Двухзонный тап (верх/низ) рассмотрен
  и отклонён (22.07.2026): на 1×1 мишени слишком мелкие и зоны
  не обозначены.
- **PendingIntent через getLaunchIntentForPackage** (v0.5) — прямой
  Intent(MainActivity) открывал приложение в сброшенном виде.
- **Секреты GitHub + assembleRelease в CI** — после инцидента
  с утечкой паролей.
- **Google Play — ОПУБЛИКОВАНО (05.10.2026, телефоны + Android TV)**: аккаунт создан, приложение
  заведено, приоритет по-прежнему RuStore. Ключевое решение — **отдать
  Google свой ключ подписи** (Play App Signing через PEPK), а не
  разрешать генерацию нового: иначе Play-версия стала бы отдельным
  приложением с другой подписью, и пользователь не смог бы переставить
  его между RuStore и Play без удаления. Второе решение — отключить
  automatic protection (проверку источника установки): она подталкивает
  пользователей из других магазинов в Play, что противоречит
  распространению через RuStore/F-Droid/GitHub. Ради Play поднят
  targetSdk до 36 (требование Play с 31.08.2026) — оно же затронуло
  все каналы, но им не мешает. Детали — ai/GOOGLEPLAY.md.
  На горизонте 2027 — глобальная верификация Android-разработчиков
  Google даже для sideload (следить за новостями).
- **Кнопка батареи/автозапуска — переход в настройки приложения**
  (ACTION_APPLICATION_DETAILS_SETTINGS, fallback ACTION_SETTINGS) без
  спец-разрешения (v0.5.3): прямой MIUI-автозапуск ненадёжен, а
  REQUEST_IGNORE_BATTERY_OPTIMIZATIONS Google Play ограничивает. Статус
  автозапуска MIUI прочитать нельзя (нет API) → кнопка-действие, а не
  статус «Настроено».
- **Логотипы отзыва — официальные ассеты** (v0.5.3): RuStore синий
  (Image без тонировки), GitHub Octocat (Icon с tint по теме);
  перекраска брендов в один цвет ломает гайдлайны.

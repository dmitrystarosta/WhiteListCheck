# FDROID.md

История и правила публикации «Белый список?» (ru.netstatus.app) в F-Droid.
Отдельный документ, потому что процесс F-Droid сильно отличается от RuStore/GitHub.
Последнее обновление: 21.12.2026 (выпущен тег `v0.6.2` — F-Droid подхватит сам).

**Статус: ОПУБЛИКОВАНО, дальше обновления автоматические.** 20.11.2026
приложение появилось в каталоге F-Droid:
https://f-droid.org/packages/ru.netstatus.app/ — первая версия **0.6.1
(versionCode 19)**, собрана F-Droid из исходников с воспроизводимой сборкой
и подписью автора. MR !46918 смёржен мейнтейнером linsui 16.11.2026; сборка
и публикация — 20.11.2026. Хроника финального ревью — в конце документа.

**21.12.2026 — выпущен тег `v0.6.2` (versionCode 20).** Рецепт НЕ трогаем:
при `UpdateCheckMode: Tags` + `AutoUpdateMode: Version` бот F-Droid сам
обнаружит новый тег, соберёт его (воспроизводимо, из закоммиченного wrapper)
и обновит `CurrentVersion`/`CurrentVersionCode`. Сборка занимает несколько
дней. Со стороны разработчика — ничего делать не нужно (changelog `20.txt`
в fastlane уже лежит в теге). Так же будет и со всеми будущими тегами.

---

## Что и где

- **Каталог F-Droid — это отдельный GitLab-репозиторий** `gitlab.com/fdroid/fdroiddata`
  (НЕ GitHub с исходниками). Приложение добавляется туда через merge request.
- **MR:** `!46918` — `gitlab.com/fdroid/fdroiddata/-/merge_requests/46918`
- **Форк:** `gitlab.com/dmitrystarosta/fdroiddata`, ветка `ru.netstatus.app`
- **Файл метаданных:** `metadata/ru.netstatus.app.yml` (в форке, ветка `ru.netstatus.app`)
- **Отпечаток сертификата подписи (публичный, не секрет):**
  `5844d644b893d299a59cf2ccdc97937eddcadcb635c4afebd8d2b3c0f7e90933`
- **Ключевой коммит сборки (опубликован):** тег `v0.6.1` =
  `9232b7b4e6e37f4bd619972310ccb12978733570` (versionCode 19) — из него собран
  публичный `WhiteListCheck_v0.6.1.apk`, и его же собрал F-Droid ⇒ сборка
  воспроизводима, приложение идёт **с подписью автора**. В `commit:` указан
  ПОЛНЫЙ ХЭШ (не имя тега).
  (Предыдущие рецепты: `b159c5d` для 0.6.0, `8c38195` для 0.5.5, `3db0b191…` для 0.5.4.)
- **Участники MR:** `linsui` — мейнтейнер F-Droid (ведёт MR, запускает
  настоящие пайплайны); `duckniii/seeker` — репортёр заявки RFP (советы).

## Как устроена сборка в F-Droid (важно понимать)

- F-Droid **собирает приложение из исходников сам**, на своих серверах, из
  **строго указанного коммита** (`commit:` в yml). Он НЕ запускает твой
  GitHub Actions и НЕ берёт «последний main» — только вмороженный коммит.
- Метаданные для карточки (иконка, скриншоты, описания, changelog) F-Droid
  читает **из того же собираемого коммита** — значит они должны лежать в нём.
- **Настоящие пайплайны** идут в проекте `fdroid/fdroiddata` и запускаются
  мейнтейнером (linsui). **Пайплайны на твоём форке (`bdpiwatcher/Data`)
  всегда красные с «0 jobs» и баннером «verify your account» — это ШУМ**
  (неверифицированный аккаунт GitLab, раннеров нет). **Верифицироваться НЕ надо.**
  Форк-письма «Failed pipeline … 0 failed jobs» просто игнорировать.

## Пройденный путь (кратко)

1. **Сборка падала:** `No suitable gradle version found`. Причина — Gradle
   wrapper генерировался в CI и не коммитился в репозиторий. **Фикс:**
   закоммичены `gradle/wrapper/` + `gradlew`/`gradlew.bat`. (Теперь в
   `build.yml` шаг `if [ ! -f gradlew ]; then gradle wrapper …` пропускается —
   CI использует закоммиченный wrapper 8.7, тот же, что и F-Droid.)
2. Добавлены fastlane-метаданные (иконка, скриншоты, описания en-US + ru-RU,
   changelog'и) и сборочный коммит переведён на тот, где они есть.
3. **Война с CRLF (`^M`):** веб-редактор GitLab + буфер обмена Windows
   постоянно вставляли CRLF, ломая джоб `fdroid rewritemeta`. **РЕШЕНИЕ:
   yml редактировать ТОЛЬКО через кнопку «Replace»** (загрузка готового
   файла), НЕ копипастом. Контроль: размер файла (LF-версия меньше на число
   строк).
4. **Метаданные-джобы починены:** `rewritemeta` (LF + перевод строки в конце),
   `schema validation` (`AutoUpdateMode` только `Version`, регэксп
   `^(None|Version( \+.+)?)$`; `Version v%v` — невалидно), `checkupdates`
   (`AutoName: Белый список?` авто-выводится инструментом — должен присутствовать).
5. **Reproducible builds:** linsui попросил — добавлены `Binaries` +
   `AllowedAPKSigningKeys`.
6. **Воспроизводимость сошлась.** Единственное расхождение было — зашитый
   git-коммит в `META-INF/version-control-info.textproto` (AGP 8.3+ вшивает
   его в APK). Решение: публичный APK и сборка F-Droid должны быть из ОДНОГО
   коммита. Сейчас оба из `3db0b191` → совпадает.
7. Категории по совету ревью: `Connectivity` + `Network Analyzer` (обе валидны).
8. linsui пометил MR `review-requested` + `reproducible-builds`, снял
   `waiting-on-response`, написал: «This MR is mostly ready. We'll test it
   later. If everything works well we'll merge it» и предупредил, что очередь
   длинная.

## Текущее состояние (10.10.2026)

- 🔄 **10.10.2026 рецепт синхронизирован с v0.6.0**: блок `Builds` →
  `versionName: 0.6.0 / versionCode: 18 / commit:` полный хэш
  `b159c5d876f5ea7beb874a770af34e1ff1d347c1`, `CurrentVersion: 0.6.0`,
  `CurrentVersionCode: 18`. Блок 0.5.5 заменён (на F-Droid ещё ничего
  не опубликовано — копить незачем). Changelog'и `18.txt` (ru+en) лежат
  в теге `v0.6.0`. Залито через «Replace», оставлен комментарий в MR.
  Метка `waiting-for-upstream`; ждём linsui (не пинговать).
- ✅ Все настоящие джобы F-Droid были зелёные на 0.5.4 (`fdroid build`,
  `rewritemeta`, `schema validation`, `checkupdates`, `lint`).
- 🔄 **05.09.2026 рецепт синхронизирован с v0.5.5** (по правилу linsui,
  см. ниже): в `Builds:` блок 0.5.4 ЗАМЕНЁН на 0.5.5 (публикации ещё не было,
  держать старую сборку незачем), `versionCode: 17`, `CurrentVersion: 0.5.5`,
  `CurrentVersionCode: 17`. В `commit:` указано **имя тега `v0.5.5`**, а не
  хэш — F-Droid его разрешает, и `checkupdates` при `AutoUpdateMode: Version`
  сам подставляет в будущие блоки именно имена тегов.
- ✅ Changelog'и добавлены в репозиторий приложения:
  `fastlane/metadata/android/ru-RU/changelogs/17.txt` и `en-US/changelogs/17.txt`.
  **Важно:** они попали в коммит `8c38195`, на который и переставлен тег.
- ⏳ **Осталось только ждать** прогона и мёржа. Настоящий пайплайн запускает
  linsui; форк-пайплайны красные всегда (0 jobs) — это шум.

## Правило linsui на время ожидания

**«If you release a new version please update this MR».** То есть если
выпускаешь новую версию ДО мёржа — обнови MR (через Replace): `commit:` на
новый тегированный коммит, `versionCode`, `CurrentVersion`, `CurrentVersionCode`,
плюс changelog для новой версии в fastlane. Иначе при мёрже F-Droid опубликует
старую 0.5.4. Новые версии F-Droid-сборку НЕ ломают (собирается вмороженный
коммит), просто синхронизируй MR.

## Как делать будущие версии воспроизводимыми (0.6.0 и далее)

Gradle wrapper уже в репозитории — круг «нет wrapper'а» разомкнут. Рецепт:
1. Поднять `versionCode`/`versionName`, выпустить **тег** на коммите, где
   wrapper уже лежит.
2. GitHub Actions соберёт и выложит `WhiteListCheck_v<версия>.apk` из этого
   тега (APK зашьёт хэш тегированного коммита).
3. В MR обновить build-блок: `versionName`, `versionCode`, `commit:` = хэш
   **того же** тегированного коммита; `CurrentVersion`/`CurrentVersionCode`.
4. F-Droid соберёт тот же коммит → зашитый git-хэш совпадёт → воспроизводимо
   автоматически. Ничего в `build.gradle.kts` менять не нужно.

## Безопасность ключа (критично)

Теперь приложение раздаётся **с подписью автора** (не F-Droid). Потеря
keystore = невозможность обновлять приложение во ВСЕХ каналах (F-Droid,
RuStore, GitHub) + пользователям придётся переустанавливать. Нужен
**восстанавливаемый бэкап**: файл `.jks` + пароли (store/key) минимум в двух
независимых местах (менеджер паролей и/или вторая флешка в другом месте).
**GitHub Secrets — НЕ бэкап** (оттуда ключ прочитать обратно нельзя).
Текущее хранение ключа — см. PROJECT.md → «Подпись APK».

## Грабли и уроки (чтобы не наступить снова)

- **yml редактировать ТОЛЬКО через GitLab «Replace»** (загрузка файла), не
  копипастом — иначе CRLF (`^M`) ломает `rewritemeta`. Проверка байтов до
  пайплайна экономит цикл ожидания.
- **Форк-пайплайны и форк-письма («0 failed jobs», «verify your account») —
  шум.** Настоящие сборки — в `fdroid/fdroiddata`, запускает linsui.
  Верифицировать GitLab-аккаунт НЕ требуется.
- **Не дёргать linsui без повода** — это не ускоряет очередь. Он сам придёт,
  когда дойдёт черёд.
- `AutoUpdateMode` только `Version` (не `Version v%v`).
- `AutoName: Белый список?` — должен присутствовать (иначе `checkupdates` падает).
- F-Droid читает fastlane-метаданные из собираемого коммита. **Следствие:
  changelog `<versionCode>.txt` должен лежать в репозитории ДО тегирования.**
  В v0.5.5 забыли — changelog'и легли в main уже после тега, пришлось удалять
  релиз, потом тег (в таком порядке: пока релиз опубликован, «Delete tag»
  неактивен) и создавать заново на нужном коммите. Тег в GitHub переставить
  нельзя, только пересоздать.
- **В `commit:` можно указывать имя тега** (`v0.5.5`), не только хэш. Это
  согласуется с `AutoUpdateMode: Version`: `checkupdates` сам подставляет
  имена тегов в новые build-блоки.

## Итоговый файл metadata/ru.netstatus.app.yml (текущий)

```yaml
Categories:
  - Connectivity
  - Network Analyzer
License: MIT
AuthorName: Dmitry Starosta
SourceCode: https://github.com/dmitrystarosta/WhiteListCheck
IssueTracker: https://github.com/dmitrystarosta/WhiteListCheck/issues
Changelog: https://github.com/dmitrystarosta/WhiteListCheck/releases

AutoName: Белый список?

RepoType: git
Repo: https://github.com/dmitrystarosta/WhiteListCheck.git
Binaries: 
  https://github.com/dmitrystarosta/WhiteListCheck/releases/download/v%v/WhiteListCheck_v%v.apk

Builds:
  - versionName: 0.6.1
    versionCode: 19
    commit: 9232b7b4e6e37f4bd619972310ccb12978733570
    subdir: app
    gradle:
      - yes

AllowedAPKSigningKeys: 5844d644b893d299a59cf2ccdc97937eddcadcb635c4afebd8d2b3c0f7e90933

AutoUpdateMode: Version
UpdateCheckMode: Tags
CurrentVersion: 0.6.1
CurrentVersionCode: 19
```

---

## Хроника финального ревью (ноябрь 2026)

MR !46918 прошёл ещё один раунд ревью у мейнтейнера `linsui` перед мёржем:

1. **«Set English as the default language».** linsui на китайской системе видел
   русский. Разобрались: английский (en-US) в fastlane уже был и был дефолтом
   каталога. Причина русского имени — нелокализованное поле `AutoName: Белый
   список?` в рецепте. Сначала его убрали.
2. **«Nope, the UI is Russian».** Уточнение: интерфейс приложения русский.
   Это by design (аудитория — РФ), F-Droid английский UI не требует. Договорились
   оставить русский UI, в описании это уже помечено (первая строка en-US
   full_description). Английский UI — в роадмапе (v0.7.x), не блокер.
3. **linsui сам вернул `AutoName: Белый список?`** своим suggested change —
   в современном fdroidserver это поле не перебивает локализованное имя
   (используется только для сообщений `checkupdates`). Применили его правку
   кнопкой «Apply suggestion» (серверный коммит, LF — без риска CRLF).
   **Вывод на будущее: `AutoName` НЕ удалять — linsui хочет его в рецепте.**
4. **Мёрж:** linsui влил MR 16.11.2026. **Публикация в каталоге:** 20.11.2026.

**Дальнейшие обновления — автоматически:** новый тег с новым versionCode на
GitHub → `checkupdates` (`UpdateCheckMode: Tags`) подхватит сам. Рецепт трогать
не нужно, пока не меняется что-то структурное.

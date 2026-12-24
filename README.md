# Сайт Ірини Ліннік

Статический сайт в `docs/` публикуется через GitHub Pages.
Сервер на Kotlin/Ktor (`src/main/kotlin/`) ведёт каталог, принимает заявки
и отправляет объявления из Telegram с фотографиями из Google Drive в TikTok и Threads.

## Локальный запуск

Выполняйте команды из корня проекта в PowerShell. Для сайта нужен Python 3,
для сервера — JDK 21, для проверок сайта и генерации sitemap — Node.js.

```powershell
python -m http.server 4173 --directory docs
```

Откройте [сайт](http://localhost:4173). Для работы каталога запустите сервер в другом терминале.
Клиент [data.js](docs/js/data.js) обращается к `http://localhost:8080`.
В [примере настроек](settings.example.json) указан порт `8383`. Для локальной работы
задайте `serverPort` равным `8080` или укажите адрес API в метатеге `catalog-api`.

## Настройка сервера

При первом запуске создайте только недостающие файлы.

```powershell
if (!(Test-Path settings.json)) { Copy-Item settings.example.json settings.json }
if (!(Test-Path secrets.json)) { Copy-Item secrets.example.json secrets.json }
```

1. В `settings.json` проверьте `databasePath`, `secretsPath` и доступный для записи `mediaDirectory`.
2. В `monitoredTelegramChats` задайте `chatId` и `messageThreadIds`. Пустой список тем означает весь чат.
3. В разделе `secrets` файла `secrets.json` заполните ключи по [образцу](secrets.example.json).
   Для Telegram нужны `TELEGRAM_API_ID`, `TELEGRAM_API_HASH` и `TELEGRAM_USER_ID`.
4. Задайте разные пароли `CONNECT_IRYNA_PASSWORD` и `CONNECT_KATERYNA_PASSWORD`.
5. Для тестового запуска отключите `tiktokEnabled` и `threadsEnabled` в обоих профилях.
6. Выполните `.\gradlew.bat run` и при необходимости подтвердите вход в Telegram.

OAuth автоматически заполняет раздел `tokens`. Не добавляйте в Git локальные настройки,
секреты, базу `rieltor.db`, фотографии и сессии `tdlib-session-id*`.

## Подключение сервисов

Войдите на [страницу подключений](https://rieltor.dpdns.org/connect.html) под `iryna` или `kateryna`.
Для OAuth зарегистрируйте адреса возврата на домене `https://api.rieltor.dpdns.org`.

| Сервис | Путь возврата | Настройка |
| --- | --- | --- |
| Google Drive | `/auth/google/callback` | Ірина подключает чтение фотографий для обоих профилей |
| TikTok | `/auth/tiktok/callback` | `tikTokMode` задаёт публикацию `POST` или черновик `DRAFT` с правом `video.upload` |
| Threads | `/auth/threads/callback` | Нужны права `threads_basic` и `threads_content_publish` |

Заявки с сайта поступают на `POST /v1/landing/leads`. Для пересылки в Telegram
задайте `LANDING_TELEGRAM_BOT_TOKEN` и `LANDING_TELEGRAM_CHAT_ID`.
Бот подготовки объявлений принимает текст со ссылкой на Drive и возвращает подпись с фото.
Он использует `TELEGRAM_LISTING_BOT_TOKEN` или токен бота заявок.

## Каталог и репосты

После `stabilityWindowMinutes` сервер повторно читает сообщение и проверяет цену и ссылку на Drive.
Room/SQLite хранит исходники в `incomeTab`, объекты продажи с ценой в USD в `adsTab`,
а историю событий в `statisticsEvents`. Повторы объединяются по `adId`.
Автоочередь отдаёт приоритет объектам с меньшим числом повторов и учитывает запрет «без реклами».
Каждый профиль ведёт отдельные лимиты и чередует три формата подписей для каждой площадки.
[Статистика](docs/statistics.html) получает данные через публичный `GET /health`.

Для импорта истории за месяц остановите сервер, выполните `.\gradlew.bat importTelegramHistory`
и снова запустите сервер. Два процесса не могут одновременно использовать одну сессию TDLib.

**Ручной репост обходит ограничения автоочереди и может повторить публикацию.**
Сначала проверьте разрешение на репост и аккаунт. Из папки с JAR и настройками
выполните одну команду, указав `adsTab.id` и профиль (по умолчанию `iryna`).

```bash
java -cp rieltorSite-all.jar com.rieltor.tools.TikTokRepostMainKt 5882 kateryna
java -cp rieltorSite-all.jar com.rieltor.tools.ThreadsRepostMainKt 4915 kateryna
```

## Обновление сайта и проверки

После изменения каталога выполните `node docs/scripts/generate-sitemap.mjs`.
Генератор читает все страницы публичного API. Для локального каталога заранее задайте
`$env:CATALOG_API_URL = 'http://localhost:8080/api/listings'`.
После замены PNG выполните `python docs/scripts/optimize-images.py`.
Дополнительные шаги описаны в [чек-листе SEO](docs/SEO-CHECKLIST.md).

```powershell
.\gradlew.bat build
node docs/scripts/check-smoke.mjs
node docs/scripts/check-seo.mjs
```

## Обновление сервера Linux

Соберите JAR в Windows командой `.\gradlew.bat shadowJar -PtdlightNativeClassifier=linux_amd64_gnu_ssl3`.
Перед обновлением остановите [rieltor.service](rieltor.service) и скопируйте базу и оба JSON-файла в резервную папку.
**Если для новой версии схемы нет миграции, Room удалит и пересоздаст таблицы.**
Перенесите `build/libs/rieltorSite-all.jar` в `/home/exxus/rieltorSite/`.
Если меняли unit-файл, выполните `sudo systemctl daemon-reload`. Запустите сервис командой `sudo systemctl start rieltor.service`.
[Конфигурация nginx](api.rieltor.dpdns.org.nginx) раздаёт `/media/` из `/var/www/rieltor/media/`.
Согласуйте путь с `mediaDirectory`. После изменений выполните `sudo nginx -t && sudo systemctl reload nginx`.

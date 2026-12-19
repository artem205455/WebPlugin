# WebPlugin — автономный веб-хостинг для Paper

Это **самостоятельный веб-плагин** для Minecraft Paper 1.21.11 (Java 21, Kotlin).
Он не содержит игровых сущностей, игровых механик, команд, прав, Cobblemon API или зависимостей Fabric/Forge/NeoForge/Cobblemon.
Название пакета и папки `CobblemonPaper` сохранено как имя проекта; единственное назначение плагина — **хостинг обычного сайта внутри Minecraft-сервера**.

Плагин при запуске Paper автоматически поднимает встроенный HTTP/HTTPS-сервер, раздаёт сайт из `plugins/CobblemonPaper/web/`, выполняет `.php` через настоящий PHP Runtime (`php-cgi`/FastCGI с управляемым fallback на `php -S`), принимает изменения файлов сайта без перезапуска, поддерживает домены, TLS-сертификаты в отдельной папке `tls/` и встроенный reverse proxy. При выключении Paper веб-сервер автоматически останавливается и освобождает ресурсы.

В плагине **нет** команд Minecraft, tab completion, permissions, веб-панели, страниц входа, пользователей, сессий, CSRF-авторизации, REST API, отображения игроков и статистики Minecraft-сервера. Сайт — это обычные файлы, которые администратор редактирует непосредственно в `web/`, а посетители открывают через браузер. Управление осуществляется только через YAML-конфигурацию (`web.yml`, `config.yml`) и файлы на диске.

## Как работает

1. Paper загружает плагин и вызывает `onEnable()`.
2. В отдельном фоновом потоке создаётся структура `plugins/CobblemonPaper/`, читаются `config.yml` и `web.yml`, проверяется TLS-пара из `tls/`.
3. Запускается встроенный HTTP/HTTPS-сервер с двумя слушателями (Ktor Netty): локальным (`web.local`, по умолчанию `127.0.0.1:8081`) и публичным (`web.public`, по умолчанию `0.0.0.0:8080`), PHP Runtime (если включён), watcher папки `web/` и reverse proxy (если включён). Оба слушателя обслуживают один и тот же сайт, статику, PHP и reverse proxy.
4. Файлы сайта в `web/` можно менять на диске — изменения отдаются со следующего запроса, без перезапуска Paper.
5. Изменения `web.yml` и файлов в `tls/` применяются при следующем запуске Paper (команд для перезагрузки нет).
6. При выключении Paper (`onDisable()`) веб-сервер, PHP, watcher, HTTP-клиент и фоновые потоки останавливаются; плагин ждёт завершения до 10 секунд.

Плагин не использует игровые события, игроков, миры, TPS/MSPT или планировщик Bukkit. Paper используется только как точка жизненного цикла плагина (`onEnable`/`onDisable`), `dataFolder`, `logger` и источник ресурсов по умолчанию.

## Структура каталога

```
plugins/CobblemonPaper/
├── config.yml
├── web.yml
├── tls/                      # только PEM-сертификаты и приватные ключи; не входит в web/
│   ├── fullchain.pem         # пример имени; файлы создаёт администратор
│   └── privkey.pem
├── web/                      # обычный сайт: редактируйте файлы напрямую
│   ├── index.html
│   ├── 404.html
│   ├── 500.html
│   ├── assets/
│   │   ├── css/ (app.css, bootstrap.min.css)
│   │   ├── js/ (site.js, bootstrap.bundle.min.js)
│   │   ├── images/logo.svg
│   │   └── fonts/
├── php/
│   ├── sessions/
│   ├── uploads/
│   └── tmp/
└── logs/
```

Стандартные файлы сайта копируются **только если их ещё нет**. Обновление плагина не перезаписывает пользовательский сайт и конфигурации. Для `config.yml` и `web.yml` используется `config-version` и безопасное слияние отсутствующих ключей; пользовательские значения сохраняются.

## Конфигурация

### `web.yml`

Все параметры веб-сервера находятся в `web.yml` и читаются при запуске Paper:

```yaml
config-version: 4
web:
  enabled: true
  local:
    enabled: true
    host: "127.0.0.1"       # локальный listener, по умолчанию только loopback
    port: 8081              # отдельный порт; http://127.0.0.1:8081 или https://127.0.0.1:8081
  public:
    enabled: true
    host: "0.0.0.0"         # публичный listener; 0.0.0.0 для контейнера/NAT
    port: 8080              # отдельный порт; http://<host>:8080 или https://<host>:8080
  domain:
    enabled: true
    hostname: "example.com"
    canonical-url: "https://example.com"
    allowed-hosts: []    # дополнительные имена (алиасы)
    redirect-to-canonical: true
    allow-localhost: true
  ssl:
    enabled: true
    mode: "certificate"  # certificate | reverse-proxy
    auto-detect: true    # искать пару сертификат+ключ в plugins/CobblemonPaper/tls/
    certificate: "tls/fullchain.pem"
    private-key: "tls/privkey.pem"
    redirect-http-to-https: true
    redirect-port: 80     # HTTP-редирект на web.public.host
    protocols: ["TLSv1.3", "TLSv1.2"]
  reverse-proxy:
    trust-forwarded-headers: false
    trusted-proxies: []  # только IP/CIDR, например ["127.0.0.1", "10.0.0.0/8", "::1"]
  proxy:
    enabled: false
    health-check-interval-seconds: 30
    connect-timeout-seconds: 5
    request-timeout-seconds: 30
    max-body-bytes: 8388608
    routes: []
  php:
    enabled: true
    executable: "php"       # путь или имя в PATH; можно "php-cgi"
    auto-detect: true
    mode: "auto"            # auto | fastcgi | builtin
    cgi-mode: "php-cgi"
    timeout-seconds: 30
    memory-limit: "128M"
    max-execution-time: 30
    display-errors: false
    log-errors: true
    workers: 2
    max-body-bytes: 8388608
  security:
    rate-limit: 60          # запросов в минуту с одного IP
    max-request-size: 10485760
    max-upload-size: 5242880 # лимит upload_max_filesize для PHP
  static-files:
    enabled: true
    cache: true
    gzip: true
    cache-max-age-seconds: 300
    gzip-min-bytes: 1024
    max-age-html-seconds: 0
server:
  worker-threads: 8
  request-timeout-seconds: 30
```

`config.yml` содержит только `general.debug` (подробные строки в логах плагина).  
Неизвестные пользовательские ключи не удаляются; отсутствующие значения по умолчанию добавляются в память, файл перезаписывается только при миграции версии.

`8080`, `8081`, `80` и `443` в примерах/значениях по умолчанию — это только примеры, а не обязательные внешние порты контейнера. Впишите свои выделенные порты в `web.yml`: `web.public.port` — порт, выделенный контейнеру для сайта/прокси; `web.local.port` — внутренний loopback-порт (по умолчанию `8081`, внешний проброс для него не нужен, можно оставить или сменить, если он занят). Порт `443` нигде не bind-ится и нужен только в `canonical-url`/при внешнем пробросе 443 → ваш порт; `web.ssl.redirect-port` открывается только при `redirect-http-to-https: true` — тогда укажите для него отдельный выделенный порт (или оставьте редирект выключенным). JSON-конфигурация не нужна: используется только `web.yml`.

При миграции `web.yml` с `config-version` 1–2 на 3 удаляются ключи, принадлежавшие удалённым панели/API: `web.security.authentication`, `web.security.username`, `web.security.session-timeout`, `web.security.csrf-protection`, `web.security.login-attempts`, `web.security.login-window-seconds`, `web.security.login-lockout-seconds` и вся секция `web.api`. Остальные пользовательские значения сохраняются.

При миграции `web.yml` с `config-version` 1–3 на 4 старые ключи `web.host` и `web.port` переносятся в `web.public.host` и `web.public.port` (значения пользователя сохраняются), после чего старые ключи удаляются; `web.local` получает безопасные значения по умолчанию `127.0.0.1:8081`. Если `web.public.host`/`web.public.port` не заданы в новом файле, парсер также использует старые `web.host`/`web.port` как fallback. Публичный и локальный порты должны различаться, если оба слушателя включены; `web.ssl.redirect-port` должен отличаться от их портов.

Если `web.domain.enabled: true` и `web.domain.redirect-to-canonical: true`, обязательно задайте `web.domain.canonical-url` (валидный `http://` или `https://` URL без пути и без логина/пароля). Без него парсер `web.yml` сообщит об ошибке; сервер не будет запущен с неоднозначными редиректами.

После изменения `web.yml` перезапустите Paper. Если `web.yml` некорректен, веб-сервер не запускается и ошибка пишется в `logs/web.log` и `logs/plugin.log`.

### Порты, домен и внешняя доступность

Плагин **не создаёт DNS-записи и не делает NAT/проброс портов**. Он слушает заданные `web.local.host:port` и `web.public.host:port`.

* **Два слушателя одновременно.** `web.local` (по умолчанию `127.0.0.1:8081`) — только локальный loopback-доступ: `http://127.0.0.1:8081` или `https://127.0.0.1:8081` (в зависимости от `web.ssl`). `web.public` (по умолчанию `0.0.0.0:8080`) — публичный доступ. Оба слушателя одного движка Ktor Netty, работают одновременно и используют один `WebGateway`, статику, PHP, reverse proxy и watcher; фильтры Path Traversal, Host/домен и TLS применяются к обоим.
* **NAT и публичный IP.** В контейнере/хостинге публичный IP обычно не назначен сетевому интерфейсу. Указывайте в `web.public.host` подходящий bind address, например `"0.0.0.0"` (или адрес интерфейса контейнера), и публикуйте порт через проброс портов/NAT/reverse proxy; не пытайтесь bind-иться к недоступному публичному IP. Если контейнеру разрешено слушать публичный порт напрямую, можно указать `web.public.port: 443`.
* **Внешний HTTPS через web.public.** При `ssl.enabled: true`, `ssl.mode: certificate` оба слушателя говорят по HTTPS с одним PEM-сертификатом/ключом из `tls/`; включите `canonical-url` (например, `https://example.com`), чтобы редиректы не содержали внутренний порт.
* **Внешний reverse proxy.** Укажите `ssl.enabled: true`, `ssl.mode: "reverse-proxy"`, `reverse-proxy.trust-forwarded-headers: true` и перечислите **только** адреса своего прокси в `trusted-proxies` (IP/CIDR). Встроенные слушатели в этом режиме говорят по HTTP. Заголовки `X-Forwarded-For`, `X-Forwarded-Proto`, `X-Forwarded-Host`, `Forwarded` принимаются только от перечисленных доверенных адресов; от остальных клиентов они игнорируются.
* **Локальный доступ с доменом.** Если `web.domain.enabled: true` и `web.domain.redirect-to-canonical: true`, loopback-запрос на локальный listener с `Host: 127.0.0.1`/`localhost`/`[::1]` не редиректится на публичный canonical URL, пока `web.domain.allow-localhost: true` (по умолчанию); `Host` при этом всё равно проверяется, и чужой `Host` получает `421`. Остальные запросы на локальный listener подчиняются обычным правилам canonical-редиректа.
* **Ошибка запуска одного listener-а.** Все включённые адреса проверяются preflight-ом и реальным bind-ом; если один не может открыться, это пишется в `logs/web.log` и `logs/plugin.log`, уже открытые сокеты/ресурсы останавливаются и освобождаются (утечки второго listener-а нет), общий статус — `error`. Изменения `web.local.*`/`web.public.*` применяются после перезапуска Paper.

> SVCB/HTTPS DNS-записи не пересылают TCP-трафик и не заменяют реальное прослушивание порта или reverse proxy. Это только DNS-подсказка клиентам. Плагин не заявляет, что `https://домен` доступен снаружи только потому, что локальный сокет слушает.

### TLS/SSL

* Каталог `plugins/CobblemonPaper/tls/` предназначен **только** для PEM-сертификатов и приватных ключей. Он не входит в `web/`, поэтому статический сервер и PHP его не видят и не отдают; содержимое ключей никогда не пишется в логи.
* Поддерживаются PEM-сертификаты и нешифрованные PEM-ключи (PKCS#8 `BEGIN PRIVATE KEY` и PKCS#1 `BEGIN RSA PRIVATE KEY`), включая цепочки `fullchain.pem`. Зашифрованные приватные ключи не поддерживаются.
* При `ssl.auto-detect: true` (по умолчанию) плагин ищет пару «сертификат + ключ» в `tls/`, если оба пути `certificate`/`private-key` из `web.yml` не существуют. Приоритет имён: `fullchain*`/`cert*`/`chain*` для сертификата и `privkey*`/`key*`/`private*` для ключа; пара принимается только если приватный ключ реально соответствует листу сертификата.
* Проверяются срок действия (`notBefore`/`notAfter`), соответствие приватного ключа сертификату и подпись цепочки по issuer; при ошибке HTTPS сообщает ошибку и **не запускается**, без молчаливого отката на HTTP.
* Для TLS используются протоколы из `web.ssl.protocols` (`TLSv1.2`, `TLSv1.3`).
* Прямой HTTPS обслуживается серверным движком Ktor Netty (`ktor-server-netty`): серверный CIO в Ktor 3.3.3 не поддерживает HTTPS-коннекторы и завершается с ошибкой. `io.netty` включается в shadow-JAR и relocate-ится в `com.cobblemonpaper.shaded.netty`, чтобы не конфликтовать с Netty, который уже есть в Paper. HTTP/2 у Netty явно отключён (`enableHttp2 = false`), чтобы сохранить HTTP/1.1-семантику `Host`/`Upgrade` для доменной валидации и WebSocket.
* При `redirect-http-to-https: true` открывается дополнительный HTTP-порт `redirect-port` на `web.public.host`, который отвечает постоянным редиректом на HTTPS. Если `canonical-url` настроен, редирект использует его (корректно при пробросе 443 → 8080). Локальный listener в режиме `certificate` сам говорит по HTTPS на `web.local.port`.
* Пути `certificate` и `private-key` относительны `plugins/CobblemonPaper/` (или абсолютные).
* Сертификаты и ключи перечитываются и проверяются при запуске Paper. Чтобы применить обновлённый сертификат или изменённый `web.yml`, перезапустите Paper; команд перезагрузки больше нет.
* Плагин не удаляет и не перезаписывает существующие файлы в `tls/`; при обновлении плагина создаётся только отсутствующая структура каталогов. Каталог `tls/` не обслуживается ни статикой, ни PHP, ни файлами сайта.
* Права ОС на файлы и каталог `tls/` плагин не изменяет: локальные права на `tls/` и приватный ключ должен ограничить администратор сервера (например, `chmod 700 tls` и `chmod 600 tls/privkey.pem`).

### Статический сайт

`StaticContentHandler` обслуживает только `GET` и `HEAD` из папки `web/`:

* HTML, CSS, JavaScript, JSON, изображения, SVG, шрифты, PDF, WebAssembly и другие статические файлы; локальный Bootstrap 5 (`assets/css/bootstrap.min.css`, `assets/js/bootstrap.bundle.min.js`) уже входит в стандартные файлы, CDN не требуется.
* `/` и `/path/` отдают `index.html`, а если его нет — `index.php` через PHP; расширение `.html` подставляется для «чистых» URL (`/about` → `/about.html`).
* `ETag` (SHA-256 или слабый тег для больших файлов), `Last-Modified`, условные запросы `304`, `Range`/`206`/`416`, `gzip` с `Vary`, настраиваемые `Cache-Control` и `max-age` для HTML.
* Пользовательский HTML не получает навязанную CSP: сайт может использовать собственные стили, скрипты и подключения. Базовые заголовки `X-Content-Type-Options: nosniff` и `Referrer-Policy` добавляются, если их ещё нет.
* Ошибки отдают `404.html`/`500.html` из `web/` (с безопасным встроенным fallback), если файл отсутствует.
* Запросы к `.php` никогда не отдаются как исходник: они всегда уходят в PHP-обработчик; при недоступном PHP возвращается понятная ошибка `503`.

### PHP

Плагин не интерпретирует PHP самостоятельно и никогда не отдаёт исходный код `.php` как текст.

* При старте выполняется поиск PHP: явный `web.php.executable`, `php-cgi`/`php-cgi.exe`, `php`/`php.exe`, включая автоопределение (`auto-detect`). Предпочтителен `php-cgi`.
* Плагин сам запускает и останавливает процесс PHP; `php-cgi` используется как FastCGI-пул (`-b 127.0.0.1:<loopback>`, `PHP_FCGI_CHILDREN`), запросы идут через реальный FastCGI-протокол. Если доступен только `php` CLI — используется управляемый `php -S` на loopback как fallback (в лог пишется предупреждение, что для production лучше `php-cgi`).
* `php-fpm`, `php-cgi` и `php` различаются по выводу `-v` (SAPI `cgi-fcgi`/`cli`/`fpm-fcgi`). Неподходящий бинарник даёт понятную ошибку.
* Ограничения: `timeout-seconds`, `memory-limit`, `max-execution-time`, `max-body-bytes`, `workers`; для PHP-сессий используется `php/sessions`, для загрузок — `php/uploads`, для временных файлов — `php/tmp`.
* Если PHP отключён, не установлен или упал, статический сайт продолжает работать. `.php`-запросы получают понятную ошибку `503` с инструкцией; в логах и статусе отображаются состояние и ошибка. Плагин не требует ручного запуска PHP-сервера и сам перезапускает упавший процесс (до 3 попыток, затем фиксирует ошибку).
* Изменения `web.php.*` в `web.yml` применяются после перезапуска Paper.

Установите PHP Runtime самостоятельно (например, `php-cli`/`php-cgi` в системе или путь к `php-cgi` в конфигурации). Плагин не устанавливает пакеты и не запускает системные команды из HTTP-запросов.

### Автоматическое обновление сайта

`WebsiteWatcher` использует Java NIO `WatchService` рекурсивно по всей папке `web/`:

* новые файлы, правки и удаления автоматически увеличивают поколение кэша;
* новые подкаталоги регистрируются watcher-ом автоматически;
* `ETag`, `Last-Modified`, MIME-типы и сжатие пересчитываются для изменившихся файлов;
* PHP-скрипты выполняются в актуальной версии со следующего запроса;
* перезапуск Minecraft, плагина или веб-сервера не требуется.

Watcher следит только за `web/`; изменения `web.yml` и `tls/` применяются после перезапуска Paper.

### Встроенный reverse proxy

Можно проксировать другие веб-приложения без nginx/caddy:

```yaml
web:
  proxy:
    enabled: true
    routes:
      - host: "app.example.com"
        path-prefix: "/"
        upstream: "http://127.0.0.1:3000"
        websocket: true
        preserve-host: true
        strip-prefix: false
      - host: "example.com"
        path-prefix: "/panel"
        upstream: "http://127.0.0.1:3001"
        websocket: false
        preserve-host: false
        strip-prefix: true
```

Поддерживаются HTTP и HTTPS upstream (через Ktor CIO client), Host + префикс пути, WebSocket-бридж, пул соединений, таймауты, периодические health checks, передача `X-Forwarded-*`, `Forwarded`, `X-Real-IP`, сохранение/замена `Host`. Тело запроса и ответа буферизуется (ответ — до 64 МБ). Изменения `web.proxy.*` применяются после перезапуска Paper.

## Безопасность

Плагин публикует **обычный публичный сайт**; аутентификации посетителей, панели, пользователей и API нет.

* Ограничение частоты запросов по IP (`web.security.rate-limit`, запросов в минуту) для HTTP и WebSocket.
* Ограничение размера тела запроса (`web.security.max-request-size`).
* Проверка `Host` при включённом домене (`web.domain.hostname`, `allowed-hosts`, опционально `allow-localhost`); канонический редирект; доверие `Forwarded`/`X-Forwarded-*` только от `trusted-proxies` (IP/CIDR), только если `trust-forwarded-headers: true`.
* Защита от Path Traversal: запрет `..`, `\`, NUL и управляющих символов, канонизация, проверка симлинков и реального пути внутри `web/`; файлы вне `web/` (включая `tls/`) недоступны.
* Загрузки PHP (`$_FILES`) ограничены `upload_max_filesize` из `web.security.max-upload-size` и `post_max_size` из `web.php.max-body-bytes`; PHP работает в `web/` как document root.
* PHP-запросы не дают доступа к системным командам; плагин не выполняет команды ОС из HTTP-запросов.
* Логи не содержат пароли/токены/cookie; `LogManager` дополнительно маскирует шаблоны `password=`, `token=`, `secret=`, `authorization:`, `cookie:` и `private-key=`. Приватный ключ TLS в логи не пишется.
* TLS: отсутствие/ошибка сертификата или ключа — ошибка HTTPS-запуска без тихого перехода на HTTP.

## Удалённые компоненты

Из проекта удалены:

* все команды Minecraft (`/cobblemon`, `/cobblemon status`, `web start|stop|reload`, `web tls reload`), tab completion и регистрация команд в `plugin.yml`;
* permissions всех уровней (`plugin.yml`, `permissions.yml`);
* файл `messages.yml`, класс `Messages` и `SchedulerBridge` (планировщик Bukkit);
* веб-панель Dashboard (`dashboard.html`, `dashboard.js`);
* страницы входа и авторизации панели (`login.html`, `login.js`);
* REST API управления `/api/v1` (`ApiRouter`, `ApiResponses`, файлы документации API);
* управление игроками и статистика Minecraft-сервера через браузер (`ServerStatusService`);
* пользователи, сессии, CSRF и проверка пароля панели (`WebSecurityManager`, `data/auth.yml`, `data/initial-admin.txt`);
* диагностический API/JSON-менеджер (`WebDiagnosticsManager`), валидатор API-патчей (`ConfigValidation`);
* зависимость BCrypt и `kotlinx-serialization-json`, категория логов `api.log`, `LogReader`.

## Логи

`plugins/CobblemonPaper/logs/`:

* `plugin.log` — жизненный цикл плагина, конфигурация;
* `web.log` — запуск/остановка, watcher, прокси, health checks, HTTP-запросы;
* `php.log` — процесс PHP и stderr (также `error_log` PHP);
* `security.log` — rate-limit, отклонённые Host, path traversal;
* `errors.log` — ошибки и stack traces.

Ротация по размеру (5 МБ, до 5 архивов на файл).

## Архитектура

| Компонент | Файл |
|---|---|
| WebServer / lifecycle | `web/WebServerManager.kt` |
| HttpRequestHandler / pipeline | `web/WebGateway.kt` |
| StaticFileHandler | `web/StaticContentHandler.kt` |
| PhpRuntimeManager | `web/PhpRuntimeManager.kt`, `web/FastCgiClient.kt` |
| PhpRequestHandler | `web/PhpRequestHandler.kt` |
| TlsManager | `web/TlsManager.kt` |
| DomainRouter | `web/DomainManager.kt`, `web/ProxyHeaders.kt` |
| ReverseProxy | `web/ReverseProxyManager.kt` |
| WebsiteWatcher | `web/WebsiteWatcher.kt` |
| WebsiteFileManager (ETag/cache, read-only) | `web/WebsiteFileManager.kt` |
| WebLogger | `core/LogManager.kt` |
| WebConfig | `web/WebConfig.kt`, `core/ConfigManager.kt` |
| Plugin / lifecycle wiring | `CobblemonPaperPlugin.kt`, `core/DirectoryLayout.kt` |

Веб-сервер полностью автономен и не обращается к Paper/Bukkit API во время HTTP-запросов. Paper используется только для `onEnable`/`onDisable`, путей плагина и логирования жизненного цикла. Сеть, файлы, PHP и watcher работают на собственных пулах/потоках; управление жизненным циклом идёт через выделенный control-thread.

## Сборка и проверка

Требования: JDK 21, PHP 8.x с `php-cgi` (для PHP-хостинга и интеграционного теста), Gradle Wrapper 8.14.3 уже включён в репозиторий (`gradlew`, `gradlew.bat`, `gradle/wrapper/`).

```bash
chmod +x gradlew
./gradlew clean build --no-daemon
# unit-тесты JUnit 5: PathSecurityTest, ProxyHeadersTest, WebConfigTest
# результат: build/libs/CobblemonPaper-1.0.0.jar
bash scripts/verify-jar.sh
```

Полный end-to-end тест на реальном Paper 1.21.11 (нужны JDK 21, `curl`, `openssl`, `php-cgi` и интернет для загрузки Paper в `/tmp`):

```bash
python3 scripts/integration-test.py
```

Он запускает Paper с собранным Shadow JAR и проверяет одновременную работу локального (`127.0.0.1`) и публичного (`0.0.0.0`) слушателей: статический сайт и MIME-типы, gzip/ETag/Range/404, HTTPS с PEM-сертификатом из `tls/`, PHP GET/POST через настоящий `php-cgi` FastCGI, валидацию домена (`421` для чужого `Host`) и canonical HTTP→HTTPS редирект (`308`), reverse proxy, обновление файлов watcher-ом без перезапуска, параллельные запросы к обоим listener-ам и корректную остановку обоих listener-ов, watcher и PHP при выключении Paper. Вторая фаза запускает старый `web.yml` (`config-version: 3`, только `web.host`/`web.port`) по обычному HTTP: проверяется миграция в `config-version: 4` с переносом в `web.public.*`, значения по умолчанию `web.local` (`127.0.0.1:8081`) и работа обоих HTTP listener-ов.

Зависимости: Paper API 1.21.11 (`compileOnly`), Ktor 3.3.3 (server Netty/WebSockets, client CIO/WebSockets), kotlinx-coroutines 1.10.2, BouncyCastle bcpkix-jdk18on 1.80, SLF4J 2.0.17.  
Fabric/Forge/NeoForge/Cobblemon-зависимостей нет. MySQL/HikariCP, BCrypt и kotlinx-serialization не используются.

### Проверка в CI

Workflow `.github/workflows/build.yml` на JDK 21 (Temurin) использует Gradle Wrapper (`./gradlew clean build --no-daemon`), проверяет отсутствие падений в JUnit XML, проверяет Shadow JAR через `scripts/verify-jar.sh`, устанавливает `php-cli`/`php-cgi` и запускает `scripts/integration-test.py` на Paper 1.21.11 build 133. Артефакты CI не загружаются и не публикуются.

Успешный запуск: https://github.com/artem205455/WebPlugin/actions/runs/50065990730 (job `154348742966`, коммит `0f25fbb`, длительность ~2m 17s, заключение `success`). В нём подтверждены:

* сборка и unit-тесты (`PathSecurityTest`, `ProxyHeadersTest`, `WebConfigTest`, включая значения по умолчанию локального и публичного listener-ов, совместимость со старым `web.yml`, произвольные выделенные порты и отклонение некорректных/конфликтных портов);
* итоговый Shadow JAR: класс плагина, `plugin.yml` без commands/permissions, дефолтные ресурсы, relocated Ktor/Netty/BouncyCastle, отсутствие Paper/Bukkit/Minecraft/Fabric/Forge/NeoForge и не reloca-нутых Ktor/Netty/BouncyCastle/SLF4J;
* реальный запуск на Paper 1.21.11 (HTTPS-фаза):
  * одновременная работа локального listener-а `127.0.0.1:<port>` и публичного listener-а `0.0.0.0:<port>` с PEM-сертификатом и ключом из `plugins/CobblemonPaper/tls/`;
  * статический HTML/CSS/JS/SVG/шрифты, MIME-типы, gzip, Range/206, ETag/304, пользовательская 404 на обоих listener-ах;
  * PHP GET и POST через настоящий `php-cgi` FastCGI (`PHP_OK:GET:4`, `PHP_POST:world:4`) на обоих listener-ах;
  * доменная валидация (`421` для чужого `Host`) на обоих listener-ах и canonical HTTP→HTTPS редирект (`308`) на публичном listener-е; локальный loopback-доступ не редиректится на canonical;
  * встроенный reverse proxy с host/path-prefix маршрутом и strip-prefix на обоих listener-ах;
  * файловый watcher: изменение `web/index.html` отдаётся на обоих listener-ах без перезапуска Paper;
  * параллельные запросы (статика, PHP, reverse proxy) к обоим listener-ам одновременно;
  * корректная остановка обоих listener-ов, watcher и PHP при выключении Paper;
* реальный запуск на Paper 1.21.11 (HTTP-фаза со старым `web.yml`):
  * миграция `config-version` 3 → 4: `web.host`/`web.port` перенесены в `web.public.host`/`web.public.port`, старые ключи удалены, добавлен `web.local` по умолчанию `127.0.0.1:8081`;
  * одновременная работа локального `http://127.0.0.1:8081` и публичного `http://0.0.0.0:<port>` listener-ов, включая PHP GET и отклонение чужого `Host`;
  * корректная остановка обоих HTTP listener-ов, watcher и PHP.

### Ограничения

* Внешний DNS, NAT/проброс портов и TLS-терминация на стороне хостинга — вне контроля плагина; SVCB/HTTPS-записи не пересылают TCP. Публичный IP в NAT обычно не назначен интерфейсу: для публичного listener-а используйте `0.0.0.0` (или адрес интерфейса контейнера), а не недоступный внешний IP.
* `https://домен` без порта работает только при соответствующем пробросе 443 → внутренний порт (с TLS на встроенном слушателе) или при внешнем reverse proxy. Настройте `canonical-url`, чтобы редиректы были корректными.
* Оба слушателя используют один `web.ssl` (общий режим HTTP/HTTPS и PEM-пару); отдельного TLS-сертификата для локального и публичного listener-ов нет. `redirect-port` привязан к `web.public.host`. Если локальный listener включён, его порт должен отличаться от публичного (и от `redirect-port` при HTTP→HTTPS редиректе).
* Изменения `web.yml`, `web.php.*`, `web.proxy.*` и файлов `tls/` применяются только после перезапуска Paper; команд перезагрузки нет. Изменения файлов сайта в `web/` применяются без перезапуска через watcher.
* PHP требует установленного PHP Runtime; плагин не устанавливает пакеты и не запускает системные команды из HTTP-запросов. Fallback `php -S` — не production-решение; предпочтителен `php-cgi`.
* Интеграционный тест проверяет HTTP reverse proxy; WebSocket-бридж и HTTPS-upstream в CI отдельно не запускались. PHP проверен GET/POST через `php-cgi` FastCGI; загрузки файлов (`$_FILES`) и PHP-сессии отдельным тестом не проверялись.
* Автоопределение TLS-пары реализовано; в CI проверен основной путь с явными `tls/fullchain.pem` и `tls/privkey.pem`. В интеграционном тесте локальный и публичный listener-ы проверены в HTTPS-режиме и отдельной фазой в HTTP-режиме со старым `web.yml`; одновременная работа HTTP и HTTPS на разных listener-ах не предусмотрена (режим задаётся общим `web.ssl`).
* Встроенный reverse proxy буферизует тело ответа до 64 МБ и тело запроса до `web.proxy.max-body-bytes`; потоковая передача больших ответов не реализована.
* Встроенный reverse proxy не выполняет проверку TLS-сертификатов upstream по пользовательскому trust store (используется стандартный JVM trust store).
* Приватные ключи TLS должны быть нешифрованными PEM; путь по умолчанию — `plugins/CobblemonPaper/tls/privkey.pem`, при автообнаружении ищутся пары `fullchain*`/`cert*`/`chain*` + `privkey*`/`key*`/`private*`. Сертификаты с истёкшим сроком или неверной цепочкой отклоняются с ошибкой.
* Права ОС на файлы и каталог `tls/` плагин не изменяет: каталог изолирован от `web/` (не обслуживается статикой и PHP), но локальные права на `tls/` и приватный ключ должен ограничить администратор сервера (например, `chmod 700 tls` и `chmod 600 tls/privkey.pem`).
* В плагине нет команд, прав, панели, REST API, управления игроками и статистики Minecraft-сервера: сайт полностью редактируется на диске, а состояние веб-сервера доступно только в логах.

### Обновление с предыдущей версии

* Команды и permissions больше не регистрируются в `plugin.yml`; старые права в мире больше не нужны.
* Старые стандартные файлы `dashboard.html`, `login.html`, `api/index.html`, `assets/js/dashboard.js`, `assets/js/login.js` и каталоги `web/api/`, `web/uploads/` больше не создаются. В существующей установке они остаются обычными файлами в `web/` и могут быть удалены вручную; плагин не удаляет пользовательские файлы сайта.
* `messages.yml` и `permissions.yml` в `plugins/CobblemonPaper/` больше не создаются и не читаются; существующие файлы можно удалить вручную.
* `data/auth.yml` и `data/initial-admin.txt` больше не используются; их можно удалить вручную.
* Устаревшие ключи `web.yml` удаляются автоматически при миграции `config-version` 2 → 3 (см. выше).
* При миграции `web.yml` с `config-version` 3 на 4 `web.host`/`web.port` переносятся в `web.public.host`/`web.public.port` и удаляются; добавляется локальный listener `web.local` (`127.0.0.1:8081`). Старые значения пользователя (`host`/`port`) сохраняются за публичным listener-ом.
* Стандартное значение `web.domain.hostname` изменено на `example.com`; существующее значение пользователя сохраняется.



## Лицензия

Оригинальный код и оригинальные ассеты проекта распространяются по проприетарной лицензии **All Rights Reserved** (см. `LICENSE`). Сторонние компоненты остаются под своими лицензиями; их перечень, копии лицензий и уведомления находятся в `THIRD_PARTY_NOTICES.md` и каталоге `third-party/`. JAR в репозиторий не загружается; CI только собирает проект через Gradle Wrapper, запускает unit-тесты, проверяет итоговый Shadow JAR и выполняет интеграционный тест на реальном Paper 1.21.11.

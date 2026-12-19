# Итоговый отчёт: автономный веб-хостинг WebPlugin (`CobblemonPaper`)

Отчёт о завершении аудита, исправлений и проверки плагина **CobblemonPaper** для Paper 1.21.11 (Java 21, Kotlin).
Назначение плагина — только веб-хостинг; игровые функции, команды, permissions, панель, REST API и аутентификация игроков не добавлялись.

## Что проверено и исправлено

### Аудит исходного состояния

В рамках работы подтверждено и приведено в порядок:

* удалены команды Minecraft, tab completion, permissions, `messages.yml`, `Messages`, `SchedulerBridge`, веб-панель, страницы входа, REST API, пользователи/сессии/CSRF, управление игроками и статистика Minecraft-сервера, а также лишние зависимости (BCrypt, kotlinx-serialization-json);
* HTTP-обработчики не обращаются к Paper/Bukkit API, игрокам, мирам, TPS/MSPT, планировщику Bukkit и командам;
* серверный движок — Ktor Netty (`ktor-server-netty`, HTTP/HTTPS, WebSockets); серверный CIO в Ktor 3.3.3 не поддерживает HTTPS-коннекторы, поэтому используется Netty с relocation в `com.cobblemonpaper.shaded.netty`;
* `plugin.yml` содержит только метаданные плагина, без commands и permissions;
* стандартные файлы сайта лежат в ресурсах плагина (локальный Bootstrap 5, без CDN, скрипты вынесены в файлы);
* конфигурации `config.yml` и `web.yml` разбираются парсером `WebConfigParser`, миграция `config-version` 2 → 3 удаляет устаревшие ключи панели/API и сохраняет пользовательские значения;
* unit-тесты `PathSecurityTest`, `ProxyHeadersTest`, `WebConfigTest` (JUnit 5) собираются и запускаются через Gradle Wrapper.

### Исправления коммита `20b6f47`

* **Гонка запуска/выключения** (`CobblemonPaperPlugin.kt`): добавлены флаг `stopping` и `stateLock`; присвоение `webServerInternal`/`phpManagerInternal` синхронизировано; при отмене запуска созданный веб-менеджер корректно останавливается; callback игнорирует результат после начала остановки; очистка и `onDisable()` синхронизированы — веб-сервер больше не может «всплыть» после выключения Paper.
* **Маскирование логов** (`core/LogManager.kt`): `Authorization`/`Proxy-Authorization`/`Cookie`/`Set-Cookie` маскируются целиком; в шаблоны добавлен `access_token`; ошибки логгера плагина также проходят санитизацию.
* **Reverse proxy** (`web/ReverseProxyManager.kt`): сопоставление `path-prefix` теперь требует границы сегмента (`/` или точное совпадение, либо `startsWith("$prefix/")`); раньше `/panelx` ошибочно совпадал с `/panel`.
* **Статика** (`web/StaticContentHandler.kt`): `FileTooLargeException` при `Range` возвращает `413`, а не `500`.
* **WebSocket** (`web/WebGateway.kt`): проверка пути дополнительно отклоняет управляющие символы и сегменты `..`.
* **Ответы без тела** (`web/WebResponses.kt`): `204`/`304` обрабатываются до ветки `HEAD`, чтобы не отправлять обёртки тела для статусов без тела.
* **Watcher** (`web/WebsiteWatcher.kt`): при `key.reset() == false` некорректный путь удаляется из отслеживаемых, а не теряется молча.
* **Тесты конфигурации** (`src/test/.../WebConfigTest.kt`): добавлены 3 теста — парсинг встроенных значений по умолчанию, отклонение некорректных значений, парсинг валидной пользовательской конфигурации.
* **Gradle Wrapper 8.14.3** (`gradlew`, `gradlew.bat`, `gradle/wrapper/`): проект собирается без установленного Gradle.
* **CI** (`.github/workflows/build.yml`): JDK 21 Temurin, setup-gradle, `./gradlew clean build --no-daemon`, проверка JUnit XML на падения, `scripts/verify-jar.sh`, установка `php-cli`/`php-cgi`, запуск `scripts/integration-test.py`.
* **Проверка JAR** (`scripts/verify-jar.sh`): обязательные классы/ресурсы, relocated Ktor/Netty/BouncyCastle, отсутствие Paper/Bukkit/Minecraft/Fabric/Forge/NeoForge и не reloca-нутых Ktor/Netty/BouncyCastle/SLF4J, `plugin.yml` без commands/permissions.
* **Интеграционный тест** (`scripts/integration-test.py`): запускает реальный Paper 1.21.11 build 133, поднимает собранный плагин и проверяет все функции ниже.

### Одновременные локальный и публичный listener-ы

* В `web.yml` добавлены два независимо настраиваемых listener-а: `web.local` (по умолчанию `enabled: true`, `host: "127.0.0.1"`, `port: 8081`) и `web.public` (по умолчанию `enabled: true`, `host: "0.0.0.0"`, `port: 8080`). Конфигурация поднята до `config-version: 4`.
* Оба listener-а — коннекторы одного Ktor Netty `embeddedServer` и используют один `WebGateway`, статический обработчик, PHP, reverse proxy, watcher и rate limit; доступны по `http://127.0.0.1:8081` / `https://127.0.0.1:8081` и `http://<host>:8080` / `https://<host>:8080` в зависимости от `web.ssl`.
* Для NAT/контейнеров документация и значения по умолчанию используют `web.public.host: "0.0.0.0"`; публичный IP не требуется на интерфейсе. `web.public.host`/`web.public.port` и `web.local.host`/`web.local.port` настраиваются отдельно; порты должны различаться при обоих включённых listener-ах. `web.ssl.redirect-port` привязан к `web.public.host` и должен отличаться от портов включённых listener-ов.
* На локальном listener-е loopback-запрос (`Host: 127.0.0.1`/`localhost`/`[::1]`) с `web.domain.allow-localhost: true` не редиректится на публичный canonical URL, но `Host` всё равно валидируется (чужой `Host` → `421`); на публичном listener-е доменная валидация и canonical-редирект сохранены. TLS/Path Traversal/PHP/reverse proxy/watcher работают на обоих listener-ах.
* Preflight проверяет все включённые адреса; при ошибке запуска логируется имя listener-а и адрес, частично открытые ресурсы останавливаются в `cleanupAfterFailedStart` (без утечки второго listener-а).
* Обратная совместимость: при миграции `config-version` 1–3 → 4 `web.host`/`web.port` переносятся в `web.public.host`/`web.public.port` и удаляются из файла; парсер также использует их как fallback, если `web.public.*` не заданы.
* Unit-тесты `WebConfigTest` дополнены проверками значений по умолчанию, старого `web.yml` без секций listener-ов, новых валидных значений, произвольных выделенных портов (без 8080/8081/443/80) и ошибок (некорректные host/port, одинаковые порты, оба listener-а выключены, конфликт `redirect-port`). `8080`/`8081`/`80`/`443` в defaults — только примеры: `web.public.port` заменяется на выделенный контейнеру порт в `web.yml`, `web.local.port` — внутренний loopback (внешняя аллокация не нужна), `redirect-port` открывается только при `redirect-http-to-https: true`, `443` нигде не bind-ится. JSON-конфиг не требуется: используется `web.yml`.
* Интеграционный тест `scripts/integration-test.py` проверяет на реальном Paper 1.21.11 одновременную работу обоих HTTPS listener-ов (статика, PHP GET/POST, reverse proxy, watcher, 404, gzip/Range/ETag, домен/canonical-редирект, параллельные запросы), остановку обоих listener-ов, а затем отдельную HTTP-фазу со старым `web.yml` (`config-version: 3`, только `web.host`/`web.port`): миграцию в `config-version: 4`, значения по умолчанию `127.0.0.1:8081` и работу обоих HTTP listener-ов.

## Проверка в реальном CI

Последний успешный прогон: https://github.com/artem205455/WebPlugin/actions/runs/50065990730  
Job: `154348742966`, коммит `0f25fbb`, длительность ~2m 17s, заключение `success`.

В этом прогоне подтверждено:

* `PHP 8.5.4 (cgi-fcgi)` доступен как `/usr/bin/php-cgi`;
* шаги Gradle Wrapper сборки, unit-тестов (`PathSecurityTest`, `ProxyHeadersTest`, `WebConfigTest`, включая тесты локального/публичного listener-ов и старого `web.yml`) и проверки Shadow JAR — успешны;
* реальный запуск на Paper 1.21.11 (HTTPS-фаза):
  * одновременный запуск локального `https://127.0.0.1:<localPort>` и публичного `https://0.0.0.0:<publicPort>` listener-ов с PEM-сертификатом и ключом из `plugins/CobblemonPaper/tls/`;
  * статика HTML/CSS/JS/SVG/шрифты, MIME-типы, gzip, `Range`/206, `ETag`/304, пользовательская 404 на обоих listener-ах;
  * PHP GET и POST через настоящий `php-cgi` FastCGI (`PHP_OK:GET:4`, `PHP_POST:world:4`) на обоих listener-ах;
  * доменная валидация (`421` для чужого `Host`) на обоих listener-ах, canonical HTTP→HTTPS редирект (`308`) на публичном listener-е; локальный loopback-доступ не редиректится на canonical;
  * встроенный reverse proxy (host + `/proxy`, strip-prefix) на обоих listener-ах;
  * файловый watcher: изменение `web/index.html` отдаётся на обоих listener-ах без перезапуска Paper;
  * параллельные запросы (статика, PHP, reverse proxy) к обоим listener-ам одновременно;
  * корректная остановка обоих listener-ов, watcher и PHP при выключении Paper;
* реальный запуск на Paper 1.21.11 (HTTP-фаза со старым `web.yml`):
  * миграция `config-version` 3 → 4: `web.host`/`web.port` перенесены в `web.public.host`/`web.public.port`, старые ключи удалены, добавлен `web.local` (`127.0.0.1:8081`);
  * одновременная работа локального `http://127.0.0.1:8081` и публичного `http://0.0.0.0:<port>` listener-ов, PHP GET на обоих, отклонение чужого `Host`;
  * корректная остановка обоих HTTP listener-ов, watcher и PHP.

Предыдущий успешный прогон: https://github.com/artem205455/WebPlugin/actions/runs/50059969126 (job `154327880512`, коммит `20b6f47`) — исходная проверка одиночного HTTPS-listener-а, статики, PHP, домена, reverse proxy, watcher и остановки.

Артефакты JAR в CI не загружаются и не публикуются (ни Artifacts, ни Releases, ни Packages).

## Честные ограничения

* Интеграционный тест проверяет HTTPS-сайт, HTTP→HTTPS редирект-слушатель и отдельной фазой прямую раздачу статики/PHP по plain HTTP через локальный и публичный listener-ы; одновременная работа HTTP и HTTPS на разных listener-ах не предусмотрена (режим задаётся общим `web.ssl`).
* Reverse proxy проверен с HTTP upstream; WebSocket-бридж и HTTPS upstream отдельным интеграционным тестом не запускались.
* PHP проверен в режиме GET/POST через `php-cgi` FastCGI; загрузка файлов (`$_FILES`) и PHP-сессии отдельным тестом не проверялись.
* Автоопределение TLS-пары реализовано, но в CI проверен основной путь с явными `tls/fullchain.pem` и `tls/privkey.pem`.
* Внешний DNS, NAT/проброс портов и терминация TLS на стороне хостинга — вне контроля плагина; в NAT публичный IP обычно не назначен интерфейсу, поэтому публичный listener биндится на `0.0.0.0` (или адрес интерфейса контейнера).
* Изменения `web.yml`, `web.php.*`, `web.proxy.*` и файлов `tls/` применяются после перезапуска Paper; изменения файлов в `web/` подхватываются watcher-ом без перезапуска.
* Зависимости: Paper API 1.21.11 (`compileOnly`), Ktor 3.3.3, kotlinx-coroutines 1.10.2, BouncyCastle bcpkix-jdk18on 1.80, SLF4J 2.0.17; Fabric/Forge/NeoForge/Cobblemon-зависимостей нет.

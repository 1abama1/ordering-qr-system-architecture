# Environment и эксплуатация

| Переменная | Назначение |
|---|---|
| DB_PASSWORD | Обязательный пароль PostgreSQL |
| DB_URL | JDBC для Maven; внутри Compose задан postgres:5432 |
| DB_USERNAME | ordering по умолчанию |
| JWT_SECRET | Обязательный независимый случайный secret >=32 символа |
| QR_SECRET | Обязательный постоянный secret >=32 символа; потеря/ротация отзывает все QR |
| DEVICE_JWT_SECRET | Обязательный independent device JWT key, 32..256 символов; отличается от staff/QR keys |
| ALLOWED_ORIGINS | Точные origins через запятую, без wildcard/path |
| GUEST_MENU_URL | Полный HTTP(S) URL страницы меню без query/fragment |
| APP_PROFILE | Для Compose: dev или prod; default prod |
| SPRING_PROFILES_ACTIVE | Для Maven: dev/prod |
| HTTP_PORT | Loopback-порт Nginx на Docker-хосте, default 8080 |
| SERVER_PORT | Для запуска Java на хосте, default 8080 |
| BOOTSTRAP_ADMIN_USERNAME/PASSWORD | Первичное provisioning ADMIN; убрать после создания |

В dev меню/столики создаёт идемпотентный seeder, отключаемый app.demo.enabled=false. Prod профиль исключает этот класс независимо от значения флага. Production не создаёт demo credentials/заказы.

JWT_SECRET и QR_SECRET храните независимо и постоянно в secret storage/ENV. Ротация JWT_SECRET немедленно инвалидирует REST токены и новые CONNECT; существующие WS соединения следует перезапустить. TTL настраивается app.jwt-ttl-minutes (1..60). Отзыв QR одного стола повышает qrTokenVersion в БД. QR можно сфотографировать и переслать; он подтверждает владение ссылкой, а не физическое присутствие. Лимиты и отзыв уменьшают риск, но не заменяют присутствие/персонал.

## Reverse proxy и TLS

Compose публикует Nginx на `127.0.0.1` Docker-хоста. Используйте Docker Engine 28+ со стандартной bridge-изоляцией и Docker Compose 2.33.1+. Публикация направляет трафик на выделенный интерфейс Nginx `172.30.254.2` в сети `ingress`; локальные процессы Docker-хоста с доступом к этому порту входят в границу доверия. Держите в сети `ingress` только Nginx и агент ngrok, если агент работает в Docker. Nginx берёт последнее значение `X-Forwarded-Proto` только на этом интерфейсе. На остальных интерфейсах он использует схему своего соединения. Nginx пересоздаёт `X-Forwarded-For` и идентификатор корреляции.

Backend и PostgreSQL остаются без опубликованных портов в основной конфигурации. Nginx подключается к backend по закрытой сети `proxy` с адреса `172.30.254.10`. В prod Tomcat принимает forwarded-заголовки только от этого адреса. При конфликте подсетей согласованно измените IPAM и адреса сервисов в Compose, адрес ingress в Nginx и адрес proxy в `application-prod.yml`. Для прямого TLS на Nginx используйте отдельную конфигурацию размещения из `infra/nginx/tls.conf.example`.

### Выкладка за ngrok

Сохраните существующие значения секретов и production-базу. В действующем `.env` должны быть `APP_PROFILE=prod`, точный origin `https://menu-qr-system.vercel.app` в `ALLOWED_ORIGINS` и `GUEST_MENU_URL=https://menu-qr-system.vercel.app/menu`.

```sh
docker compose config --quiet
docker compose build backend
docker compose up -d --wait --wait-timeout 180 backend nginx
docker compose exec -T nginx nginx -t
docker compose port nginx 80
```

Для агента на Docker-хосте upstream должен совпадать с результатом последней команды. При стандартном порте запустите агент с уже настроенными учётными данными.

```sh
ngrok http http://127.0.0.1:8080 --url https://tables-zipfile-galleria.ngrok-free.dev
```

Для существующего агента в Docker снимите публикацию Nginx через override и подключите контейнер агента к сети стека `restaurant-ordering_ingress`. Укажите upstream `http://nginx:80`. Для Compose-проекта с другим именем используйте соответствующий префикс сети.

```yaml
# compose.ngrok-container.yml
services:
  nginx:
    ports: !reset []
```

Передайте `-f compose.yml -f compose.ngrok-container.yml` в команды `config`, `build`, `up` и `exec` выше. Для уже созданного контейнера агента подключение выглядит так.

```sh
docker network connect restaurant-ordering_ingress <ngrok-container>
```

Если агент управляется отдельным Compose-проектом, объявите `restaurant-ordering_ingress` внешней сетью в его конфигурации.

### Проверка публичного адреса

```sh
BASE=https://tables-zipfile-galleria.ngrok-free.dev
ORIGIN=https://menu-qr-system.vercel.app
for route in devices:GET pairings:POST; do
  curl -si -X OPTIONS "${BASE}/api/hardware/${route%:*}" \
    -H "Origin: ${ORIGIN}" -H "Access-Control-Request-Method: ${route#*:}" \
    -H 'Access-Control-Request-Headers: authorization, content-type, ngrok-skip-browser-warning, idempotency-key, x-correlation-id' \
    -H 'ngrok-skip-browser-warning: 1'
done
curl -si "${BASE}/api/hardware/devices" -H "Origin: ${ORIGIN}" -H 'ngrok-skip-browser-warning: 1'
curl -si http://127.0.0.1:8080/api/hardware/devices
curl -si --http1.1 --max-time 5 "${BASE}/ws" \
  -H "Origin: ${ORIGIN}" -H 'ngrok-skip-browser-warning: 1' \
  -H 'Connection: Upgrade' -H 'Upgrade: websocket' -H 'Sec-WebSocket-Version: 13' \
  -H 'Sec-WebSocket-Key: dGhlIHNhbXBsZSBub25jZQ==' -H 'Sec-WebSocket-Protocol: v12.stomp'
```

Ожидаемые результаты по порядку — `200` или `204` с точным origin и всеми запрошенными CORS headers, `401 UNAUTHORIZED` без JWT, `426 TLS_REQUIRED` на loopback HTTP и `101 Switching Protocols` для WebSocket. После `101` curl может завершиться по таймауту, поскольку соединение остаётся открытым. Loopback-проверка относится к размещению с агентом на хосте. Для создания pairing и тестового устройства используйте изолированный прогон ниже.

Nginx access log исключает query string, Authorization и body. Backend не логирует QR/JWT/пароли. Не включайте HTTP body/STOMP debug logging на production.

## Сохранность и миграции

Именованный volume postgres-data сохраняется при restart и down. Делайте pg_dump в защищённое хранилище, проверяйте восстановление. Не меняйте применённые Flyway файлы; V3 добавляет hardware tables, следующие изменения оформляйте V4+. ddl-auto=validate не изменяет схему. Не указывайте эту конфигурацию на неизвестную старую БД без отдельной миграции (AUDIT.md).

## Наблюдаемость

Public /actuator/health раскрывает только статус. Другие actuator endpoints не публикуются SecurityFilterChain. Micrometer meters: ordering.order.create (включая lock wait, проверку и сохранение до возврата service; commit выполняет Spring interceptor после метода), ordering.realtime.published и ordering.realtime.failed. Registry остаётся внутренним для MVP; Prometheus/export не подключён.

SLF4J фиксирует orderId, tableNumber, сумму, переходы статусов, availability/version и ошибки публикации. X-Correlation-ID помогает найти HTTP запрос. Async publisher переносит correlation MDC. Hikari pool=15, DB lock_timeout=5s, connection timeout=10s. При lock conflict API возвращает 409 CONCURRENT_UPDATE, повтор заказа сохраняет прежний key.

## Ограничения

Один instance, встроенный недолговечный broker, bounded очередь публикации. Нет durable outbox, гарантированного event replay, refresh tokens, frontend build, оплаты или складского учёта. Rate limiting в приложении локальное, в Nginx по IP: общий NAT может делить лимит. Выберите значения app.order-rate-limit/app.login-rate-limit/app.qr-rate-limit и Nginx rates под ресторан.

Включение/роль staff меняются администрацией БД в текущем MVP; публичного password reset/disable UI нет. Удаление/отключение account влияет на REST немедленно; существующий WS использует права CONNECT до истечения JWT (максимум TTL). Авторизованные JWT храните в памяти клиента, используйте HTTPS.

Production выкладка, DNS/TLS, backup automation и проверка настоящих React приложений на смартфоне/кухонном экране требуют инфраструктуры и frontend команды; автоматического deployment в CI нет.

## Integration tests без Docker

По умолчанию `clean verify` использует Testcontainers PostgreSQL. Для уже подготовленного отдельного тестового сервера можно явно задать:

```powershell
$env:IT_DB_SERVER = 'jdbc:postgresql://127.0.0.1:55432'
$env:IT_DB_USERNAME = '<test user>'
$env:IT_DB_PASSWORD = '<test password>'
.\mvnw.cmd clean verify
```

На этом сервере заранее создайте три **пустые тестовые** базы `ordering_integration`, `ordering_production` и `ordering_hardware`. Не используйте рабочие ресторанные базы. Optional IT_DB_PREFIX добавляется к каждому имени. Тесты создают настоящие данные и выполняют Flyway; native режим не использует H2 и не имитирует PostgreSQL. Для повторного полного запуска подготовьте пустые базы заново. При отсутствии IT_DB_SERVER используется обычный Testcontainers путь, ошибки Docker не скрываются.

## Hardware operations

Новый обязательный environment key DEVICE_JWT_SECRET должен отличаться от JWT_SECRET/QR_SECRET. Compose передаёт его backend. V3 additive migration не меняет V1/V2 или kitchen statuses.

Production hardware routes требуют secure request. Настоящий staff CORS preflight обрабатывается до TLS-проверки и аутентификации. Обычные HTTP-запросы к staff hardware и Device API получают `426 TLS_REQUIRED`.

Изолированный регрессионный прогон использует Docker, Python 3 и OpenSSL. Он собирает backend, поднимает временный TLS edge перед Nginx и проверяет CORS, доверенные и недоверенные forwarded-заголовки, pairing, enrollment, device token, config, heartbeat и WebSocket. Стенд использует отдельный Compose project и временную PostgreSQL в tmpfs. Запускайте его на Docker Engine, где тестовые подсети свободны.

```sh
python3 scripts/verify-ngrok-ingress.py
```

Pairing, mapping, leases, безопасная inspection, rotation/revoke, metrics, retention и recovery: [HARDWARE_RUNBOOK.md](HARDWARE_RUNBOOK.md). Отдельный Windows native test cluster: [HARDWARE_TESTING.md](HARDWARE_TESTING.md). Не подтверждайте inspection без физической проверки.

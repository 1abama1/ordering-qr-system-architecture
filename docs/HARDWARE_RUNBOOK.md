# Hardware operations and recovery

Backend hardware API готов для подключения клиентов. Для реального пуска сначала обновите Gateway heartbeat и React binding по [HARDWARE_PROTOCOL.md](HARDWARE_PROTOCOL.md). Локальные integration tests не подтверждают работу физического конвейера.

## Deployment

1. Сделайте защищённый backup существующей PostgreSQL и проверьте восстановление на отдельном сервере. V4 расширяет схему, не изменяйте V1–V3 и не выполняйте Flyway clean.
2. Добавьте независимый `DEVICE_JWT_SECRET` из 32 random bytes, например `[Convert]::ToHexString([Security.Cryptography.RandomNumberGenerator]::GetBytes(32))`. Compose требует его через `.env`; native Java читает environment. Не используйте JWT_SECRET/QR_SECRET повторно.
3. Обеспечьте HTTPS/WSS и trusted ingress. Prod использует native forwarded headers с доверенным Docker range 172.16/12. Для другой proxy сети задайте точный internal-proxies; direct backend port недоступен клиентам. Proxy перезаписывает forwarded headers. Неверная secure detection или HTTP дают 426 на hardware production routes.
4. Примените обычный backend deployment с Flyway; ожидаются V1/V2/V3/V4 successful. Новый модуль не меняет значения kitchen order statuses.
5. Проверьте health, guest QR ordering, staff login, KDS и stop-list. Hardware snapshots должны показывать OFFLINE для ещё не зарегистрированных/не подключённых devices.

Не откатывайте приложение к версии без hardware awareness при in-flight deliveries. Сначала остановите intake, разберите неопределённые команды и сохраните аудит. Rollback schema автоматически не предусмотрен.

## Первое подключение

1. ADMIN POST pairings `{name}`; передайте одноразовый code оператору Gateway по доверенному каналу, TTL 5 минут.
2. Gateway enroll → хранит secret в Windows Credential Manager → получает device token. У backend нет повторного GET secret.
3. Обновлённый Gateway выполняет serial handshake и передаёт полный heartbeat каждые 5 секунд. Offline TTL по умолчанию 15 секунд. Состояние Gateway и готовность механизма отображаются отдельно.
4. Pause intake. ADMIN сохраняет шесть table-to-station mappings существующих active tables. Сверьте каждую физическую позицию с маркировкой.
5. Проверьте E-stop и неподвижность. Для TIMED_CONVEYOR выполните локальный RESET_FAULT при необходимости, поставьте груз на старт, подтвердите HOME и осмотр в Tauri. Для сенсорной платы проверьте позицию. При inspection block отправьте ADMIN confirmation только после физической проверки и свежего paused safe heartbeat.
6. Unpause, дождитесь `safeToAcceptCommands=true`. Оно отражает backend gating, а не сертификацию физической безопасности; создание команды дополнительно проверяет очередь.
7. React authenticated CONNECT → binding → control SUBSCRIBE receipt → lease renew каждые 10 секунд. Gateway перечитывает config, получает controlSessionId.
8. Проверьте UP/YES в выделенной вкладке: другая вкладка, включая того же пользователя, не получает input. Проверяйте на безопасном UI context.

Доставку запускайте только для COMPLETED order. Наблюдайте command и отдельный delivery attempt через REST. После TIMED_DONE визуально проверьте заказ у назначенного столика. В разделе «В пути» подтвердите прибытие. При недоезде оставьте заказ без подтверждения, выполните локальный STOP и осмотр. Каждая следующая отправка требует новой установки и HOME. ARRIVED не равно PICKED_UP; pickup подтверждает staff отдельно.

## Неопределённый исход

| Симптом | Действие |
|---|---|
| agent STALE/OFFLINE | проверьте питание Gateway/network/token/heartbeat; новый heartbeat не отменяет uncertain command |
| agent ONLINE, serial false | проверьте USB/COM, питание Arduino и handshake; не подставляйте фиктивные true flags |
| firmware incompatible | согласуйте firmware `1.0.x`, protocol 1 и capabilities; не обходите readiness |
| NEEDS_INSPECTION после timeout/restart/serial reset | остановите intake, физически установите положение/состояние и проверьте отсутствие активного движения |
| ACK response потерян | Gateway сверяет локальный journal/Arduino; не повторяет мотор по HTTP retry |
| CONTROL_SESSION_BUSY | существующая вкладка DELETE/disconnect либо дождитесь lease; implicit takeover отсутствует |
| кнопка dropped/unbound | проверьте actual CONNECT UUID, exact subscription, lease, config control ID, serial epoch и часы Gateway |
| старый eventId с другим payload → 409 | исправьте durable outbox: повторяйте неизменённое evidence или создайте новый eventId для нового события |

Для снятия inspection: intake paused, fresh online serial/Arduino, compatible firmware, safe stationary READY/ARRIVED, подтверждённая HOME в timed mode либо известная станция в сенсорном режиме, no activeCommandId, fault cleared. Затем ADMIN `POST devices/{id}/inspection {confirmed:true}`. Исторические commands/deliveries сохраняют NEEDS_INSPECTION с inspectionResolvedAt. Это не доказательство доставки. Разрешённый повтор доставки создаётся новым staff key после проверки заказа и состояния; уже ARRIVED/PICKED_UP повторно не отправляется.

REQUEST_STOP — сетевой запрос, выполняется только при advertised STOP. Он не гарантирует немедленную остановку и не заменяет аппаратную аварийную цепь. После STOPPED незавершённое движение требует inspection.

## Rotation / revoke

Плановая rotation: pause stationary device → ADMIN pairing `{name,deviceId}` → Gateway enroll → заменить secret в OS storage → новый token → полный heartbeat → inspection при необходимости → unpause. Старые JWT/secret недействительны немедленно по credentialVersion.

При компрометации ADMIN revoke. Это прекращает API доступ/binding и отмечает неопределённое движение; **не является удалённой гарантией выключения мотора**. Действуйте локальной safety процедурой. Re-enrollment того же deviceId возможен новым ADMIN pairing, без создания общей embedded credential.

## Metrics and storage

Micrometer meters внутренние; публичный actuator metrics/Prometheus exporter не включён. Для экспорта настройте отдельную защищённую инфраструктуру.

| Meter | Смысл |
|---|---|
| device_online_count | число неотозванных fresh agents |
| device_heartbeat_age | максимальный возраст heartbeat среди имеющих observation неотозванных устройств, секунды; 0 при отсутствии |
| hardware_command_created | созданные commands, tag action |
| hardware_command_failed | terminal FAILED/EXPIRED |
| hardware_command_duration | время от создания до terminal transition |
| hardware_command_needs_inspection | команды, переведённые в uncertainty |
| hardware_button_events | прошедшие DTO/auth входные button calls до semantic drop |
| hardware_button_dropped | dropped input, bounded reason tag |
| hardware_control_sessions_active | leases по БД до TTL, может включать уже disconnected до expiry |

IDs не используются как metric labels. Наблюдайте также ordering.realtime.failed, DB lock wait, scheduler failures и размер command history. Maintenance раз в секунду; retention раз в минуту. Telemetry <=1000 samples/device после sweep и retention 7 дней; audit 180 дней. Command/event/delivery history сохраняется. Не используйте DELETE history как способ снять inspection.

## Config defaults

Все свойства под `app.hardware` / relaxed environment `APP_HARDWARE_*`:

| Property | Default / permitted |
|---|---|
| jwt-secret | required, 32..256 chars |
| token-seconds | 600 / 30..3600 |
| offline-seconds | 15 / 10..300 |
| pairing-seconds | 300 / 30..600 |
| control-seconds | 30 / 10..60 |
| button-ttl-millis | 1500 / 100..2000 |
| max-pending-polls | 64 / 1..256 |
| telemetry-retention-days | 7 / 1..365 |
| enroll/auth/pairing/command-per-minute | 10 / 30 / 10 / 60 |

Для JWT key используйте именно DEVICE_JWT_SECRET, связанный в application.yml. Если меняете button TTL/control TTL, согласуйте client expiries/renew. Несколько backend replicas с текущим in-memory STOMP session registry не поддерживаются.

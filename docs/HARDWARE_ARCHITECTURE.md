# Hardware module

`com.restaurant.ordering.hardware` расширяет существующий modular monolith. `OrderService`, QR verification, цены, stop-list и значения `PENDING / COOKING / COMPLETED` сохранены. Миграция V3 только добавляет hardware tables; V1/V2 не изменены.

```mermaid
flowchart LR
  React[React staff UI] -->|staff JWT / REST| Backend[Spring Boot hardware]
  Backend -->|transactions / locks| PG[(PostgreSQL)]
  Gateway[Tauri Gateway] -->|device JWT / heartbeat / long poll| Backend
  Gateway -->|typed serial protocol| Arduino[Arduino Uno + L298N]
  Arduino --> Conveyor[Conveyor]
  Arduino -->|six buttons| Gateway
  Backend -->|STOMP hint| React
```

Arduino не получает JWT, SQL или order IDs как бизнес-правила. Frontend не получает serial transport или device secret. Backend определяет столик по сохранённому заказу, затем физическую станцию по ADMIN mapping.

## Границы

| Package | Ответственность |
|---|---|
| `enrollment`, `security` | одноразовые pairing codes, независимые credentials/JWT, rotation, revoke, limits |
| `device` | typed REST, observations, readiness, authoritative mappings, общий JDBC repository |
| `command` | durable queue, transitions, dispatch fence, expiry, uncertainty, asynchronous poll |
| `delivery` | история попыток и отдельный pickup |
| `controlsession` | staff + browser UUID + фактический серверный WS session + lease |
| `input` | epoch/sequence/TTL/edge dedup, только ephemeral input |
| `realtime` | post-commit hints через существующий bounded publisher |
| `telemetry`, `config`, `contract` | maintenance, meters, настройки, DTO/enums |

Новые services используют существующий transaction manager. `HardwareSql` нормализует Java `Instant` в JDBC `Timestamp`; время в БД — `timestamptz`. JPA order lock и JDBC hardware writes участвуют в одной Spring transaction. Статусы заказа hardware не меняет.

## Хранение и блокировки

V3 создаёт devices, hashed credentials, pairings, station mappings, control sessions, commands, command events, deliveries, input cursors, bounded telemetry и audit log. Foreign keys связывают attempts с существующим order/table/staff.

Создание MOVE сначала берёт transaction advisory lock idempotency key, затем order row lock, shared table lock и device row lock. Другие операции с устройством берут device row lock перед command rows. Выбор доступного устройства и queued command использует `FOR UPDATE SKIP LOCKED`. Автоматическое распределение работает только между подходящими mapped devices.

Partial unique indexes запрещают два unresolved MOVE для одного устройства или заказа. `NEEDS_INSPECTION` остаётся unresolved, пока ADMIN явно не подтвердит inspection. Control acquisition сериализован device lock; partial unique index разрешает только одну не завершённую привязку на устройство. Повтор одного idempotency key проверяет также fingerprint и staff identity.

Queue хранит lease verifier, serial epoch, fencing counter, attempts, timestamps и monotonic version. Lease token возвращается только в первом ответе long poll, в GET snapshots его нет. MOVE после lease не выдаётся заново даже при потере HTTP ответа. ACK переводит в DISPATCHED **до serial write**; Gateway обязан дождаться ACK 204.

## Доставка и восстановление

Command и delivery — разные модели. Delivery attempt создаётся вместе с MOVE. TIMED_CONVEYOR резервирует устройство и заказ до подтверждения прибытия после TIMED_DONE. После ARRIVED нужен отдельный staff `confirmed=true` pickup. При inspection исторический результат остаётся `NEEDS_INSPECTION`; записывается `inspectionResolvedAt`, а не выдуманный ARRIVED. Повторная попытка после разрешённой неуспешной доставки имеет новый command ID/key и следующий attempt. Повтор после ARRIVED/PICKED_UP запрещён.

PostgreSQL — источник истины. После backend restart LEASED/DISPATCHED не возвращаются в очередь; expiry переводит неопределённое движение в inspection. Browser bindings после restart перестают действовать, поскольку фактических WS sessions больше нет. React перечитывает REST snapshots и создаёт новую binding.

Input не является durable task: сохраняется только bounded cursor на device/serial epoch, last sequence и pressed buttons. Истории нажатий для replay нет. После commit отправка проверяет expiry, а outbound interceptor заново проверяет lease, principal, staff enabled, точный WS session и subscription. Потеря кнопки при disconnect/overload допустима; повторное UI-действие недопустимо.

## Ограниченные ресурсы

Long polling использует `DeferredResult`, до 20 секунд, один pending request на device, 64 глобально по умолчанию. Ожидание не держит servlet thread, DB connection или lock. Scheduler: 2 threads, poll sweep 250 ms, expiry sweep 1 s. Текущий токен/credential version перепроверяются перед lease. Realtime сохраняет существующие 2–4 threads/256 queue и bounded WS buffers. Не заявляется гарантия latency.

Inventory ограничен 200 записями устройств, включая отозванные. Telemetry очищается раз в минуту: максимум 1000 samples/device и 7 дней по умолчанию. Pairings после expiry хранятся ещё сутки, bindings — 7 дней, audit — 180 дней. Commands, command evidence и delivery history автоматически не удаляются: их размер учитывайте в backup/storage planning.

Нужен один backend instance. STOMP sessions и rate limits локальны процессу; несколько replicas требуют отдельной архитектуры session routing и broker. Redis/Kafka/RabbitMQ не добавлены.

Контракт: [HARDWARE_PROTOCOL.md](HARDWARE_PROTOCOL.md). Безопасность: [HARDWARE_SECURITY.md](HARDWARE_SECURITY.md). Эксплуатация: [HARDWARE_RUNBOOK.md](HARDWARE_RUNBOOK.md).

# Hardware REST API — hardware.v1

Все пути относительны к backend origin. Production требует HTTPS для `/api/device/**` и `/api/hardware/**`. JSON body <=32 KiB; неизвестные поля, повторяющиеся JSON keys и дробные значения integer fields отклоняются. Ошибки используют существующий `application/problem+json`, correlation header и обычный HTTP error status.

Машиночитаемые точные структуры: [hardware.v1.schema.json](../src/main/resources/contracts/hardware.v1.schema.json), JSON Schema draft 2020-12. В таблицах имя типа означает `$defs/<имя>`. Все response fields присутствуют; nullable поля имеют значение `null`. Поля без `required` во входных структурах можно опустить. Additional properties запрещены. Проверки domain/ownership/state/freshness выполняются сверх JSON Schema. Dev OpenAPI `/v3/api-docs` содержит `HardwareV1*` DTO schemas и отдельный `deviceBearerAuth`; production docs отключены.

## Staff API

`Authorization: Bearer <staff JWT>`; ADMIN и KITCHEN, если явно не указано ADMIN. Guest QR/tableToken и device JWT здесь не действуют.

| Method / path | Request | Success | Основные ограничения |
|---|---|---|---|
| POST `/api/hardware/pairings` | PairingRequest | 201 PairingResponse, no-store | ADMIN, одноразовый код TTL 300 s |
| GET `/api/hardware/pairings/{id}` | — | 200 PairingProgress, no-store | ADMIN-владелец, статус без кода |
| GET `/api/hardware/devices` | — | 200 DeviceView[] | до 200 устройств |
| GET `/api/hardware/devices/{id}` | — | 200 DeviceView | credentials отсутствуют |
| GET `/api/hardware/devices/{id}/diagnostics` | — | 200 Diagnostics | ADMIN, живая привязка и последние 50 записей аудита |
| POST `/api/hardware/devices/{id}/revoke` | без body | 204 | ADMIN, немедленный отзыв |
| PUT `/api/hardware/devices/{id}/mappings` | Mappings | 200 DeviceView | ADMIN, paused, без active commands |
| POST `/api/hardware/devices/{id}/inspection` | Confirmation | 200 DeviceView | ADMIN, свежие stationary observations, paused |
| POST `/api/hardware/commands` | CreateCommand | 201 CommandView | одинаковый key/body/staff возвращает ту же команду с 201 |
| GET `/api/hardware/commands/{id}` | — | 200 CommandView | authoritative snapshot |
| GET `/api/hardware/commands?deviceId={uuid}&limit=50` | — | 200 CommandView[] | limit 1..100, newest first |
| POST `/api/hardware/commands/{id}/cancel` | без body | 200 CommandView | только QUEUED; повтор CANCELLED идемпотентен |
| POST `/api/hardware/control-sessions` | CreateControlSession | 201 ControlSession | фактический authenticated CONNECT обязателен |
| GET `/api/hardware/control-sessions/{id}` | — | 200 ControlSession | только staff owner |
| PUT `/api/hardware/control-sessions/{id}/lease` | без body | 200 ControlSession | owner, живая WS subscription, lease ещё действителен |
| DELETE `/api/hardware/control-sessions/{id}` | без body | 204 | только owner |
| GET `/api/hardware/deliveries?orderId={id}` | — | 200 DeliveryView[] | все attempts; `[]` означает NOT_REQUESTED в UI |
| GET `/api/hardware/deliveries/eligible` | — | 200 DeliveryBoardOrder[] | завершённые заказы с активным столиком, доступные для новой попытки |
| GET `/api/hardware/deliveries/board?view=ACTIVE` | — | 200 DeliveryBoardOrder[] | также READY, ARRIVED и HISTORY |
| POST `/api/hardware/deliveries/{id}/arrival` | Confirmation | 200 DeliveryView | ADMIN/KITCHEN после TIMED_DONE, отдельная запись аудита |
| POST `/api/hardware/deliveries/{id}/pickup` | Confirmation | 200 DeliveryView | только ARRIVED, не меняет kitchen status |

`PairingRequest.deviceId`, если указан, означает **rotation существующего устройства**, включая recovery после revoke. Rotation живого устройства требует paused/stationary. Pairing не является credential; обменять его можно один раз. Повторная выдача секрета через GET отсутствует.

DeliveryBoardOrder содержит `orderId`, текущий `tableNumber`, `completedAt` и последний `delivery` либо null. Оба списка принимают `before` (exclusive order ID) и `limit` (1…50, по умолчанию 30). Порядок записей по убыванию orderId. READY включает первый запуск и разрешённые повторы после FAILED, CANCELLED или закрытой проверки. ACTIVE показывает QUEUED, DISPATCHED, MOVING, TIMED_DONE и незакрытую проверку. HISTORY показывает PICKED_UP, FAILED, CANCELLED и NEEDS_INSPECTION. Полная история попыток остаётся доступна по orderId. Готовность Gateway и mapping проверяются при создании команды.

Пример начального pairing:

```json
{"name":"Kitchen gateway"}
```

Пример ADMIN mapping: шесть уникальных существующих active tables и permutation физических stations 1..6:

```json
{"mappings":[{"tableNumber":1,"station":4},{"tableNumber":2,"station":1},{"tableNumber":3,"station":6},{"tableNumber":4,"station":2},{"tableNumber":5,"station":3},{"tableNumber":6,"station":5}]}
```

Обычная отправка заказа:

```json
{"orderId":123,"action":"MOVE_TO_TABLE","idempotencyKey":"94424244-9b8c-4f2c-9552-6bd3a779ce8a"}
```

Опциональный `deviceId` выбирает конкретное устройство, но не разрешает обойти проверки. Backend блокирует order, требует COMPLETED, читает authoritative table и mapping. Полей `tableNumber`, `targetStation`, `raw` в запросе нет. При автоматическом выборе используется подходящее доступное mapped device. Неизвестный order → 404; отсутствующий mapping/неприготовленный заказ → 409.

Typed control request:

```json
{"deviceId":"dc0e7374-9cbd-48c9-9573-2b3b8e18c040","action":"REQUEST_STATUS","idempotencyKey":"63117b58-729c-4c1e-8598-cf0df047eb50"}
```

Для REQUEST_STOP/REQUEST_STATUS `orderId` отсутствует; device должен явно advertise wire action STOP/STATUS. STOP не является физической аварийной остановкой. Raw serial и ручное позиционирование не реализованы. Отдельного diagnostic mode нет.

CreateControlSession:

```json
{"deviceId":"dc0e7374-9cbd-48c9-9573-2b3b8e18c040","browserClientInstanceId":"a969bdf1-a259-419f-9d36-2d32c6904c23"}
```

Response включает `controlSessionId`, `deviceId`, `staffUserId`, `browserClientInstanceId`, фактический `boundWebSocketSessionId`, `createdAt`, `expiresAt`, `lastRenewedAt`. Значение bound session задаётся сервером. Совпадающий browser UUID в нескольких CONNECT делает binding неоднозначным и отклоняется. ADMIN не получает доступ к чужой control lease автоматически; takeover endpoint не добавлен.

Inspection/pickup confirmation:

```json
{"confirmed":true}
```

## Device API

Только POST enroll/token публичны; остальные пути требуют отдельный device bearer JWT с issuer `restaurant-hardware`, audience `ordering-device`, scope `hardware.v1`. Staff JWT отклоняется. Device identity берётся из verified JWT; optional body deviceId обязан совпадать. Secrets и tokens нельзя передавать в URL. Единственный разрешённый query parameter — waitSeconds для next.

| Method / path | Request | Success |
|---|---|---|
| POST `/api/device/enroll` | Enroll | 200 Enrolled, no-store |
| POST `/api/device/auth/token` | Authenticate | 200 DeviceToken, no-store |
| GET `/api/device/config` | — | 200 DeviceConfig |
| POST `/api/device/heartbeat` | Heartbeat | 204 |
| POST `/api/device/telemetry` | Telemetry | 204 |
| GET `/api/device/commands/next?waitSeconds=20` | — | 200 LeasedCommand либо 204 no work |
| POST `/api/device/commands/{id}/ack` | Ack | 204 |
| POST `/api/device/commands/{id}/events` | CommandEvent | 204 |
| POST `/api/device/buttons/events` | ButtonEvent | 204, включая безопасно dropped input |

Optional `X-Hardware-Contract: hardware.v1` проверяется, если присутствует. Every device JSON message содержит `contract:"hardware.v1"`; command messages дополнительно `version:1`. `simulation:true` запрещён.

```json
{"contract":"hardware.v1","pairingCode":"0123456789abcdef01234567"}
```

Enrolled: `{contract,deviceId,deviceSecret}`. Секрет — 32 случайных байта hex, сохраняется Gateway в OS credential storage; сервер хранит только SHA-256 verifier. Authenticate: `{contract,deviceId,deviceSecret}`. DeviceToken: `{contract,accessToken,expiresAt,scopes:["hardware.v1"]}`, TTL 600 s. Токен не заменяет heartbeat.

DeviceConfig имеет ровно `{contract,deviceId,stationMapping,browserSessionId,browserSessionExpiresAt}`. `browserSessionId` здесь — **controlSessionId**, не browserClientInstanceId. Оба session поля null при отсутствии живой binding. `stationMapping` — шесть физических stations в порядке возрастания tableNumber; при ещё не настроенном mapping `[1,2,3,4,5,6]` является только совместимым display default и не разрешает доставку. Gateway должен обновлять config после bind/renew/reconnect.

Полный heartbeat для разрешения hardware операций:

```json
{
  "contract":"hardware.v1",
  "deviceId":"dc0e7374-9cbd-48c9-9573-2b3b8e18c040",
  "sessionId":"7d4d6378-2137-4096-a138-e74512091cdd",
  "state":"READY",
  "paused":false,
  "simulation":false,
  "serialConnected":true,
  "arduinoDetected":true,
  "firmwareVersion":"1.0.0",
  "protocolVersion":1,
  "safe":true,
  "currentPosition":1,
  "activeCommandId":null,
  "buttonControllerOnline":true,
  "faultCode":null,
  "capabilities":["BUTTONS","CONVEYOR"],
  "supportedActions":["MOVE_TO"]
}
```

`sessionId` — serial session epoch; меняется после serial reconnect/reset, а не на каждом heartbeat. `safe` — observation от локального safety controller, не сертификат безопасности. Минимальный legacy heartbeat `{contract,deviceId?,sessionId,state,paused,simulation:false}` принимается, но очищает отсутствующие safety observations. Он показывает agent ONLINE и **не делает conveyor ready**. Firmware compatibility: protocol 1, version `1.0.<digits>`, CONVEYOR capability. Для кнопок нужны BUTTONS capability и button controller online. Для сенсорной платы требуется currentPosition. Для TIMED_CONVEYOR используются currentPosition=null, estimatedPosition=null, homeConfirmed=true и READY перед стартом. После отсечки приходит TIMED_DONE, homeConfirmed=false и estimatedPosition=1…6. AWAITING_HOME и локальная CALIBRATING блокируют отправку.

LeasedCommand (единственный ответ, содержащий lease token):

```json
{"contract":"hardware.v1","commandId":"2560e4b0-ef7b-424a-b865-8f6b3f521564","deviceId":"dc0e7374-9cbd-48c9-9573-2b3b8e18c040","action":"MOVE_TO","targetStation":4,"orderId":123,"issuedAt":"2026-11-24T12:00:00Z","expiresAt":"2026-11-24T12:01:00Z","leaseToken":"<64 hex characters>","attempt":1,"version":1}
```

Для wire STOP/STATUS `targetStation=0`, `orderId=0`. Эти значения запрещены для MOVE_TO. Staff snapshot показывает business action и отдельный monotonic `fencingVersion`; wire `version=1` — версия протокола, не fence.

```json
{"contract":"hardware.v1","leaseToken":"<current lease token>","version":1}
```

ACK 204 разрешает Gateway **одну** локальную dispatch попытку. Повтор ACK не разрешает повторный serial write. Command event:

```json
{"contract":"hardware.v1","eventId":"896a8814-c2b6-4016-b0dd-d3eb290c1258","commandId":"2560e4b0-ef7b-424a-b865-8f6b3f521564","version":1,"kind":"ARRIVED","occurredAt":"2026-11-24T12:00:15Z","station":4}
```

`station` обязательна для TIMED_DONE, в остальных событиях необязательна. `errorCode` optional; supplied station обязан совпадать с target MOVE. Error code только `[A-Z0-9_]{1,64}`; произвольный exception/serial log сервер не принимает. Legacy Gateway может не присылать station, поэтому ARRIVED — доверенное protocol assertion от authenticated Gateway о sensor event, а не независимое измерение backend. ACK/HTTP успех/timeout/heartbeat ARRIVED сами по себе delivery не завершают.

ButtonEvent, все часы UTC:

```json
{"contract":"hardware.v1","eventId":"4598d978-337b-4bca-af76-a80c216ce736","deviceId":"dc0e7374-9cbd-48c9-9573-2b3b8e18c040","sessionId":"7d4d6378-2137-4096-a138-e74512091cdd","seq":42,"button":"YES","edge":"PRESS","occurredAt":"2026-11-24T12:00:20Z","expiresAt":"2026-11-24T12:00:21.500Z","browserSessionId":"c6c7eebb-cc21-4f4e-b767-ce60e71adbd9","simulation":false}
```

`occurredAt` — момент наблюдения serial event Gateway; backend фиксирует время приёма для проверки freshness. TTL <=1500 ms по умолчанию, future skew <=250 ms. `seq` обязателен, unsigned 32-bit, монотонен внутри epoch. После wrap создайте новый epoch. Duplicate/stale/unbound/expired inputs → 204 без UI-действий, счётчик dropped с причиной. 429 означает rate limit, не успешную доставку. Button endpoint не replay queue.

## Ошибки

| HTTP | Codes / случаи |
|---|---|
| 400 | INVALID_REQUEST, INVALID_DEVICE_PROTOCOL, PAIRING_INVALID для неизвестного code; JSON/validation/unknown fields, URL secrets |
| 401 | UNAUTHORIZED; wrong token class, revoked/rotated credentials, expired JWT; DEVICE_REVOKED при отказе выдачи lease |
| 403 | FORBIDDEN; RBAC, чужое device/command/control |
| 404 | DEVICE_NOT_FOUND, HARDWARE_COMMAND_NOT_FOUND, ORDER_NOT_FOUND, TABLE_NOT_FOUND, DELIVERY_NOT_FOUND, CONTROL_SESSION_EXPIRED для неизвестной binding |
| 409 | PAIRING_INVALID, CONTROL_SESSION_BUSY, CONTROL_SESSION_EXPIRED, HARDWARE_COMMAND_CONFLICT, HARDWARE_COMMAND_EXPIRED, CONVEYOR_BUSY, CONVEYOR_FAULT, DEVICE_OFFLINE, DEVICE_NOT_READY, DEVICE_REVOKED, DELIVERY_NOT_ALLOWED, INVALID_COMMAND_TRANSITION, COMMAND_REQUIRES_INSPECTION, INVALID_DEVICE_PROTOCOL, TABLE_INACTIVE, CONCURRENT_UPDATE |
| 410 | PAIRING_EXPIRED |
| 426 | TLS_REQUIRED |
| 429 | RATE_LIMITED; enrollment/auth policy responses include Retry-After: 60; poll capacity также возвращает 429 |
| 503 | DEVICE_OFFLINE при shutdown pending long poll |

Список кодов уточняйте по `problem.code`; текст detail предназначен человеку. REST snapshots после reconnect обязательны: STOMP delivery не гарантирована.

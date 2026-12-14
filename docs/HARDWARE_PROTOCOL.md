# hardware.v1 protocol and lifecycle

Единая спецификация: [JSON Schema](../src/main/resources/contracts/hardware.v1.schema.json), [REST](HARDWARE_API.md), [STOMP](HARDWARE_EVENTS.md). Выберите JSON schema definition через `#/$defs/LeasedCommand`, `#/$defs/ButtonEvent` и т.д. Для Rust/TypeScript generators используйте отдельный definition или dev OpenAPI `HardwareV1*`. Schema фиксирует wire shape; семантика ниже обязательна сверх structural validation.

Идентификаторы — UUID; временные метки — ISO-8601 UTC. Nil UUID запрещены для epoch/event/idempotency IDs. Версия device envelope — `contract:"hardware.v1"`. Числовой protocol/version равен 1. Business action MOVE_TO_TABLE переводится в wire MOVE_TO; REQUEST_STOP → STOP; REQUEST_STATUS → STATUS. Ни один endpoint не принимает raw serial string.

## Readiness

| Уровень | Условие |
|---|---|
| Agent ONLINE | verified non-revoked identity, heartbeat свежее 15 s |
| Serial attached | serialConnected + arduinoDetected |
| Firmware compatible | protocolVersion=1, firmwareVersion соответствует `1.0.[0-9]+`, CONVEYOR capability |
| Conveyor observed ready | reported safe, для TIMED_CONVEYOR нужны READY и homeConfirmed, для сенсорной платы нужны position 1..6 и READY/ARRIVED, нет active command |
| Safe to accept MOVE | всё выше + intake unpaused + no fault + no unresolved inspection + six configured mappings; при создании дополнительно проверяется очередь |

Старый heartbeat не дополняется предположениями. Telemetry не восстанавливает readiness и не продлевает agent heartbeat TTL. `connectionGeneration` увеличивается при смене serial epoch. Fault, неизвестное движение, потеря serial или смена epoch при in-flight command вызывают inspection. Fresh heartbeat не снимает persisted block автоматически.

## Command states

```mermaid
stateDiagram-v2
  [*] --> QUEUED
  QUEUED --> LEASED: one lease
  QUEUED --> CANCELLED: staff cancel
  QUEUED --> EXPIRED: never leased
  LEASED --> DISPATCHED: REST ACK / current token and epoch
  DISPATCHED --> ACKNOWLEDGED: serial ACK assertion
  ACKNOWLEDGED --> MOVING: sensor/protocol event
  MOVING --> TIMED_DONE: timed motor off
  TIMED_DONE --> ARRIVED: staff confirmation
  TIMED_DONE --> NEEDS_INSPECTION: fault or USB loss
  MOVING --> ARRIVED: legacy target sensor assertion
  DISPATCHED --> ARRIVED: legacy reordered completion
  DISPATCHED --> SUCCEEDED: typed STATUS / STOPPED
  LEASED --> FAILED: explicit pre-execution rejection
  LEASED --> NEEDS_INSPECTION: lost/expired lease or serial
  DISPATCHED --> NEEDS_INSPECTION: uncertain execution
  ACKNOWLEDGED --> NEEDS_INSPECTION: fault / timeout
  MOVING --> NEEDS_INSPECTION: fault / timeout
```

| Input | Allowed effect |
|---|---|
| RECEIVED / SENT | diagnostic evidence only, status не продвигается |
| REST ACK + current lease verifier/epoch | LEASED → DISPATCHED; subsequent ACK idempotent, без нового разрешения serial write |
| ACKNOWLEDGED | DISPATCHED → ACKNOWLEDGED; after MOVING остаётся MOVING |
| MOVING | MOVE DISPATCHED/ACKNOWLEDGED → MOVING |
| TIMED_DONE | Только TIMED_CONVEYOR, после ACKNOWLEDGED и MOVING, обязательна station = targetStation |
| ARRIVED | Только сенсорная плата, MOVE DISPATCHED/ACKNOWLEDGED/MOVING → ARRIVED |
| STATUS | dispatched REQUEST_STATUS → SUCCEEDED |
| STOPPED | dispatched REQUEST_STOP → SUCCEEDED, unresolved motion → NEEDS_INSPECTION |
| REJECTED | LEASED/DISPATCHED → FAILED; after ACK/MOVING → NEEDS_INSPECTION |
| FAULT / NEEDS_INSPECTION | active execution → NEEDS_INSPECTION and device block; queued MOVE cancelled by safety service |
| Late terminal evidence | сохраняется applied=false и 204, terminal result не регрессирует |

Физические completion events до REST dispatch → 409 INVALID_COMMAND_TRANSITION. ACK не означает MOVING/ARRIVED. Terminal состояния: ARRIVED, SUCCEEDED, FAILED, CANCELLED, EXPIRED, NEEDS_INSPECTION. EventId global unique: повтор точного payload идемпотентен, изменение kind/time/command под тем же ID → 409.

Command deadline — 60 s с создания. Dispatch не продлевает его. Истечение QUEUED → EXPIRED. MOVE или STOP после lease/dispatch с неизвестным исходом → NEEDS_INSPECTION. Ошибка serial, sensor fault или backend restart не доказывают отсутствие движения.

Единственный automatic retry — REQUEST_STATUS, если lease истёк **до ACK**, не более трёх leases. Это read-only операция; новый lease получает новый verifier, fencingVersion и attempt, старый token не действует. После ACK REQUEST_STATUS timeout → FAILED. MOVE и STOP автоматически не повторяются.

## Fencing and physical execution

Система не обещает exactly-once physical execution. HTTP requests/evidence допускают at-least-once delivery. Idempotency действует отдельно на каждом уровне:

1. Staff key + fingerprint + staff identity → одна persisted business command.
2. Device lease выдаётся одной transaction; MOVE не re-leased.
3. Gateway сохраняет commandId локально **до** serial write и никогда не повторяет движение из-за повторного ACK/HTTP response.
4. Перед записью serial Gateway получает ACK 204 с текущим token. Backend проверяет deadline, serial epoch и readiness повторно.
5. Arduino должен дедуплицировать commandId и выдавать известный результат повтору, не включая мотор повторно.
6. Command events имеют durable eventId/fingerprint. Неопределённость заканчивается inspection, не retry движения.

Wire `version=1` сохранён для строгого существующего Rust decoder; monotonic fencingVersion виден staff snapshot и хранится в БД. Command events legacy wire не несут lease token/epoch. Поэтому event fence основан на unique command identity + первоначально leased serial epoch + запрете повторного motor lease. Защита не заменяет локальную дедупликацию Gateway/Arduino.

Gateway не выполняет expired command; не отправляет serial при ACK !=204; при потерянном ACK response считает исход неопределённым и сверяет локальное состояние. Backend может сохранить lease, ответ на который потерян: это намеренно требует inspection вместо автоматического второго движения.

## Delivery

Отсутствие attempts → UI NOT_REQUESTED. QUEUED → DISPATCHED → MOVING → ARRIVED → PICKED_UP. ACKNOWLEDGED отображается как DISPATCHED. Command FAILED/EXPIRED → delivery FAILED; CANCELLED и NEEDS_INSPECTION сохраняются отдельно. Старые attempts не перезаписываются. Inspection помечает разрешение неопределённости, но не подтверждает прибытие или получение.

## Buttons and binding

`sessionId` входного button event — serialEpoch. `browserSessionId` — controlSessionId. Это разные пространства ID. Cursor на device/epoch принимает только seq > lastSeq; expired sequence также потребляется. Duplicate edge PRESS для уже pressed button подавляется; RELEASE обновляет pressed state. Внутри epoch порядок последовательный, out-of-order события с меньшим seq теряются безопасно.

TTL: `0 < expiresAt - occurredAt <= 1500 ms`, `occurredAt >= serverNow - 1500 ms`, future skew <=250 ms, expiresAt > serverNow. Event должен совпасть с текущим epoch, controller capability и актуальной control binding/subscription. Старый control ID никогда не переадресуется новому браузеру. Buttons без подписчика отбрасываются; очереди на будущую вкладку нет. Backend не интерпретирует YES как изменение заказа.

## Согласование с соседними repositories

Проверен локальный `ordering-qr-system-gateway/docs/HARDWARE_V1.md`. Enrollment, token, config, MOVE_TO lease, ACK, minimal command event, button и telemetry shapes сохранены для его strict JSON decoder.

Обновлённый Gateway отправляет полный heartbeat с observations от handshake и STATUS Arduino каждые 5 секунд. Старый сокращённый heartbeat показывает доступность агента и блокирует выдачу движения. Gateway поддерживает MOVE_TO. STOP/STATUS включаются в supportedActions после реализации соответствующего typed dispatch.

Legacy `stationMapping` содержит только ordinal stations и не передаёт реальные table numbers. Для tables вне 1..6 Gateway UI должен перестать подписывать ordinal slot как настоящий table number либо получить отдельный будущий contract extension. Авторитетный backend mapping и выдаваемый targetStation корректны независимо от UI label.

React отправляет browser UUID в authenticated CONNECT и использует binding, lease и subscriptions по HARDWARE_EVENTS. Интеграционный тест браузера с PostgreSQL, реальным STOMP и программным Gateway подтверждает эту цепочку. Физические Arduino, COM и конвейер требуют отдельной приёмки.

## Дополнение hardware.v1 для TIMED_CONVEYOR

Новое поле capabilities содержит TIMED_CONVEYOR вместе с CONVEYOR и BUTTONS. Обновляйте backend и React до подключения новой прошивки. В heartbeat и DeviceView добавлены homeConfirmed и estimatedPosition. currentPosition остаётся null для конвейера по времени. AWAITING_HOME означает неизвестное положение, READY требует подтверждённую загрузку, CALIBRATING соответствует локальному тесту на паузе. Программный HOME через REST не предусмотрен.

V4 сохраняет режим в hardware_commands при создании. Смена режима не даёт обойти ограничение ARRIVED. TIMED_DONE завершает моторную фазу и исключает повторную выдачу. Индексы сохраняют резерв заказа и устройства до визуального подтверждения без истечения срока ожидания оператора. Физическое прибытие хранится у доставки в arrivedAt и в аудите DELIVERY_ARRIVED. Оно не превращает расчётное положение ленты в сенсорное показание. Подтверждение `POST /api/hardware/deliveries/{id}/arrival` с `{"confirmed":true}` идемпотентно. Затем сотрудник отдельно подтверждает pickup. Подготовка HOME нужна заново перед каждым MOVE.

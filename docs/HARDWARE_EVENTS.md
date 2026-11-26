# Hardware STOMP events — hardware.v1

Существующий native `/ws`, staff Authorization в CONNECT и запрет клиентских SEND сохранены. Изменения выполняются REST. Public menu subscriptions и kitchen orders channel сохраняют прежний формат.

| Destination | Доступ | Type |
|---|---|---|
| `/topic/hardware/status` | authenticated ADMIN/KITCHEN | DEVICE_STATUS, COMMAND_STATUS |
| `/topic/hardware/control/{controlSessionId}` | только фактически bound WS session, active lease и staff JWT | BUTTON_INPUT |

Каждый hardware event имеет точную форму `$defs/HardwareEvent` из [JSON Schema](../src/main/resources/contracts/hardware.v1.schema.json):

```json
{
  "eventId":"04b438fa-e868-4376-bb37-4c79a2d7cd6f",
  "type":"BUTTON_INPUT",
  "occurredAt":"2026-11-24T12:00:20.100Z",
  "deviceId":"dc0e7374-9cbd-48c9-9573-2b3b8e18c040",
  "protocolVersion":1,
  "payload":{
    "controlSessionId":"c6c7eebb-cc21-4f4e-b767-ce60e71adbd9",
    "serialEpoch":"7d4d6378-2137-4096-a138-e74512091cdd",
    "seq":42,
    "button":"YES",
    "edge":"PRESS",
    "expiresAt":"2026-11-24T12:00:21.500Z"
  }
}
```

Envelope occurredAt — backend publication timestamp; input expiresAt сохраняет исходный срок Gateway. Button/edge: UP/DOWN/LEFT/RIGHT/YES/NO, PRESS/RELEASE. Envelope eventId серверный; для дедуп UI используйте также deviceId+serialEpoch+seq. Frontend ещё раз проверяет expiresAt, ожидаемый controlSessionId и свой актуальный UI context; PRESS вызывает UI navigation/confirmation, RELEASE не должен выполнять повторное бизнес-действие. Backend не выбирает заказ за UI.

DEVICE_STATUS payload:

```json
{"state":"READY","updatedAt":"2026-11-24T12:00:20Z","activeCommandId":null,"faultCode":null,"commandStatus":null}
```

COMMAND_STATUS payload:

```json
{"state":null,"updatedAt":"2026-11-24T12:00:20Z","activeCommandId":"2560e4b0-ef7b-424a-b865-8f6b3f521564","faultCode":null,"commandStatus":"MOVING"}
```

В COMMAND_STATUS activeCommandId обозначает изменившуюся command, включая terminal result; это hint для GET command, а не текущий serial observation. Offline TTL, pickup и изменение mappings не обязаны порождать отдельный event: REST list/device/command/deliveries snapshots authoritative. Все payload nullable поля передаются явно.

## Последовательность React

1. Для каждой новой вкладки создайте случайный browserClientInstanceId. Не копируйте один UUID в несколько одновременных соединений.
2. CONNECT к `/ws` с headers `Authorization: Bearer <staff JWT>` и `browserClientInstanceId:<uuid>`. UUID сам по себе не авторизует binding.
3. Подпишитесь на status, получите REST snapshots.
4. POST control-sessions `{deviceId,browserClientInstanceId}`. Сохраните controlSessionId и expiresAt. 409 BUSY показывайте как занятость другим живым интерфейсом.
5. SUBSCRIBE exact `/topic/hardware/control/{controlSessionId}`, дождитесь RECEIPT. Только после этого принимаются кнопки и разрешается renew.
6. PUT lease каждые 10 секунд; TTL 30 секунд. Gateway должен получить актуальный control ID/expiry через config.
7. На logout отправьте DELETE и disconnect. При lease error, JWT expiry или WS loss прекратите input handling и перечитайте REST.
8. После reconnect используйте новую actual WS session и новую binding; старый control topic не переносится. Даже тому же staff нельзя использовать старую binding с другого WS connection.

```mermaid
sequenceDiagram
  participant UI as Browser
  participant BE as Backend
  participant GW as Gateway
  UI->>BE: CONNECT staff JWT + browser UUID
  UI->>BE: POST control-sessions
  BE-->>UI: controlSessionId / lease
  UI->>BE: SUBSCRIBE exact control topic
  BE-->>UI: RECEIPT
  GW->>BE: GET device/config
  BE-->>GW: control ID / expiry
  GW->>BE: ButtonEvent(epoch,seq,TTL,control ID)
  BE-->>UI: BUTTON_INPUT only to bound session
```

STOMP — ephemeral post-commit hint, без durable outbox или replay. Bounded publication failure увеличивает существующий realtime failure meter. Event TTL проверяется перед публикацией и на outbound boundary; network/client buffering всё равно требует проверки времени в React. Старые нажатия после reconnect не восстанавливаются. При отсутствии binding/subscription вход безопасно dropped; Gateway не должен хранить их для будущей вкладки.

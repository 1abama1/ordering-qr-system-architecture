# Hardware security boundary

Device chain `@Order(1)` соответствует только `/api/device/**`. Public allowlist: POST enroll/token. Всё остальное требует `SCOPE_hardware.v1`. Default staff chain обслуживает `/api/hardware/**` только ADMIN/KITCHEN; management methods дополнительно требуют ADMIN. Guest QR никогда не является hardware authorization.

| Credential | Issuer / audience | Полномочия |
|---|---|---|
| Staff JWT | restaurant-ordering / ordering-staff | существующие ADMIN/KITCHEN roles |
| Device JWT | restaurant-hardware / ordering-device | scope hardware.v1, только собственное device |
| Table token | QR HMAC | существующий guest order flow |

`DEVICE_JWT_SECRET` обязателен, 32..256 символов, должен отличаться от JWT_SECRET и QR_SECRET; приложение отклоняет одинаковые ключи. Используйте не менее 32 случайных байт. HS256 signing keys остаются на backend. Gateway получает индивидуальный высокоэнтропийный secret, а не signing key или staff role. Изменение signing key отзывает все device JWT; индивидуальная rotation меняет credentialVersion и secret verifier.

Pairing code — 12 random bytes hex, TTL 5 минут, stored SHA-256 verifier, atomic single-use под row lock. Device secret и lease token — по 32 random bytes hex, SHA-256 verifier в БД, constant-time comparison. Для высокоэнтропийных machine keys verifier не является password hash. Staff passwords по-прежнему BCrypt. Credential выдаётся один раз в no-store response; GET snapshots, audits, метрики и DTO toString его не раскрывают. ADMIN pairing response также no-store.

Device JWT TTL 600 секунд, issuer/audience/HS256/expiry/scope/subject/credentialVersion проверяются. DB revocation/version проверяется на каждом authenticated request; long poll повторяет проверку перед выдачей. Rotation/revoke завершают binding, сбрасывают observations, block uncertain motion. Новый token не снимает inspection. Body identity не может переопределить authenticated device; доступ к чужому command → 403.

## Transport and validation

Production `/api/device/**` и `/api/hardware/**` отклоняют insecure request с 426 TLS_REQUIRED. Базовый profile имеет `server.forward-headers-strategy=none`; prod переопределяет его на native и доверяет только private Docker range 172.16/12. Произвольный X-Forwarded-Proto от внешнего источника не делает запрос secure. При другом TLS ingress задайте точный `server.tomcat.remoteip.internal-proxies` и закройте direct backend access; proxy обязан перезаписывать forwarded headers. Неверная secure detection оставит hardware API недоступным с 426. Development HTTP предназначен для локальных тестов.

Tokens/secret в query запрещены. Device допускает только waitSeconds в next; staff hardware query допускает deviceId/orderId/limit. JSON <=32 KiB, unknown fields и duplicate keys отклоняются, enum/ranges/UUID/timestamps валидируются. Public enroll/auth ограничены до разбора DTO. Не включайте body/JWT/STOMP DEBUG logging и proxy URL query logs. Browser origin allowlist сохраняется; device chain не предоставляет browser CORS доступ.

Replay controls: pairing single-use, staff idempotency fingerprint, serial epoch + current lease verifier + monotonic DB fence, command eventId/fingerprint, button seq/TTL/edge state. Expired events не получают новую жизнь после timestamp edit. Authenticated compromised Gateway всё ещё способен лгать о физических датчиках; backend не является safety PLC. Результат ARRIVED — доверенное assertion Gateway о sensor event, не криптографическое доказательство положения.

## Limits

| Boundary | Default budget per minute |
|---|---|
| enrollment per source IP | 10 |
| token exchange per source IP | 30 |
| token exchange per device | 30 |
| pairing creation per staff | 10 |
| command creation per staff | 60 |
| heartbeat / telemetry per device | 120 each |
| command events / polling per device | 600 each |
| button events per device | 6000 |

Limiter map bounded at 10000 keys, fixed minute windows, process-local. Pairing/IP auth/command budgets configurable through `app.hardware.*-per-minute`. Public IP limits behind NAT учитывайте при deployment; forwarded identity должна идти только от доверенного proxy. HTTP body and existing Nginx limits остаются в силе. Capacity overload безопасно возвращает error/drop, не инициирует motor action.

## Browser authorization

Staff CONNECT привязывает optional canonical random browserClientInstanceId к реальному server WS session и verified staff JWT. REST binding требует ровно один совпадающий authenticated CONNECT. Concurrent acquisition имеет одного победителя; второй получает 409. Lease 30 секунд, renew только пока она жива и exact bound subscription существует. Нет implicit ADMIN takeover.

Inbound control SUBSCRIBE проверяет staff role, principal, actual session и lease. Outbound повторяет ownership/expiry/staff enabled/subscription и ephemeral event TTL. Одного знания controlSessionId недостаточно, в том числе для другой вкладки того же staff. Staff JWT expiry прекращает control input и renew без ожидания очередного inbound frame. SEND, BEGIN, COMMIT и другие клиентские mutations через STOMP остаются запрещены.

Control bindings текущей реализации локальны одному backend process. Logout клиента должен отправить DELETE и disconnect; если клиент не сделал этого, input всё равно ограничен JWT/lease/connection. Истёкшая lease не renew: создаётся новая binding.

## Physical safety

Backend принимает только typed business actions. MOVE требует COMPLETED order, authoritative table mapping, readiness, no unresolved motion и idempotency. Сетевой STOP требует Gateway capability и не заменяет локальную E-stop circuit. Timeout/connection loss/reset не означает, что motor остановился. Нельзя автоматически retry MOVE/STOP или подтвердить ARRIVED из heartbeat. Неизвестный исход блокирует intake до ручной inspection с paused intake и свежими stationary observations. Оператор обязан реально проверить механизм перед `confirmed:true`.

Audits хранят staff/device/system actor, действие, IDs и sanitized reason; credential и raw serial payload туда не попадают. Нужны защищённые backup, host access и локальные механические interlocks. Эти deployment процедуры не автоматизировались этим изменением.

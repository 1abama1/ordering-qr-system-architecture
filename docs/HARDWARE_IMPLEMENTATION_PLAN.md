# hardware.v1: план и границы

Реализовано и проверено: 94 tests, BUILD SUCCESS. Фактический отчёт — [VERIFICATION.md](VERIFICATION.md); контракты — [HARDWARE_PROTOCOL.md](HARDWARE_PROTOCOL.md). Интеграция реальных Gateway observations/React UI и physical acceptance описаны как отдельные client/hardware шаги.

1. Изолированный Device API: собственный issuer/audience/key, проверка отзыва на каждом запросе, hashing credentials, одноразовые pairing codes, TLS/rate limits.
2. Новая Flyway V3, без изменения V1/V2: устройства, mappings, pairing/credentials, команды/events, delivery attempts, control leases, bounded telemetry и audit.
3. PostgreSQL row locks и partial unique indexes: один unresolved MOVE на устройство/заказ; idempotency; SKIP LOCKED; отсутствие motor replay после lease/dispatch.
4. Отдельная доставка COMPLETED заказа, authoritative table mapping; STOP/STATUS — typed команды, никаких raw serial payloads.
5. CONNECT browserClientInstanceId → реальный серверный STOMP session; REST binding; inbound/outbound ownership+lease checks, SEND остаётся запрещён.
6. Ephemeral BTN с TTL/epoch/seq и ровно одной bound session; REST snapshots и status hints.
7. Unit, security, HTTP/STOMP и настоящие PostgreSQL integration tests, старые regression tests, документация и OpenAPI/schema.

Gateway wire: enroll/auth/config/command/event DTO сохраняют hardware.v1 совместимость. Его сокращённый heartbeat принимается, но не подтверждает готовность. Для движения нужны явно переданные serial/firmware/safe flags. MOVE_TO_TABLE на Staff API преобразуется в wire MOVE_TO. Для STOP/STATUS клиент должен объявить поддержку wire actions. Не выдаём неподдерживаемые команды старому Gateway.

Backend не способен доказать физическую безопасность по сети. UNKNOWN/STALE/NEEDS_INSPECTION блокируют движения; аппаратный E-stop остаётся независимым. Ни lease expiry, ни reported READY не являются доказательством ARRIVED.

# Hardware verification

## Воспроизведение

Обычный CI/локальный вариант: JDK 21 и Docker с Testcontainers PostgreSQL:

```powershell
.\mvnw.cmd -B clean verify
```

Тесты автоматически задают отдельные signing keys. Рабочие DB/JWT credentials не требуются. При недоступном Docker ошибка не скрывается и H2 fallback не используется.

Внешний отдельный тестовый сервер: создайте **три новые пустые** БД `ordering_integration`, `ordering_production`, `ordering_hardware`, либо используйте общий безопасный IT_DB_PREFIX. Затем:

```powershell
$env:IT_DB_SERVER='jdbc:postgresql://127.0.0.1:55439'
$env:IT_DB_USERNAME='<dedicated test user>'
$env:IT_DB_PASSWORD='<dedicated test password>'
$env:IT_DB_PREFIX='<optional prefix_>'
.\mvnw.cmd -B verify
```

Тесты пишут данные и выполняют Flyway. Повторный полный run требует новых пустых databases, потому что fixtures сохраняются. Production DB для тестов не допускается.

Windows helper для этой workspace: официальный [EDB PostgreSQL binaries archive](https://www.enterprisedb.com/download-postgresql-binaries), распакованный так, чтобы существовал `.local/tools/postgresql/pgsql/bin/initdb.exe`. Java home укажите свой:

```powershell
.\scripts\verify-hardware.ps1 -JdkHome 'C:\Program Files\Java\jdk-21.0.12.1'
# Focused run (не заменяет regression):
.\scripts\verify-hardware.ps1 -JdkHome 'C:\Program Files\Java\jdk-21.0.12.1' -IntegrationTests HardwareIT
```

Helper создаёт marked cluster `.local/hardware-test-pg`, loopback port 55439, случайный локальный test password; отказывается принимать немаркированный существующий cluster. На каждый verify создаёт три новых database с `hw_<UTC timestamp>_<random>_` prefix. Ничего не удаляет. Binaries, passwords, data и локальные логи gitignored. Это optional Windows workflow; CI по-прежнему работает с Testcontainers.

Остановка только выделенного cluster после tests:

```powershell
& .\.local\tools\postgresql\pgsql\bin\pg_ctl.exe -D .local/hardware-test-pg -m fast -w stop
```

## Покрытие

HardwareRulesTest: lifecycle/terminal monotonicity, typed control results, fail-closed readiness, token audience/scope/version, verifier comparison, production TLS для device и staff hardware, URL secret rejection, bounded rate budget, expiry на outbound boundary, соответствие всех DTO fields/enums published JSON Schema.

HardwareIT использует настоящий HTTP server, PostgreSQL, Flyway и native authenticated STOMP:

| Проверка | Evidence |
|---|---|
| enrollment / pairing single-use / expired | HTTP + verifier DB assertion, concurrent exchange: 200/409 |
| role/token boundaries / body spoof / revoke / rotation | HTTP 401/403 + старый JWT и secret |
| completed order / server mapping / unknown target field | HTTP + leased station |
| nonexistent order/table / inactive table | 404/409 + rollback mapping |
| offline / serial absent / wrong firmware / unknown position | readiness and create rejection |
| simultaneous idempotent creates | 6 workers, один command ID |
| simultaneous device polls | один lease, persisted attempt=1 |
| stale fence / foreign device / epoch change | ACK rejection / inspection |
| physical progression / delivery / pickup | order остаётся COMPLETED, delivery отдельно |
| event dedup / sensor fault / late ARRIVED | no false success |
| expired dispatch / late ACK / no motor replay | persistent state + empty next |
| safe recovery | explicit ADMIN inspection, historical uncertainty retained |
| bounded read-only STATUS retry | максимум 3 leases, старые verifier отклонены |
| typed STOP | SUCCEEDED control, active motion NEEDS_INSPECTION |
| real control CONNECT / foreign owner | nonexistent WS rejected, foreign REST forbidden |
| simultaneous bindings | два workers, 201 и 409 |
| exact bound delivery / duplicate / stale / old sequence | UP/YES только owner, no replay |
| closed browser / expired lease / foreign topic | input отсутствует, renewal/subscription denied |
| JWT expiry при живом WS / client SEND | input и renew stopped / SEND denied |
| 24 одновременно живых staff WS sessions | status broadcast доставлен всем 24; без утверждения latency SLA |
| backend restart | Spring application context закрыт/создан заново, persisted DISPATCHED не выдан повторно |
| OpenAPI | versioned DTO schemas / machine auth / device paths, snapshot в target/hardware-openapi.json |

Существующие BackendIT и ProductionIT выполняются вместе: guest QR resolve/order/idempotency, цены/stop-list, staff JWT/RBAC/disabled user, kitchen/menu STOMP, outbound token expiry, Flyway constraints, KDS bounded queries, production validation и скрытые docs. Проверка списка миграций дополнена V3, прежние assertions поведения сохранены.

Reports: `target/surefire-reports`, `target/failsafe-reports`. `target/ordering-1.0.0-SNAPSHOT.jar` — executable Spring Boot JAR. Contract field drift проверяется unit test; dev OpenAPI snapshot создаётся integration test. JSON schema дополнительно требует domain checks, она не заменяет транзакции и auth.

## Фактический результат и пределы

Результаты последнего полного запуска фиксируются в [VERIFICATION.md](VERIFICATION.md). В этой среде Docker daemon недоступен, поэтому использован отдельный native PostgreSQL 17.12 из официального EDB archive. Никакая production database не менялась. Проверка restart выполняет реальный повторный старт Spring application context над той же DB, не аварийный power-loss PostgreSQL/Windows.

Физический Arduino/COM, motor/sensors/E-stop, настоящий React UI и обновлённый Gateway heartbeat не проверялись. Wire compatibility проверена по локальному Gateway contract; это не hardware-in-the-loop validation. Проведён функциональный fanout test с 24 живыми WS connections. Нагрузочный benchmark, количественная latency measurement, сетевой chaos/power-loss test и security penetration test не проводились. Bounded resources настроены и concurrency cases проверены, SLA из этого не выводится.

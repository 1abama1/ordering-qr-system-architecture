# DASTOR · локальная интеграция Windows

## Дефекты и исправления

| Где | Наблюдение | Исправление и регрессия |
|---|---|---|
| Windows, CH340 | COM6 был обнаружен, но Windows отклоняла открытие порта. Работали Serial Monitor и ранее установленный Gateway. После освобождения порта он открылся | Отдельный безопасный `diagnose-arduino.ps1` и сообщение Gateway с именем порта и системной ошибкой. Перед прямой диагностикой используйте только одного владельца COM |
| Firmware на Uno | До прошивки COM6 открывался, но при 115200 бод не поступал подходящий HELLO_ACK. Версия прежнего скетча неизвестна | С разрешения оператора записана USB-only 1.0.2. На той же плате после записи наблюдались HELLO_ACK, PONG, FAULT и STATE |
| `gateway.ino`, `runtime.rs`, `backend.rs` | Отключённый привод объявлял CONVEYOR. Gateway требовал эту возможность даже для пульта | USB-only объявляет BUTTONS. Gateway принимает handshake и сообщает пульт online при заблокированном движении. Rust регрессия проверяет сериализацию `supportedActions=[]` и `safe=false`. Backend проверяет привязанную STOMP-сессию при E_STOP, React проверяет доступность кнопок без CONVEYOR |
| `gateway.ino` | Нативный тест воспроизвёл потерю HELLO при передаче стартового E_STOP через занятый TX-буфер | Firmware сохраняет nonce до первой возможности ответить. Нативный тест проверяет ранний HELLO, все шесть пар событий, E-stop и отказ в пуске при USB-only |
| Tauri dev, Windows Credential Manager | Обычный профиль разработки использовал тот же идентификатор/хранилище, что и ранее установленный агент | Конфигурация `tauri.local.conf.json` создаёт собственный профиль с loopback origin и отдельным ключом credentials. UI, IPC, enrollment и heartbeat проверены на живом экземпляре |
| `test-hardware-local.ps1` | Исходный запуск требовал отдельно скачанные PostgreSQL Windows binaries и занимал порт обычного Frontend | Существующий сценарий получил вариант `-UseDevDocker` и отдельный Vite на 5174. Проверено в трёх Playwright-сценариях с отдельной БД |

## Проверено на живой системе

| Компонент | Доказательство |
|---|---|
| Backend 8080 | `/actuator/health` вернул `UP` |
| PostgreSQL 17 | Четыре успешные миграции Flyway V1–V4 в БД разработки |
| Frontend 5173 | HTTP 200, рабочий Vite proxy для `/api` и WebSocket upgrade на `/ws` |
| Tauri Gateway Local | Нативное окно с рабочим IPC, реальное enrollment, сохранение в Windows Credential Manager и подтверждённый heartbeat |
| Arduino | CH340 VID `1A86`, PID `7523`, COM6. HELLO_ACK с firmware 1.0.2 и `BUTTONS`, PONG, `STATE E_STOP`, `safe=false` |
| Backend Device API | `ONLINE`, `serialConnected=true`, `arduinoDetected=true`, `buttonControllerOnline=true`, `paused=true`, `safeToAcceptCommands=false`. После аппаратных прогонов счётчики Backend показали 16 принятых и 9 отброшенных событий. Причины отдельных отбрасываний в итоговом наблюдении не определены |
| Реальная цепочка кнопок | Chrome подтвердил STOMP-привязку. Через Arduino → Gateway → Backend → Chrome в двух прогонах получены PRESS и RELEASE всех шести кнопок. В первом сеансе подтверждены DOWN и LEFT, во втором UP `41–42`, RIGHT `43–44`, YES `45–46` и NO `47–48`. React показал «Последняя кнопка NO · отпущена» |
| Питание и ENA | Силовой БП отключён по данным оператора. USB-only сборка исключает активацию ENA в коде. Напряжение на макете не измерялось |

## Автоматические проверки

- Backend `mvnw.cmd -o clean verify` и итоговый `mvnw.cmd -o verify` с Testcontainers PostgreSQL. Итог 35 unit и 66 integration, 0 падений и 0 пропусков. Промежуточный прогон один раз получил таймаут в существующем тесте `expiredStaffJwtStopsBoundInputAndLeaseRenewal`, полный повтор прошёл.
- Frontend `npm.cmd ci`, `typecheck`, `lint`, `test:run`, `build`. Vitest 58 проверок. Playwright UI с подменой устройства 17 проверок. Отдельный прогон `test-hardware-local.ps1 -UseDevDocker` прошёл 3 проверки со Spring Boot и PostgreSQL, включая REST/STOMP с тестовым Gateway и бизнес-сценарии заказов.
- Gateway `cargo fmt`, `cargo clippy --workspace --all-targets --locked --offline -- -D warnings`, `cargo test --workspace --locked --offline`, `npm.cmd test`, `npm.cmd run build`. Rust 30 проверок, включая Tauri IPC. Vitest 5 проверок. `npm.cmd run desktop:build` создал EXE и NSIS-установщик x64. Приложение не переустанавливалось.
- Firmware `arduino-cli compile` с AVR 1.8.6 и ArduinoJson 6.21.5. USB-only использует 15 230 Б flash и 1 287 Б SRAM. Сборка с приводом использует 16 226 Б flash и 1 306 Б SRAM. Обе нативные конфигурации скетча прошли проверки MSVC.

## Ветки и ограничения

Во всех репозиториях изменения оставлены в локальной ветке `fix/local-system-integration`. Базовые коммиты `337f277` Backend, `87e7609` Frontend и `48118b1` Gateway. Локальная база разработки и учётные данные изолированы от установленного Gateway. В этой сессии использован установленный Node 26.13.0. Frontend объявляет Node 22.x.

- Backend — `compose.local.yml`, `HardwareIT.java`.
- Frontend — `playwright.config.ts`, `playwright.hardware.config.ts`, `scripts/test-hardware-local.ps1`, `scripts/observe-physical-controller.mjs`, `DeviceStatus.tsx`, `presentation.ts`, `tests/unit/hardware.test.ts`.
- Gateway — `backend.rs`, `domain.rs`, `runtime.rs`, `serial.rs`, `tests/contracts.rs`, `src-tauri/src/lib.rs` и две конфигурации Tauri. Firmware — `gateway.ino` и `firmware/tests/timed.cpp`. Документация Gateway — `README.md`, `docs/SERIAL_PROTOCOL.md`, `firmware/arduino/README.md`.
- Общая рабочая папка — запуск, остановка, `health-check`, Serial диагностика, сборка и тесты в `scripts/integration/` репозитория Backend.

Порядок запуска, точные команды для COM6 и проверка перед первым движением приведены в [QUICK_START.md](QUICK_START.md). Физическая проверка привода, фактических станций, Vercel/ngrok и публикация релиза остаются отдельными этапами.

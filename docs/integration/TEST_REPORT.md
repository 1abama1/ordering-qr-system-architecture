# DASTOR · локальная интеграция Windows

## Сквозная проверка физического пульта на странице заказов

В исходном состоянии установленный Gateway использовал Backend через ngrok, а локальная кухня работала с `127.0.0.1:8080`. В Gateway отсутствовала привязка к кухонной вкладке. При физических нажатиях UP и DOWN Gateway записал USB PRESS и RELEASE, но все новые события попали в его счётчик недоставленных. Локальный Backend остался на 16 принятых и 9 отброшенных событиях. Это подтверждает потерю между Gateway и локальным Backend до HTTP-запроса кнопки. Часы Windows и PostgreSQL при прямом сравнении различались примерно на 28 мс.

Установленный Gateway штатно закрыт. Локальный профиль использует прежнюю регистрацию, COM6 и существующую USB-only прошивку 1.0.2 с возможностью BUTTONS. После подключения из панели на `/kitchen` Playwright зафиксировал обмен STOMP CONNECT, CONNECTED, SUBSCRIBE и RECEIPT, затем 12 сообщений BUTTON_INPUT с последовательностью 1–12. Завершение проверки дало UNSUBSCRIBE.

| Кнопка | PRESS / RELEASE | Наблюдение на кухне |
|---|---|---|
| DOWN | 1 / 2 | Выбран заказ №2 |
| UP | 3 / 4 | Снова выбран заказ №1 |
| RIGHT | 5 / 6 | Активна пустая колонка «Готовятся» |
| LEFT | 7 / 8 | Активна колонка «Новые заказы», выбран заказ №1 |
| YES | 9 / 10 | Открыто окно действий заказа №1 |
| NO | 11 / 12 | Окно действий закрыто |

Gateway зарегистрировал 12 USB-событий и 0 недоставленных. Локальный Backend принял все 12 новых событий, итоговые счётчики 28 принятых и 9 ранее отброшенных. Браузер получил 12 событий, передал обработчику 6 PRESS и не отбросил ни одного события. Ни браузер, ни Backend не записали команд конвейера. Gateway оставался на паузе с состоянием E_STOP. Тестовые заказы №1 и №2 остались в статусе PENDING.

После перезапуска Backend с миграцией V5 повторные физические DOWN и UP дали события seq 13–20. Браузер получил восемь событий, четыре PRESS передал обработчику и снова переключил выделение между заказами №1 и №2. Итог Backend — 36 принятых, 9 отброшенных, 0 команд конвейера и 0 активных привязок после отключения наблюдателя. Показания часов браузера и Windows совпали в пределах измеренного интервала от −4 до +10 мс.

Панель пульта теперь находится в общем `StaffLayout`. Обработчик сравнивает время публикации события со временем создания привязки на Backend. Подтверждение STOMP разрешает приём независимо от параллельного обновления состояния устройств. TTL, последовательность, Serial epoch, привязка к вкладке, защита текстовых полей и проверка точного контекста диалога остаются обязательными. Для новых отбрасываний API устройства возвращает код причины после миграции V5. Исторические причины в базе не записывались.

Автоматические проверки этого этапа

- Frontend. Прошли typecheck, lint, production build, 59 unit и integration проверок Vitest, 20 сценариев Playwright с подменой Gateway и 3 сценария Playwright с реальными REST, STOMP и PostgreSQL в отдельной базе. Проверка с просроченным событием подтвердила HTTP 204, увеличение счётчика отбрасываний и код `expired` без доставки в STOMP. Frontend проверен на установленном Node 26.13.0.
- Backend. Maven verify завершился успешно. Прошли 35 unit и 66 integration проверок с Testcontainers.

Физическая проверка охватывала навигацию по заказам, открытие и отмену диалога. Подтверждение изменения заказа, переключение Gateway, повторы при удержании и reconnect покрыты автоматическими сценариями. Движение конвейера в аппаратном прогоне не проверялось.

Изменённые файлы этого этапа

- Frontend. `HardwareProvider.tsx`, `context.ts`, `input.ts`, `ControllerPanel.tsx`, `navigation.ts`, `schemas.ts`, `hardware.css`, `ConfirmAction.tsx`, `dialog.tsx`, `StaffLayout.tsx`, `KitchenPage.tsx`, `ConveyorPage.tsx`, `StopListPage.tsx`, `hardware.spec.ts`, `hardware.real.spec.ts`, `hardware.test.ts` и `observe-physical-controller.mjs`.
- Backend. `HardwareInputService.java`, `HardwareDtos.java`, `DeviceService.java`, `HardwareDevice.java`, `HardwareRepository.java`, `hardware.v1.schema.json`, `V5__button_drop_reason.sql`, `BackendIT.java`, `HardwareIT.java` и `HardwareRulesTest.java`.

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

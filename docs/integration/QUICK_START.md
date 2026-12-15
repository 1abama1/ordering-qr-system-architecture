# DASTOR на Windows

Локальный профиль запускает Spring Boot из JAR, PostgreSQL из существующего Docker Compose и Vite на loopback. Для Gateway используются отдельные SQLite и Windows Credential Manager. Базу разработки и сгенерированные параметры входа хранит `.local` в общей рабочей папке.

```powershell
Set-Location -LiteralPath 'C:\123321\!qr'
$env:JAVA_HOME = 'C:\Program Files\Java\jdk-21.0.12.1'
Set-Location ordering-qr-system-architecture
.\mvnw.cmd package
Set-Location ..\ordering-qr-system-front
npm.cmd ci
Set-Location ..\ordering-qr-system-gateway
npm.cmd ci
Set-Location ..
.\ordering-qr-system-architecture\scripts\integration\start-dev.ps1 -StartGateway
.\ordering-qr-system-architecture\scripts\integration\health-check.ps1
```

Откройте [вход сотрудника](http://127.0.0.1:5173/staff/login). Имя и пароль локального администратора находятся в `.local/dastor-dev.env`. На странице `/admin/hardware` создайте один код для окна **DASTOR Gateway · Local**. В Gateway откройте **Подключения** и зарегистрируйте устройство с этим кодом. В **Устройствах** выберите USB-SERIAL CH340 (COM6) и нажмите **Подключить**. Оставьте приём команд на паузе. В [Конвейере](http://127.0.0.1:5173/kitchen/conveyor) выберите этот Gateway и нажмите **Подключить пульт**.

На плате должна быть USB-only прошивка. Тогда веб-интерфейс покажет доступные кнопки и заблокированный привод. После загрузки программы нажмите и отпустите UP, DOWN, LEFT, RIGHT, YES, NO. Gateway показывает принятые события, а веб-интерфейс показывает последнюю обработанную кнопку. Для отдельного контролируемого прогона освободите привязку в обычной вкладке и в `ordering-qr-system-front` выполните `node scripts/observe-physical-controller.mjs`. Нажимайте после сообщения `Bound`.

Если Gateway не был запущен общим скриптом, откройте его командой `npm.cmd run desktop:dev -- --config src-tauri/tauri.local.conf.json` из `ordering-qr-system-gateway`. Завершайте этот экземпляр через **Завершить агент**. Из корня можно остановить локальный Backend, Frontend и PostgreSQL командой `.\ordering-qr-system-architecture\scripts\integration\stop-dev.ps1`. Docker volume сохраняется.

## Сборка и диагностика COM6

Локальный CLI настроен на Arduino AVR 1.8.6 и ArduinoJson 6.21.5. Перед загрузкой на COM6 завершите Serial-сессию в Gateway и закройте Serial Monitor. Силовой блок оставьте отключённым.

```powershell
Set-Location -LiteralPath 'C:\123321\!qr\ordering-qr-system-gateway'
$cli = '.\artifacts\tools\arduino-cli\arduino-cli.exe'
& $cli --config-file artifacts/arduino-cli.yaml compile --fqbn arduino:avr:uno --warnings default --build-property 'compiler.cpp.extra_flags=-DDASTOR_REAL_HARDWARE=0' --output-dir artifacts/firmware/usb-only firmware/arduino/gateway
# Выполнять загрузку после разрешения оператора и проверки устройства на COM6.
& $cli --config-file artifacts/arduino-cli.yaml upload --fqbn arduino:avr:uno --port COM6 --input-dir artifacts/firmware/usb-only firmware/arduino/gateway
& ..\ordering-qr-system-architecture\scripts\integration\diagnose-arduino.ps1 -Port COM6 -ListenSeconds 90
```

Ожидаются `HELLO_ACK` c `fw=1.0.2 cap=BUTTONS`, `PONG`, `STATE` с `safe=false` и по одному PRESS/RELEASE на кнопку. `E_STOP` означает, что вход обратной связи D12 открыт. По USB программно нельзя подтвердить напряжение силового блока или напряжение на ENA. Для диагностики провода кнопок подключаются между назначенным входом и GND, поскольку `INPUT_PULLUP` определяет нажатие как LOW. Подробнее в [схеме и таблице пинов](https://github.com/1abama1/ordering-qr-system-gateway/blob/fix/local-system-integration/firmware/arduino/README.md).

## Программный прогон с PostgreSQL

```powershell
Set-Location -LiteralPath 'C:\123321\!qr\ordering-qr-system-front'
.\scripts\test-hardware-local.ps1 -UseDevDocker
```

Тесты поднимают отдельные Backend и Vite на портах 18088 и 5174, создают отдельную БД и используют тестовый Gateway через реальный REST и STOMP. База разработки на 8080 остаётся доступной. Удалённые окружения в этом прогоне не используются.

## Перед первой подачей питания на привод

- Получите явное разрешение оператора. С выключенным БП проверьте D6/ENA, D4/IN1, D5/IN2, общую землю, снятие ENA jumper, внешний pull-down ENA и логику питания конкретного модуля. Проверьте, что NC D12 показывает состояние независимой аппаратной цепи отключения. [Плата Arduino Uno](https://store.arduino.cc/products/arduino-uno-rev3/) · [Datasheet ST L298](https://www.st.com/resource/en/datasheet/l298.pdf).
- Проверьте крепление привода, шкивов и ленты, свободный ход, ограждение и направление. Сверьте рабочее напряжение мотора и измерьте пусковой и рабочий ток при контролируемом испытании с подходящей защитой. Подтвердите запас драйвера и блока питания по току и температуре.
- Проверьте аппаратную остановку и затем проведите короткие прогоны, начиная с пустой ленты. Перед пуском вручную подтверждайте HOME. После калибровки фиксируйте PWM и результаты повторных прогонов каждой станции с рабочим грузом. Фактическое прибытие подтверждайте визуально перед отметкой в интерфейсе.

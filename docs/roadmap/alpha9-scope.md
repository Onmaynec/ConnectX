# Alpha.9 — Lifecycle & Resource Management

| Задача | Изменение | Gate |
| --- | --- | --- |
| #97 | Terminal TUN errors, bounded wait и quarantine | Go read/write/session/timeout tests |
| #102 | Один владелец, worker lifecycle, start ID | JVM ownership, Android conflict/stop/restart/Looper |
| #104 | 50-cycle soak, cumulative FD budget, агрегаты | Emulator; physical/battery pending |
| #110 | Общий lifecycle слой | Модульные и runtime gates; ViewModel/transport pending |
| #111 | Универсальный локальный verifier и документация | test discovery и release guard; wrapper/license pending |

## Правила выпуска

- Exact main CI и guarded publisher; не ослаблять старые runtime gates.
- Не расширять маршрутизацию вне TEST-NET.
- #93 требует отдельного системного revoke, #104 — physical arm64 и полноценного performance/battery отчёта, #110 — transport/diagnostics/ViewModel, #111 — согласованной лицензии и Wrapper.
- #113 — ревизия уникального содержимого веток и правила main; не удалять ветки по одному лишь совпадению имени или squash merge.

## Native teardown

Первый terminal error отменяет оба TUN worker, supervisor инициирует единственный task очистки. `IsRunning` сообщает здоровье, `HasSession` — владение. `Stop` ждёт не более 8 секунд одного task; превышение deadline не освобождает ownership. Закрытие дескриптора выполняется после выхода workers, чтобы исключить повторное использование FD. Следующая остановка ждёт прежний task либо повторяет только drain после завершённой ошибки. Это bounded wait вызывающей стороны, не обещание принудительно прервать произвольный заблокированный системный вызов.

## Android

Main Looper только принимает команды, показывает foreground notification и уничтожает Android Service. Единственный worker сериализует создание/остановку и completion. Внешняя DNS-резолюция остаётся в probe worker; generation fencing не разрешает создание ресурсов после отмены. Ошибка очистки блокирует новые сессии до перезапуска процесса. Scope остается лабораторным.

# Alpha.8 — Reliability & Safety

## Scope

| Issue | Изменение | Проверка |
| --- | --- | --- |
| #93 | Cancellation fencing и stale callbacks | Android lifecycle gates |
| #94 | Сериализация native Start/Stop и quarantine | Go unit tests |
| #95 | Process-local UI identity | JVM identity tests и Activity recreation |
| #96 | Не перезаписывать выходной каталог | Python collector regression |
| #98 | Python test discovery и executable scripts | CI/publisher, git modes |
| #99 | Строгий manifest/evidence и provenance | Negative Python tests, checksum gates |
| #100 | TLS Alert / mixed records не дают позитивный класс | Kotlin assessor/report tests |

## Release gate

- Exact commit, successful main Android CI, guarded publisher.
- Не ослаблять уже существующие DNS/TCP/UDP/JNI/evidence gates, route bounds или FD budget.
- Не закрывать physical device / restricted network evidence без соответствующих результатов.
- Не обещать production readiness; остаются открытые #97, #101–#113, #11, #22, #79, #92 и IPv6 tracking.

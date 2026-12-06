# AsyncFabric: аудит асинхронных путей

Дата: 6 декабря 2026 года. Цель: Minecraft 26.3, JDK 25.

Аудит начался в независимых рабочих checkout `AsyncFabricLoader` и
`AsyncFabricApi` на ветке `asyncfabric`. Проверенные изменения перенесены
в соответствующие каталоги монорепозитория `Nekaiversy/AsyncFabric` на ветке
`master` вместе с исправлениями его сборки. Исходные локальные изменения сохранены.
Публикация исходников в GitHub и публикация нового релиза — отдельные операции;
новый релиз в рамках этого продолжения не создаётся.

## Что действительно выполняется асинхронно

| Путь | Где выполняется работа | Где остаётся ожидание |
| --- | --- | --- |
| Loader: перечисление кандидатов и сканирование JAR | Discovery workers | До разрешения зависимостей; перечисление и сканирование делят один timeout |
| Loader: классификация библиотек | Worker pool | До формирования classpath |
| Loader: современные entrypoint constructors и вызовы | Worker pool, constructor и вызов в одной задаче | До следующей стадии запуска; ошибки собираются в порядке регистрации |
| Обычный `Event` без явного opt-in | Поток, вызвавший событие | Синхронный контракт сохранён |
| Обычный `Event` с `@EventDispatch(AUTO)` | `void` callbacks на workers; возвращающие значение inline | Барьер между фазами и перед возвратом invoker |
| `AsyncEvent` | Возвращает future; способ вызова callbacks задаёт combiner | Вызывающий код сам выбирает continuation или ожидание |
| Built-in async lifecycle/tick events | Workers через `AsyncDispatch` | Startup/shutdown barriers через `AsyncAwait`; tick events используют gates |
| Экспериментальные entity/chunk/block-entity ticks | Region jobs | До продолжения игрового тика; после отмены ожидается реальный выход workers |

`AsyncEventFactory` не переносит произвольное тело пользовательского combiner на
worker автоматически. Пример и контракт исправлены: планирование делает combiner.
Deprecated loader `OldEntry` по-прежнему может создаваться на вызывающем потоке
для проверки optional-типа. Слово «async» в имени проекта не отменяет эти контракты.

## Исправленные дефекты

### Loader

- Один монотонный deadline охватывает candidate finders и последующее сканирование.
- Timeout и interruption останавливают ожидание и запрашивают `shutdownNow()`;
  interrupt-флаг вызывающего потока восстанавливается.
- Контракт finder фиксирует синхронные вызовы consumer и стабильный порядок merge.
- Тесты проверяют зависший finder, прерывание, worker construction entrypoint,
  агрегацию ошибок constructor и завершение успешных соседних задач.
- `finally` закрывает discovery pool также при ошибках game provider, metadata
  validation и слияния кандидатов до scan barrier. Регрессия проверяет исходное
  исключение и фактическое завершение захваченного worker pool.

### Events и lifecycle

- У каждого emission собственный барьер фаз. Одновременные emissions не делят
  очередь ожидания.
- Исключение custom invoker не оставляет уже запущенных слушателей без join;
  ошибки invoker и workers сохраняются вместе.
- Неаудированные обычные события по умолчанию выполняются на emitting thread.
  Автоматический перенос существующих callbacks с mutable Minecraft objects
  больше не подразумевается.
- `AsyncAwait` обрабатывает cancellation, timeout и interruption в owner/non-owner
  путях. На owner loop ожидание обслуживает его очередь, позволяя game-thread
  continuation завершиться.
- Ошибка постановки задачи в scheduler возвращается через failed future и не
  оставляет tick gate навсегда занятым.
- Timeout и interruption прекращают допуск ещё не начавшихся ordered lifecycle
  listeners, включая уже поставленные в очередь scheduler. Уже начавшаяся работа
  сохраняет своё completion future и может завершиться позже.
- `SERVER_STOPPED` и `CLIENT_STOPPING` ожидают завершения финальных listeners
  через bounded `AsyncAwait`, обслуживая задачи game loop. Это даёт daemon workers
  возможность закончить cleanup до выхода соответствующего игрового потока.
- Client START/END ticks получили независимые gates, как и server ticks: медленный
  listener не накапливает очередь новых тиков. Отмена внешнего observer future
  больше не отменяет внутреннее освобождение gate и не допускает overlap.
- Shared server hooks перенесены из dedicated-only Mixin section в common:
  они применяются также к встроенному серверу клиента.
- Concurrency-тест с тремя listeners явно задаёт три workers и восстанавливает
  настройку после проверки. Он больше не зависит от числа доступных CPU.

### Упаковка API

- В aggregate JAR находились 45 вложенных модулей, но их `jars` list существовал
  только в build-time `fabric.mod.json`. Loader читает `asyncfabric.mod.json` и
  при пустом списке не обнаруживает вложенные модули, включая async API.
- После завершения Loom nesting workers список переносится в runtime manifest.
  Это применяется к aggregate JAR и testmod JAR; остальные runtime metadata
  сохраняются. Legacy shim обновляется при каждом выполнении `ProcessResources`.
- `check` проверяет оба архива даже при `jar UP-TO-DATE`: списки manifest должны
  совпадать, содержать уникальные entries и точно соответствовать вложенным JAR.

### Экспериментальный мировой тик

- По умолчанию сохранён обычный Minecraft loop. Включение параллельного режима:
  `-Dasyncfabric.world.parallel=true`.
- `SKIPPED` означает отсутствие начатой работы; только этот результат допускает
  полный последовательный fallback. `PARTIAL` не воспроизводится повторно.
- Timeout запрашивает cooperative cancellation и interrupt, затем ждёт фактического
  выхода всех запущенных тел задач. Продолжение game-thread mutation одновременно
  с оставшимися workers больше не считается корректным fallback.
- Частичный отказ executor, включая `Error`, тоже дожидается начатых задач.
  Доставка interrupt синхронизирована с worker lifecycle, поэтому запоздавший
  interrupt не попадает в следующую задачу того же pool thread.
- Block-entity batch сохраняет vanilla freeze/eligibility/removal loop и флаг
  `tickingBlockEntities`. Unsafe ticker остаётся барьером в исходном порядке.
  Scope очищается и при исключении.
- Namespace `minecraft:` больше не считается доказательством thread safety.
  Все типы требуют явного `BlockEntitySafety.registerSafe`; известные unsafe
  types и `registerUnsafe` имеют приоритет.
- Координаты вне grid не подменяются граничным регионом.
- Очередь block writes атомарно закрывается для снимка; surviving writes после
  collapse упорядочены по последнему submission. Отсутствующая write scope
  вызывает ошибку вместо прямой записи с worker.
- Fork общего random source сериализован. GETFIELD `random` в vanilla
  `ServerLevel.tickChunk`/`tickThunder` перенаправлен на worker-local source при
  активном region context. `Level.getBlockRandomPos` на worker не меняет общий
  `randValue` LCG и использует worker-local bits с исходными vanilla masks.
- Leash holder группируется через реальный Minecraft 26.3 интерфейс `Leashable`.

Основные owning files:

- [ModDiscoverer](AsyncFabricLoader/src/main/java/net/asyncfabric/loader/impl/discovery/ModDiscoverer.java)
- [EventDispatchEngine](AsyncFabricApi/asyncfabric-api-base/src/main/java/net/asyncfabric/impl/base/event/EventDispatchEngine.java)
- [AsyncAwait](AsyncFabricApi/asyncfabric-async-api-v1/src/main/java/net/asyncfabric/impl/async/AsyncAwait.java)
- [AsyncDispatch](AsyncFabricApi/asyncfabric-async-api-v1/src/main/java/net/asyncfabric/impl/async/AsyncDispatch.java)
- [ParallelTaskBatch](AsyncFabricApi/asyncfabric-async-api-v1/src/main/java/net/asyncfabric/impl/async/world/ParallelTaskBatch.java)
- [OrderedTickBatch](AsyncFabricApi/asyncfabric-async-api-v1/src/main/java/net/asyncfabric/impl/async/world/OrderedTickBatch.java)
- [LevelMixin](AsyncFabricApi/asyncfabric-async-api-v1/src/main/java/net/asyncfabric/mixin/async/world/LevelMixin.java)
- [ServerWorldMixinTest](AsyncFabricApi/asyncfabric-async-api-v1/src/test/java/net/asyncfabric/test/async/world/ServerWorldMixinTest.java)

## Границы реализации

Полностью асинхронный Minecraft этим изменением не реализован.

1. **World ownership неполный.** Grouping известных vehicle/passenger/leash связей
   не охватывает произвольные entity interaction, AI queries, inventory access,
   global event queues, neighbour updates и сторонние callbacks. Опциональный
   parallel world mode нельзя считать безопасным для произвольного modpack.
   Entity workers пока не устанавливают `RegionContext`, поэтому существующие
   перехваты `Level.setBlock` и `Level.getRandom` не защищают их обращения.
   Нужна отдельная модель владения entity-группами, занимающими несколько регионов.
2. **Перехват `setBlock` не равен полной модели транзакций.** Deferred success
   отличается от синхронного return value, а collapse удаляет промежуточные
   side effects. Следующая архитектурная стадия требует immutable snapshots,
   ownership проверок для всех операций и упорядоченного применения команд.
3. **Noninterruptible ticker нельзя безопасно бросить работающим.** После
   cancellation ожидание выхода может быть неограниченным. Бounded recovery
   требует cooperatively cancellable callbacks либо изоляции вычислений от
   live mutable state; текущий timeout не обещает принудительную остановку Java.
4. **Thread affinity остаётся контрактом мода.** Parallel entrypoints и opt-in
   listeners могут обращаться к стороннему shared state. Для mutations из
   async callbacks нужен возврат через `GameThread`; для startup registries
   нужен отдельный аудит вызываемых APIs, а не простое добавление workers.
5. **Барьеры необходимы.** Resolution, remapping, game launch и обычные
   value-returning events требуют готового результата. Для настоящего
   nonblocking API потребуются новые future/snapshot contracts и миграция callers.
6. **Lifecycle timeout прекращает ожидание, а не тело listener.** Ещё не допущенные
   ordered listeners пропускаются, но уже начатый callback или handoff может
   продолжиться после перехода к следующей стадии. Полная остановка требует
   отдельного cancellation/quiescence contract. Shutdown notifications используют
   bounded completion barrier, который также может истечь.
7. **Относительный порядок sync/async lifecycle hooks не закреплён.** Их mixins
   используют соответствующие vanilla anchors; собственный async barrier не
   гарантирует, что другой mixin уже вызвал синхронное событие. Удалено ложное
   обещание `shift=AFTER` из Javadoc.

Для обычного `Event` режим `MAIN_THREAD` означает emitting thread; он не переводит
вызов на игровой поток автоматически. Явный `AUTO` ждёт свои фазы без game-loop
pumping, поэтому AUTO callback не должен блокироваться на обратном handoff в
тот же emitting loop. Для такой цепочки нужен future-based lifecycle/`AsyncEvent`.

## Воспроизводимая проверка

```powershell
powershell -NoProfile -ExecutionPolicy Bypass -File _tools\verify.ps1 -Project Loader
powershell -NoProfile -ExecutionPolicy Bypass -File _tools\verify.ps1 -Project Api
```

Windows-обёртка ограничивает число workers двумя, heap Loader — 1536 MiB,
API — 3 GiB. Windows Job Object завершает всё дерево процессов сборки при
нормальном выходе, ошибке, таймауте и завершении процесса обёртки.
Существующая пользовательская настройка `gradle.properties` не изменена.

`check` async-модуля включает отдельный `serverTest`: server-side JVM с реально
применёнными Minecraft mixins и включённым experimental mode, без запуска игры.
Обычные JUnit tests проверяют default-off режим и чистые concurrency primitives.

Логи сборок и XML результатов находятся в `build/` соответствующих репозиториев.
Javadoc исключён по AGENTS.md из-за внешних documentation links.
Запуск игрового клиента и тестирование настоящего игрового мира не выполнялись.

## Итог локальных проверок 6 декабря 2026 года

Проверки выполнялись в исходных рабочих checkout до и после переноса изменений
в монорепозиторий. Отдельную сборку монорепозитория из чистого checkout запускает
GitHub Actions; результаты локальных checkout не подменяют её результат.

- Loader: полная сборка и `publishToMavenLocal` прошли, 58 задач; 54 теста прошли.
- API: полная сборка и `:build-logic:check` прошли, 1224 задачи.
- После последней регрессии отмены отдельно прошли build async-модуля,
  пересборка aggregate JAR, проверка обоих вложенных manifest и build-logic:
  578 задач. Итог XML API: 334 случая, 325 прошли, 9 пропущены, ошибок нет.
- Все 45 модулей объявлены в обоих manifest основного JAR; набор файлов и
  содержимое каждого entry вложенных модулей совпадают с текущими module JAR.
  Контейнеры могут отличаться сжатием: Loom распаковывает вложенные JAR.
- После выхода обёрток Java/javaw-процессов в системе не обнаружено.

Логи исходных checkout:
`AsyncFabricLoader/build/verification-20261206-125200.log`,
`AsyncFabricApi/build/verification-20261206-125446.log`,
`AsyncFabricApi/build/verification-20261206-130816.log`.
Машиночитаемый итог: `AsyncFabricApi/build/verification-summary-20261206.json`.

SHA-256 локального `asyncfabric-api-0.166.2+local.jar`:
`b8209ffbe30b8cfdc9338cab3d5d246d39deff5849ed0aed02dcc30c799cfbf6`.

## Перенос в Nekaiversy

6 декабря 2026 года GitHub подтвердил перенос `safedecimal/AsyncFabric` в
`Nekaiversy/AsyncFabric` с сохранением repository ID `1457624468`.
Существующий релиз `v0.20.1-async` (ID `445990186`) и его четыре файла сохранены.
Описание и профиль организации обновлены для Abjection и AsyncFabric;
служебный репозиторий `.github` хранит профиль организации.

Выполнявшийся CI run `47625576423` отменён GitHub с причиной
`repository transferred`; это не ошибка компиляции или тестов. Проверка
монорепозитория повторно выполнена уже в новой организации.

## Итог проверки опубликованного монорепозитория

[GitHub Actions run 47627068118](https://github.com/Nekaiversy/AsyncFabric/actions/runs/47627068118)
успешно завершён на commit `3756536b159b702bdee01726ad18cad4e318ae39`.
Прошли сборка и локальная Maven-публикация Loader, проверка согласования его
версии с API, полная сборка API, `:build-logic:check`, серверные mixin-тесты и
загрузка обоих CI-артефактов. Локальные количества тестов выше не являются
количествами тестов удалённого прогона: его XML не выгружены отдельным
артефактом, а workflow публикует сводку в job summary.

Артефакты скачаны из этого run в `build/ci-47627068118/` и проверены без запуска
Java. У API совпали списки вложенных JAR в runtime и build-time manifest и
фактическое содержимое архива: 45 уникальных модулей, включая
`asyncfabric-async-api-v1`. У каждого вложенного JAR прочитан runtime manifest,
проверена уникальность module ID и целостность ZIP. У Loader сохранён alias
`fabricloader`; оба installer JSON содержат libraries и mainClass.
Итог с размерами и SHA-256 всех четырёх файлов сохранён в
`build/ci-47627068118/VERIFIED.json`.

SHA-256 артефактов именно этого CI-прогона:

- `asyncfabric-api-0.166.2+master.jar`:
  `1cd099831e16ef102557f15b2b02b243b5b595d2c6c87492fb8ec944d0382985`.
- `asyncfabric-loader-0.20.1+async.jar`:
  `43a3f9303fd3d0d2f4514e080ed411046184357a573120737fec535a6c259055`.

Повторное чтение GitHub подтвердило описание и профиль Nekaiversy со ссылками
на Abjection и AsyncFabric, сохранение repository ID и существующего релиза
с четырьмя файлами. Новый релиз не создавался. Игровой клиент и живой мир
не запускались; ограничения асинхронности из раздела выше сохраняются.

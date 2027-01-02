# nginx-qa-java-runtime

[Человеческие агенты и арбитраж](docs/HumanAgents.md) · [OpenAPI](schemas/human-agent-v1.openapi.json) · [ТЗ](docs/HumanAgentRuntime-RU.md)

Java-порт Managed Runtime V3 из [nginx-qa на e23e090](https://github.com/chartjs333/nginx-qa/tree/e23e090e38b9db7762732b3fec9bca88794a23e2). Координирует работу по Git, выдаёт задания по телефону, принимает точные результаты и ждёт решения двух рецензентов. Игра подключается отдельным клиентом.

**Статус переноса**. Основной сценарий реализован и проверяется в [GitHub Actions](https://github.com/chartjs333/nginx-qa-java-runtime/actions/workflows/qualification.yml). Перед переносом существующей установки прочтите [границы совместимости](docs/MIGRATION.md). Хранилища разных реализаций несовместимы напрямую. Не подключайте этот сервер к рабочей базе старого Runtime.

## Быстрый старт

Требуются JDK 21 или 25 и Git с поддержкой `merge-tree --write-tree`. Сборка использует компилятор JDK. Для локального профиля достаточно JDK и Git. В каждом успешном запуске задания Linux JDK 25 доступен архив `managed-java-v3` с тремя JAR.

```bash
git clone https://github.com/chartjs333/nginx-qa-java-runtime.git
cd nginx-qa-java-runtime
java Build.java test
```

Команда собирает и проверяет сервер. Тесты создают временные репозитории и запускают настоящий HTTP-сервер. Команда `java Build.java` только собирает JAR.

| Модуль | Назначение |
|---|---|
| `build/runtime.jar` | Сервер, команды установки, импорта, резервного копирования и восстановления |
| `build/agent-client.jar` | Доверенный клиент смены ролей `qa.agent.SequentialClient` |
| `build/game-client.jar` | Клиент игрового сервера `qa.game.TwinClient` с публикацией задач и проверкой доказательства |
| `protocol`, `git-support` | Общие классы JSON и Git. Для совместного использования клиентов можно собрать все исходники в один classpath |
| `native` | Исходные C++17 supervisor, pool и registry index |
| `schemas` | Контракты из исходного проекта. Поддерживаемые варианты описаны в [API](docs/API.md) |

В сервере используется `HttpServer` с виртуальным потоком на каждый запрос. Ограничены одновременные запросы, загрузки и процессы Git. Изменение состояния одного проекта сериализуется транзакцией PostgreSQL или локальной блокировкой. Два проекта запускайте отдельными экземплярами. Для запуска Runtime не требуются Python, Spring и Maven Central. Игра Temporal Twin собирается отдельно на Java и C++. Сравнительные измерения производительности со Spring не проводились.

## Игра и проверка с LLM

[Temporal Twin](https://github.com/chartjs333/nginx-qa-temporal-game) живёт в отдельном репозитории. Игровой сервер управляет своей историей, общается с Ollama и использует `game-client.jar` для работы с Runtime по HTTP. См. [запуск и границы доступа](docs/GAME.md), [совместимость клиента](https://github.com/chartjs333/nginx-qa-java-runtime/actions/workflows/game.yml) и [проверки с реальной моделью](https://github.com/chartjs333/nginx-qa-temporal-game/actions/workflows/ollama.yml).

## Пример локальной установки

Выполните из корня клона в Bash. Сценарий создаёт новый приватный каталог и изолированный Git-репозиторий из примера. В Windows используйте Git Bash с установленным JDK и каталог профиля с закрытыми ACL.

```bash
umask 077
DEMO=$(mktemp -d)
cp -R examples/task "$DEMO/task"
git -C "$DEMO/task" init -b main
git -C "$DEMO/task" config core.autocrlf false
git -C "$DEMO/task" add .
git -C "$DEMO/task" -c user.name=Demo -c user.email=demo@localhost commit -m 'Demo sprint'
git clone --bare "$DEMO/task" "$DEMO/tasks.git"
QA="$DEMO/private"
java -jar build/runtime.jar setup "$QA" 9002 demo https://example.invalid/team/demo.git "$DEMO/tasks.git" 2864,2860,2891,2892
echo "$QA"
java -jar build/runtime.jar serve "$QA/config.json" "$QA/data"
```

Сервер слушает только `127.0.0.1:9080`. Остановить его можно через Ctrl+C. Для постоянной установки используйте долговечный каталог вне Git вместо временного. При повторном запуске нужна только команда `serve`. Адрес на example.invalid задаёт логическую идентичность, исходники читаются из локального зеркала.

Во втором терминале задайте `QA` равным пути, который напечатала команда `echo`. Токен оператора передаётся через stdin, в командной строке процесса его нет.

```bash
curl -fsS http://127.0.0.1:9080/healthz
printf 'Authorization: Bearer %s\n' "$(cat "$QA/credentials/operator.token")" |
  curl -fsS -H @- -H 'Content-Type: application/json' \
  -d '{"repository_id":"demo","ref":"refs/heads/main","manifest_path":"orchestration/sprint.json","idempotency_key":"demo-1"}' \
  http://127.0.0.1:9080/api/v1/projects/9002/sprints/start-from-git
```

Сервер также предоставляет [панель оператора](http://127.0.0.1:9080/). Ключ находится в закрытом файле `$QA/credentials/operator.token`. После старта спринт ждёт исполнителя 2864. Оператор не подписывает решение за рецензентов. В [описании API](docs/API.md) приведены запросы для получения задания, формирования результата и проверки. [Сквозной тест](tests/ContractTest.java) показывает рабочую последовательность, включая отказ и доработку.

## Эксплуатация

- [HTTP, роли и игра](docs/API.md)
- [PostgreSQL, Docker, C++ и восстановление](docs/OPERATIONS.md)
- [Что уже перенесено и где ещё нужен исходный Runtime](docs/MIGRATION.md)

Для внешних подключений используйте доверенный TLS-прокси с ограничением доступа и выключенным протоколированием заголовков и тел. Храните credentials, Git-артефакты и резервные копии вне публичного репозитория. Не передавайте модели ключ оператора, ключ запуска или содержимое чужой карточки.

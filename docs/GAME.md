# Temporal Twin и Runtime V3

[Репозиторий игры](https://github.com/chartjs333/nginx-qa-temporal-game) содержит веб-интерфейс, историю игры, вычисления C++, Java-сервер, вызовы Ollama и тест полного курса. Для игры нужна отдельная установка Runtime. В клиентском JAR остаются классы `qa.game.TwinClient` и `qa.game.GameBridge`. В серверном JAR нет игровых расчётов.

## Сборка из соседних каталогов на Linux

Выполните в каталоге Runtime. Нужны JDK 21 или 25, Git, g++ с C++17 и локальная Ollama.

```bash
java Build.java
export RUNTIME_HOME="$PWD"
cd ..
git clone https://github.com/chartjs333/nginx-qa-temporal-game.git
cd nginx-qa-temporal-game
java Build.java test
ollama pull llama3.2:3b
umask 077
java -jar build/temporal.jar init "$HOME/temporal-local"
java -jar build/temporal.jar serve "$HOME/temporal-local"
```

Откройте [игру](http://127.0.0.1:9081/game). Введите имя `synthetic-person` и ключ из `$HOME/temporal-local/player.token`. Для перезапуска нужна только команда `serve`. Порядок проверки и сохранения приведён в [руководстве игры](https://github.com/chartjs333/nginx-qa-temporal-game#readme).

## Контракт

Сервер игры поднимает отдельный процесс Runtime и проверяет случайный идентификатор запуска до передачи полномочий. Локальный мост получает команды через закрытые каналы и выполняет [HTTP-вызовы](API.md). Игрок не получает ключи Runtime или рецензентов.

Клиент публикует маркированное задание в частном Git. После получения и ACK исполнитель передаёт проверенный результат. Для применения нужны два разных рецензента, подтверждение Git и совпадение пересчитанного отчёта с доказательством Runtime. При отказе исполнителя мост отправляет STOP и закрывает именно своё задание через BLOCK_EXTERNAL. Положительное решение за модель не подставляется.

[Проверка совместимости](https://github.com/chartjs333/nginx-qa-java-runtime/actions/workflows/game.yml) использует тестовый ответчик и реальный Java Runtime. [Реальный курс Ollama](https://github.com/chartjs333/nginx-qa-temporal-game/actions/workflows/ollama.yml) запускается в репозитории игры. Проверить его скачанный архив можно из корня Runtime.

```bash
java -cp build/runtime.jar tests/VerifyCourse.java /private/model-receipts.zip
```

## Предыдущие установки

Старая интеграция с Python доступна в [версии df9a2f6](https://github.com/chartjs333/nginx-qa-java-runtime/blob/df9a2f69172832062467dc7e2ce61caa76a5bb5b/docs/GAME.md). Новая игра использует собственный каталог. Оставьте старое состояние и ключи отдельно. Старые игровые сохранения SQLite и PostgreSQL переносит [импортёр на Java](https://github.com/chartjs333/nginx-qa-temporal-game#импорт-сохранений). Импорт и сверку выполняйте в репозитории игры. Команда `resume` продолжает выбранный этап с локальной Ollama и новыми проверками Runtime V3.

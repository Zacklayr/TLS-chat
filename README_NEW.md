# TLS Chat

Закрытый корпоративный мессенджер для сотрудников компании. Проект включает сервер, web/PWA-клиент, web-панель администратора, корпоративный раздел, Android-клиенты и desktop-клиент на Java Swing.

Этот файл является актуальной документацией проекта. Старый `README.md` намеренно не изменён.

## Возможности

### Сервер

- Java 25, Maven, SQLite для локальной разработки и PostgreSQL для production.
- Регистрация сотрудников с последующим одобрением регистратора или администратора.
- Роли, permissions, автоматическое назначение доступных чатов и блокировка пользователей.
- Групповые, прямые, helpdesk и специальные чаты.
- REST API для сообщений, истории, профиля, присутствия, уведомлений, файлов и звонков.
- WebSocket для realtime-сообщений, typing, presence, delivered/read-событий и уведомлений.
- Одноразовые realtime-ticket вместо постоянного bearer-токена в URL.
- Сигналинг аудио- и видеозвонков через WebRTC; браузерный клиент использует камеру и микрофон при наличии разрешений.
- Планирование звонков, история звонков и уведомления участников.
- Корпоративный API `/api/corporate` и страница `/corporate`: подразделения, участники, предложения, проекты и helpdesk-тикеты.
- Защищённая админ-панель `/admin`: пользователи, заявки, права, чаты, участники чатов, уведомления и GitHub-коммиты.
- GitHub-интеграция для просмотра коммитов, файлов/patch и публикации комментариев.
- Локальное или S3-совместимое хранение вложений.
- Зашифрованные резервные копии SQLite/uploads/photos или PostgreSQL dump.

### Клиенты

- Web/PWA: адаптивный интерфейс для телефона, планшета и компьютера, Service Worker, offline shell, вложения, звонки и профиль.
- Android: отдельные flavors `chat` и `admin`; чат, заявки на регистрацию, администрирование, сообщения, файлы, уведомления, звонки и WebView WebRTC.
- Desktop: Java Swing-клиент с чатами, сообщениями, файлами, профилем, уведомлениями, scheduled calls и WebSocket/REST fallback.
- Desktop media capture остаётся браузерным handoff: самостоятельный Swing-клиент не захватывает камеру и микрофон нативно.

## Требования

- JDK 25.
- Maven 3.9+.
- Для Android: Android Studio/SDK Platform 35, Build Tools 35.0.0 и Gradle wrapper.
- Для production: PostgreSQL, HTTPS/TLS-терминатор и объектное хранилище для файлов.

## Локальный запуск сервера

Сначала собрать проект:

```powershell
mvn verify
```

Запуск обычного локального HTTP-сервера:

```powershell
java -cp "target/classes;target/dependency/*" kz.zacklayr.tlschat.ChatServer
```

В Windows также можно использовать [start-server.ps1](./start-server.ps1) после сборки. По умолчанию сервер слушает `PORT=8080`, а SQLite-база создаётся как `tls-chat.db`.

Проверка:

```text
http://127.0.0.1:8080/
http://127.0.0.1:8080/health
http://127.0.0.1:8080/admin
```

## Конфигурация

Скопируйте [.env.example](./.env.example) и задайте значения вне Git. Основные переменные:

| Переменная | Назначение |
|---|---|
| `PORT` | Внешний HTTP-порт процесса |
| `DATABASE_URL` | PostgreSQL URL; если не задан, используется SQLite |
| `FILE_STORAGE_MODE` | `local` или `s3` |
| `FILE_STORAGE_DIR` | Каталог локальных вложений |
| `S3_BUCKET`, `S3_REGION`, `S3_PREFIX` | S3-хранилище |
| `ADMIN_USERNAME`, `ADMIN_PASSWORD` | Доступ к админ-панели |
| `REGISTRAR_USERNAME`, `REGISTRAR_PASSWORD` | Доступ регистратора |
| `TURN_URL`, `TURN_USERNAME`, `TURN_CREDENTIAL` | TURN для WebRTC через NAT |
| `GITHUB_REPOSITORY`, `GITHUB_TOKEN` | GitHub-интеграция администратора |
| `BACKUP_ENCRYPTION_KEY` | Base64-ключ для зашифрованных backup-файлов |
| `CORS_ORIGIN` | Единственный разрешённый внешний origin; обычно не задаётся |

Не храните пароли, токены, `DATABASE_URL` и backup key в репозитории или логах.

## Heroku

В репозитории используется [Procfile](./Procfile):

```text
web: java -cp target/classes:target/dependency/* kz.zacklayr.tlschat.HerokuGateway
```

`HerokuGateway` принимает единый внешний `$PORT` и направляет обычный HTTP во внутренний HTTP-порт, а WebSocket Upgrade — во внутренний WebSocket-порт. Это необходимо, потому что Heroku предоставляет приложению один внешний порт.

Для production необходимо:

1. Подключить Heroku Postgres и задать `DATABASE_URL`.
2. Задать `ADMIN_USERNAME`/`ADMIN_PASSWORD` и регистрационные credentials.
3. Использовать `FILE_STORAGE_MODE=s3`, поскольку файловая система dyno не является постоянной.
4. Настроить TURN для надёжных звонков между разными сетями.
5. После deploy выполнить [infra/smoke-test.ps1](./infra/smoke-test.ps1) и проверить авторизованный WSS `101 Switching Protocols`.

## Docker Compose

Compose запускает PostgreSQL, backend и Nginx; Cloudflare Tunnel включается профилем `tunnel`:

```powershell
docker compose up -d postgres backend proxy
docker compose --profile tunnel up -d
```

Публичный HTTPS должен предоставляться Cloudflare Tunnel или отдельным TLS reverse proxy. Plain HTTP proxy привязан к loopback.

## Android

Локальная сборка из каталога [clients/android](./clients/android/):

```powershell
.\gradlew.bat :app:assembleChatDebug :app:assembleAdminDebug
```

Или из корня проекта:

```powershell
.\clients\android\build-apk.ps1
```

APK появятся в `clients/android/app/build/outputs/apk/`. Для установки на подключённое устройство:

```powershell
adb install -r clients/android/app/build/outputs/apk/chat/debug/app-chat-debug.apk
adb install -r clients/android/app/build/outputs/apk/admin/debug/app-admin-debug.apk
```

Если Gradle или SDK не найдены, установите Android Studio, Android SDK Platform 35, Build Tools 35.0.0 и Command-line Tools.

## Безопасность

Подробное описание находится в [SECURITY.md](./SECURITY.md). В частности, проект использует PBKDF2 для паролей, PreparedStatement для пользовательских SQL-параметров, HttpOnly-сессии для web/admin, CSP, HSTS, security headers, ограничения размеров запросов и одноразовые WebSocket-ticket.

SQL-инъекции: пользовательские параметры передаются через `PreparedStatement`; новые запросы нельзя писать конкатенацией строк.

## Проверка

Основной набор Java-тестов:

```powershell
mvn test
```

Последняя локальная проверка проекта: 58 тестов, 0 ошибок, 0 падений. Дополнительно синтаксически проверены JavaScript web/admin. Android, Docker, PostgreSQL, TURN, реальный двухклиентный WebRTC и production backup restore требуют проверки во внешней среде.

## Структура

```text
src/main/java/                  Java-сервер и desktop/registrar clients
src/main/resources/web/         web, admin и corporate интерфейсы
clients/android/                Android chat/admin flavors
infra/                           smoke test, backup/restore, nginx
photos/                          локальные фотографии Marsel
uploads/                         локальное dev-хранилище вложений
IMPLEMENTATION_PLAN.md           журнал реализации и матрица завершённости
SECURITY.md                      меры защиты и остаточные риски
```

## Известные ограничения

- Нативный Swing-захват камеры и микрофона не реализован; desktop использует HTTPS WebRTC handoff.
- Реальные аудио-/видеозвонки нужно проверять двумя авторизованными клиентами и TURN-сервисом.
- В `corporate.html` ещё требуется перевести legacy-токен из `localStorage` на HttpOnly-cookie.
- CSP содержит `'unsafe-inline'`, пока web-страницы используют inline JavaScript/CSS.
- Полноценный распределённый rate limit, 2FA, WAF и централизованный audit log пока не входят в локальную реализацию.


# Cloudflare Realtime TURN Worker для Echo

> **Не используется.** По умолчанию Echo работает через [свой TURN-сервер](../turn/README.md). Не разворачивайте Worker как есть: он выдаёт креды на срок до 24 часов без ограничений.

Небольшой Cloudflare Worker выдаёт Android-клиенту короткоживущие креды Cloudflare Realtime TURN (`1 ТБ/мес` бесплатно), не зашивая API-токен в APK.

## Деплой за 4 шага

1. В панели Cloudflare откройте **Realtime → TURN** и создайте новый TURN-ключ. Сохраните `TURN_KEY_ID` и `TURN_KEY_API_TOKEN`.
2. Установите и авторизуйте Wrangler:
   ```sh
   npm install -g wrangler
   wrangler login
   ```
3. Задайте секреты и задеплойте Worker из этого каталога:
   ```sh
   cd android-native/services/turn-worker
   wrangler secret put TURN_KEY_ID
   wrangler secret put TURN_KEY_API_TOKEN
   wrangler deploy
   ```
   Wrangler выведет URL вида `https://echo-turn.<ваш-поддомен>.workers.dev` (или привяжите свой домен).
4. Передайте URL при сборке Android (через `-PechoTurnEndpoint=...`, переменную `ECHO_TURN_ENDPOINT` или строку `echoTurnEndpoint=...` в `android-native/gradle.properties`):
   ```sh
   ./android-native/gradlew -p android-native :app:assembleRelease \
     -PechoTurnEndpoint=https://echo-turn.<ваш-поддомен>.workers.dev/v1/turn
   ```

## Приватность и отказоустойчивость

- Клиент обращается к Worker только **после** явного согласия пользователя на звонок (`CallController.accept`).
- Полученные креды кэшируются в памяти на время TTL (по умолчанию 1 час с запасом 60 с).
- Если Worker недоступен, клиент использует встроенный список серверов STUN. Без URL приложение собирается с адресом [своего сервера](../turn/README.md), а не без TURN.
- Рекомендуется включить Rate Limiting в Cloudflare Dashboard для пути `/v1/turn` (например, 20 запросов/мин с IP).

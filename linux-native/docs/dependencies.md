# Компоненты и совместимость

Список пакетов для Omarchy и команды приведены в [README](../README.md#установка). Код приложения находится в `linux-native/src`. В `shared-native/third_party` включены исходники библиотек для статической сборки. Отдельный процесс для протокола не нужен.

## Системные библиотеки

| Компонент | Для чего нужен |
| --- | --- |
| Qt 6 Core, Gui, Quick, Quick Controls и SVG | Модели данных, окно, интерфейс и значки |
| Qt Network и WebSockets | Запросы HTTPS, WebSocket для ретрансляторов и SOCKS5 для режима «Только через Tor» |
| Qt D-Bus и Wayland | Уведомления, портал рабочего стола и окно в Hyprland |
| Qt Multimedia и бэкенд FFmpeg | Камера, микрофон, аудио и видео |
| OpenSSL 3.5+ | Криптографические операции, включая ML-KEM и ML-DSA, и TLS в Arti |
| SQLite, liblzma и Zstandard | Кэш и распаковка документов сети Tor |
| libdatachannel | WebRTC для звонков и тестовый WebSocket-сервер |
| Opus и libvpx | Кодирование и декодирование аудио Opus и видео VP8 |
| ZXing-C++ 3+ | Создание и чтение QR-кодов |
| libsecp256k1 0.6+ с модулями extrakeys и schnorrsig | Подписи событий Nostr. При отсутствии системной библиотеки CMake собирает включённую копию |

Для сборки нужны компилятор C++20, CMake 3.22+, pkg-config и rustup. Версию Rust для всех клиентов задаёт [rust-toolchain.toml](../../rust-toolchain.toml). В Arch Linux установите пакет `rustup` вместо `rust`. Перед первой сборкой выполните в каталоге репозитория `rustup toolchain install --no-self-update`. Для локальных тестов используются Qt Test, `openssl`, `dbus-run-session` и Deno, в котором запускается [веб-клиент этого репозитория](../../shared-native/README.md#веб-клиент-в-тестах). Запускать Tor для тестов не требуется. Проверка звонков с браузером в `tests/webrtc.mjs` включается отдельно, ей нужны Node.js и Chromium. Ничего из этого не встраивается в приложение и не устанавливается вместе с ним.

## Встроенный Tor

[Модуль Echo на Rust](../../shared-native/tor) использует [arti-client](https://docs.rs/arti-client/latest/arti_client/) проекта Tor (MIT или Apache-2.0) и Tokio. CMake вызывает Cargo с `--locked` для сборки статической библиотеки. При первом запуске сборки Cargo загружает недостающие пакеты из crates.io, сверяя их с [Cargo.lock](../../shared-native/tor/Cargo.lock). При установке Echo копирует [лицензии Arti и зависимостей](../../shared-native/licenses/arti.txt) в каталог лицензий приложения. Для запуска готовой программы Rust, внешний процесс Tor и профиль Tor Browser не нужны.

[EmbeddedTor](../src/infrastructure/embeddedtor.cpp) управляет временем жизни клиента из потока сеанса. Qt передаёт запросы через SOCKS5 на `127.0.0.1`. Echo выбирает свободный порт и создаёт случайный пароль в памяти на время работы приложения. Порт открывается после успешной подготовки Arti. Адаптер принимает только запросы CONNECT с именем хоста и портом 443. Исходящие потоки открывает `TorClient::connect`. При остановке клиента закрываются слушающий сокет, потоки передачи данных и среда выполнения Tokio.

На Android локального прокси нет, и модуль SOCKS5 туда не входит. [Мост JNI](../../android-native/native/tor.cpp) открывает [поток Arti](../../shared-native/tor/streams/src/lib.rs) по имени хоста, а [ArtiSockets](../../android-native/app/src/main/java/org/echolinux/android/ArtiSockets.kt) передаёт его OkHttp как обычный `Socket`. TLS, WebSocket и HTTP остаются за OkHttp. Слушающих сокетов для этого не нужно. Для двух ретрансляторов `.onion` в сборке Android включён компонент `onion-service-client` с пакетом [tor-hsclient](https://docs.rs/tor-hsclient/latest/tor_hsclient/) (MIT или Apache-2.0). В сборку для Linux он не входит, а её прокси такие имена отклоняет.

## Зафиксированные исходники

| Компонент | Ревизия или версия | Использование |
| --- | --- | --- |
| [Echo](https://github.com/leag1234/elixirecho/tree/e965356e5c2f656282eb22d55aa68d94eb7971db) | `e965356e` | Форматы пакетов и поведения исходного веб-клиента, логотип, палитры, фон и значки. [GPL v3](../LICENSE) |
| [Cisco MLS++](https://github.com/cisco/mlspp/tree/fc724c3100ce3b5d8565dbd6d93648a440991a8c) | `fc724c31` | Ядро MLS, HPKE, сериализация и байтовые строки. [Лицензия](../../shared-native/licenses/mlspp.txt) |
| [secp256k1](https://github.com/bitcoin-core/secp256k1/tree/1a53f4961f337b4d166c25fce72ef0dc88806618) | `0.7.1` | Резервная копия исходников для подписей. [Лицензия](../../shared-native/licenses/secp256k1.txt) |
| [JSON for Modern C++](https://github.com/nlohmann/json/releases/tag/v3.12.0) | `3.12.0` | Заголовочный файл для MLS++. [Лицензия](../../shared-native/licenses/nlohmann.txt) |
| [Omacut](https://github.com/omacom/omacut/tree/d222d31079f3dc28052739dc248fc044237b6880) | `d222d310` | Адаптация диалога выбора файлов через портал XDG. [Лицензия](../licenses/omacut.txt) |
| [Omarchy](https://github.com/basecamp/omarchy) | Локальный шаблон приложения | Интеграция с темами, языком и инструментами Omarchy. [Лицензия](../licenses/omarchy.txt) |
| [gemoji](https://github.com/github/gemoji/tree/v4.1.0) | 4.1.0 | Короткие имена эмодзи и ключевые слова. [Лицензия](../../shared-native/licenses/gemoji.txt) |
| [Unicode Emoji](https://www.unicode.org/Public/17.0.0/emoji/emoji-test.txt) и [Unicode CLDR](https://github.com/unicode-org/cldr/tree/release-48/common) | 17.0 и 48 | Последовательности эмодзи, английские названия и русские аннотации. [Лицензия](../../shared-native/licenses/unicode.txt) |

[Справочник эмодзи](../../shared-native/assets/raw/emoji.tsv) содержит 1 914 строк. В первой колонке записан символ или последовательность Unicode, во второй — уникальные имена, в третьей — слова для поиска. Варианты с оттенками кожи отдельно не индексируются. Порядок строк задаёт приоритет при совпадении нескольких имён. Справочник встроен в приложение и не требует загрузки при сборке или вводе текста.

Шрифт Figtree в формате TTF получен из латинского WOFF2 исходного проекта. Лицензии [Figtree](../licenses/OFL.txt) и [Lucide](../licenses/LICENSE-lucide.txt) устанавливаются вместе с другими уведомлениями об авторских правах в `share/licenses/echolinux`.

## Совместимость с Echo

В [адаптации MLS++](../../shared-native/third_party/mlspp) добавлены используемые Echo комбинации X-Wing с AES-256-GCM и ML-DSA-65 (`0xf017`) и с AES-128-GCM и Ed25519 (`0xf013`). Обе используют SHA-256. Для X-Wing согласовано получение ключевой пары из исходного материала. Подписи ML-DSA-65 выполняет OpenSSL через EVP. Чтение числа переменной длины из пустых данных даёт ошибку, а не обращается к памяти за их границей. Клиент обрабатывает закрытые ключи ML-DSA в форме начального значения и развёрнутого ключа при связывании с веб-клиентом.

[Код сохранения состояния](../../shared-native/core/snapshot.cpp) использует внутреннее представление MLS++ и привязан к указанной ревизии. Число пропущенных ключей ограничено. При обычной смене эпохи EchoLinux оставляет до четырёх предыдущих состояний для чтения запоздалых сообщений. Активный режим исчезающих сообщений в EchoLinux отключает сохранение таких состояний при смене эпохи.

В Android сохраняется до четырёх предыдущих состояний для чтения. В [MLS++](../../shared-native/third_party/mlspp/src/messages.cpp) общий разбор служебных данных отправителя вынесен в закрытый метод `open_sender_data`. [Общий код](../../shared-native/core/mls.cpp) по номеру сообщения находит пропуск, а Android упорядочивает очередь до расходования ключей. Полную проверку по-прежнему выполняет `State::unwrap`. Формат сообщения и пределы хранения пропущенных ключей не менялись.

При обновлении MLS++ проверяйте восстановление существующих профилей, запоздалые пакеты и обе комбинации алгоритмов в тестах [общего кода](../../shared-native/README.md#тесты), `account_tests` и `interop_tests`. Тесты проверяют обмен с исходным клиентом через локальный транспорт. Они не подтверждают доступность публичных ретрансляторов и не заменяют аудит безопасности.

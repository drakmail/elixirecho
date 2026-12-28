# Статические зависимости Echo

## Общее ядро и OpenSSL

MLS и подписи Nostr находятся в [shared-native](../../shared-native/README.md) вместе с исходниками MLS++, libsecp256k1 и nlohmann/json. Для macOS их собирает `Scripts/core.sh`. Скрипт загружает исходники OpenSSL, проверяет их SHA-256 и создаёт `Core/libechocore.a` для arm64 и x86_64. Версия OpenSSL одна для Android и macOS, она записана в [openssl-source](../../shared-native/bin/openssl-source). Для сборки нужны Xcode и CMake 3.22 или новее. Первая сборка занимает около полутора минут.

В `libechocore.a` видны только функции `echo_*` из `Core/EchoCore.h`. Остальные имена скрыты, чтобы OpenSSL не смешался с криптографией внутри TorKit. Библиотеки из Homebrew не используются.

Уведомления об авторских правах находятся в [лицензиях приложения](../Resources/Licenses). При обновлении OpenSSL, MLS++, libsecp256k1 или nlohmann/json обновите их и там. После обновления проверьте обе архитектуры через `Scripts/build.sh` и совместимость через `Scripts/test.sh`.

## TorKit

В `TorKit.xcframework` находится статическая библиотека macOS для arm64 и x86_64. Файла `libtorkit.a` нет в Git из-за размера, его создаёт `Scripts/torkit.sh`. Обычная сборка использует эту библиотеку и сгенерированный `Echo/TorKit.swift`. Держите их в одной ревизии. Исходники обёртки и генератор UniFFI находятся в [shared-native/tor](../../shared-native/tor) в папках `swift` и `bindgen`. Там же общее ядро Tor и версии пакетов для всех клиентов.

Для сборки и обновления библиотеки нужны Xcode, Python 3 и rustup. Версию Rust для всех клиентов задаёт [rust-toolchain.toml](../../rust-toolchain.toml). При первой сборке Cargo загружает зависимости. Запустите из каталога `mac-native`.

```sh
rustup toolchain install --no-self-update
./Scripts/torkit.sh
(cd ../shared-native/tor && cargo test --locked)
./Scripts/test.sh
./Scripts/build.sh
```

`Scripts/torkit.sh` использует `shared-native/tor/Cargo.lock`, собирает обе архитектуры, генерирует Swift и C, упаковывает XCFramework и обновляет уведомления в `Resources/Licenses/TorKit.txt`. При заполненном кеше работает с `CARGO_NET_OFFLINE=true`. Обновляйте Arti, TLS, корни доверия и остальные зависимости вместе с выпуском клиента. Тесты Rust используют потоки в памяти. Для отдельной проверки с публичными серверами см. [описание теста Tor](../README.md#проверка).

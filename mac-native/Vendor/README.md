# Статические зависимости Echo

## Криптографические исходники

Содержимое этого каталога компилируется статически. Краткие файлы в `Echo/Crypto` позволяют Xcode компилировать файлы C с одинаковыми именами из разных каталогов раздельно. Публичные функции для Swift объявлены в `Echo/Crypto/Bridge.h`. Случайные байты предоставляет системный `arc4random_buf`.

| Каталог | Исходный проект и ревизия | Содержимое |
| --- | --- | --- |
| `kem` | [PQClean 0586a82](https://github.com/PQClean/PQClean/tree/0586a824fc0d49df0b6b6e9179d8d15d06d0974f/crypto_kem/ml-kem-768/clean) | Переносимая реализация ML-KEM-768 |
| `dsa` | [PQClean 0586a82](https://github.com/PQClean/PQClean/tree/0586a824fc0d49df0b6b6e9179d8d15d06d0974f/crypto_sign/ml-dsa-65/clean) | Переносимая реализация ML-DSA-65 |
| `common` | [PQClean 0586a82](https://github.com/PQClean/PQClean/tree/0586a824fc0d49df0b6b6e9179d8d15d06d0974f/common) | SHA3-256, SHAKE256 и заголовки |
| `secp` | [bitcoin-core/secp256k1 v0.7.1](https://github.com/bitcoin-core/secp256k1/tree/1a53f4961f337b4d166c25fce72ef0dc88806618) | Ядро, таблицы и необходимые заголовки для модулей extrakeys и schnorrsig. Используется для подписей Nostr по BIP340 |

Уведомления об авторских правах сохранены в исходниках и в [лицензиях приложения](../Resources/Licenses). При обновлении сверяйте размеры буферов и интерфейсы C в `Crypto.swift`, `Bridge.h` и `Bridge.c`. Проверяйте обе архитектуры и совместимость с веб-клиентом через `Scripts/build.sh` и `Scripts/test.sh`.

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

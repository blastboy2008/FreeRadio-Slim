# Публикация обновлений через GitHub Releases

FreeRadio-Slim проверяет манифест последнего GitHub Release:

`https://github.com/blastboy2008/FreeRadio-Slim/releases/latest/download/update.json`

В каждом релизе workflow автоматически прикладывает два файла:

- `FreeRadio-Slim.apk` — подписанный APK;
- `update.json` — версия, ссылка на APK и SHA-256 для проверки целостности.

## 1. Создать постоянный ключ подписи

На компьютере с установленным JDK выполните в PowerShell:

```powershell
keytool -genkeypair -v -keystore freeradio-release.jks -alias freeradio -keyalg RSA -keysize 2048 -validity 10000
```

Задайте пароль хранилища и ключа. Сохраните файл `freeradio-release.jks` и пароли в надёжном месте с резервной копией. Потеря этого ключа означает, что уже установленные релизные версии нельзя будет обновить поверх старой.

## 2. Добавить секреты в GitHub

Откройте репозиторий → **Settings → Secrets and variables → Actions → New repository secret** и создайте четыре секрета:

- `ANDROID_KEYSTORE_BASE64` — содержимое keystore в Base64. В PowerShell скопируйте его командой:

  ```powershell
  [Convert]::ToBase64String([IO.File]::ReadAllBytes(".\freeradio-release.jks")) | Set-Clipboard
  ```

- `ANDROID_KEYSTORE_PASSWORD` — пароль keystore;
- `ANDROID_KEY_ALIAS` — alias, здесь `freeradio`;
- `ANDROID_KEY_PASSWORD` — пароль ключа.

Не загружайте keystore и пароли в GitHub как обычные файлы и не помещайте их в исходный код.

## 3. Опубликовать новую версию

Перед выпуском увеличьте оба значения в `app/build.gradle.kts`:

- `versionCode` — целое число, всегда больше предыдущего;
- `versionName` — версия в формате, например, `1.0.1`.

Создайте и отправьте тег, совпадающий с `versionName`, с префиксом `v`. Для версии 1.0.1 это тег `v1.0.1`. Например, в терминале:

```bash
git tag v1.0.1
git push origin v1.0.1
```

GitHub Actions соберёт release APK, проверит подпись, рассчитает SHA-256 и создаст GitHub Release с APK и манифестом. Тег должен совпадать с `versionName`, иначе публикация завершится ошибкой.

## 4. Как обновляется приложение

В разделе **Настройки → Обновление приложения** нажмите «Проверить обновления». Приложение сравнит `versionCode`, скачает APK и проверит его SHA-256. Затем Android откроет системный установщик. Android требует подтверждения установки пользователем; полностью бесшумно устанавливать APK обычное приложение не может.

## Важный переход с прежней debug-сборки

Тестовые APK собирались GitHub Actions с debug-подписью, которая не является постоянным ключом релизов. Android не разрешит установить release APK поверх приложения с другой подписью. Для первого перехода на релизную подпись потребуется удалить старую debug-версию и установить новый релиз. Удаление приложения стирает его локальные настройки, избранное и добавленные радиостанции. После перехода на release-подпись последующие релизные обновления будут устанавливаться поверх приложения без удаления данных.

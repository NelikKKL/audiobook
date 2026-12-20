# AudioBook

Оффлайн-читалка FB2/EPUB с озвучкой через системный TTS (Android, Kotlin, Jetpack Compose).

## Сборка через GitHub Actions
1. Создайте пустой репозиторий на GitHub и запушьте туда этот проект (ветка `main`).
2. Вкладка **Actions** → workflow **Build APK** запустится сам (или вручную: *Run workflow*).
3. После завершения скачайте `audiobook-debug-apk` из раздела **Artifacts**, распакуйте и установите `app-debug.apk`.

## Оффлайн-голос
Приложение использует голоса, установленные в системе. Для русского:
Настройки → Язык и ввод → Синтез речи → Speech Services by Google → Установить голосовые данные → Русский.

## Структура
- `data/` — модели, хранилище, парсеры FB2 / EPUB
- `player/PlaybackService.kt` — foreground-сервис с TTS, MediaSession и уведомлением
- `MainActivity.kt` — библиотека и экран плеера (Compose)

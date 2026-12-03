# Правила работы с проектом AiResistor

- Рабочая директория проекта: `G:\GPT\ScanRes\ScanRes_V0.0.1`
- Репозиторий: `https://github.com/Azamat-kz/ai-resistor-scanner` (ветка `main`)
- Тестовое устройство: Motorola Moto G54 (`kz.azamat.airesistor`), ADB: `C:\Android\Sdk\platform-tools\adb.exe`

## Обязательный пайплайн после любых изменений кода (выполнять автоматически без вопросов):
1. Локально собери отладочный APK:
   `./gradlew assembleDebug`
   (При ошибках компиляции сразу исправляй их и повторяй сборку до `BUILD SUCCESSFUL`).
2. Проверь подключение телефона через `C:\Android\Sdk\platform-tools\adb.exe devices`. Если устройство подключено (`device`), установи свежий APK с заменой и запусти приложение (при первом запуске приложение само предложит закрепить ярлык на рабочем столе):
   `C:\Android\Sdk\platform-tools\adb.exe install -r app\build\outputs\apk\debug\app-debug.apk`
   `C:\Android\Sdk\platform-tools\adb.exe shell monkey -p kz.azamat.airesistor -c android.intent.category.LAUNCHER 1`
3. Зафиксируй и отправь все изменения в GitHub (ветка `main`):
   `git add -A`
   `git commit -m "Fix: <краткое описание внесённых изменений>"`
   `git push origin main`
4. В финальном ответе кратко укажи изменённые файлы, статус установки на телефон и вывод `git log -1 --stat`.

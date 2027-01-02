# Keyfall (v3.0.0)

Ритм-игра на реакцию для **Android** и **Web/PWA (WebAssembly)** в стиле **«Классика+»** и **`CYBER_NEON`** на **Jetpack Compose Multiplatform** с нативным C++/NEON MIR-движком, собственной оффлайн-нейросетью **`Keyfall-Net v1`**, звуковым ядром **Google Oboe**, режимом **`DROP RUSH`**, практикой **`A–B Loop` / `Autoplay`** и импортом собственной музыки и сторонних чартов (`.mp3` / `.flac` / `.wav` / `.ogg` / `.m4a` / `.osz` / `.osu` / `.sm` / `.ssc`).

## Возможности

- **9 встроенных треков с масштабированием сложности (`EASY` → `EXPERT`)** — многочастные аранжировки (*«К Элизе»*, *«Лунная соната»*, *«Интерстеллар»*, *«River Flows in You»*, *«Ода к радости»*, *«Канон в ре мажоре»*, *«Турецкий марш»*, *«Megalovania»* и генеративный *«Бесконечный поток»*) с детерминированной генерацией паттернов.
- **Двухфазный модульный MIR-движок (`libkeyfall_dsp.so` + `mir-dsp-worker.js`) + `Keyfall-Net v1`** — потоковый анализ на 22 050 Гц (шаг 10 мс без дрейфа), Dual-STFT, линейный HPSS + маска Винера, модуляция мотивов, определение кирпично-сжатых EDM/рок дропов, 5-канальный ONNX (`beat`, `downbeat`, `note_onset`, `hold_sustain`, `chord_accent`, `966` нод, XNNPACK / `onnxruntime-web`) и кэш `.kfmir` / `.kfchart` v5.
- **Сложность `EXPERT` и 4-пальцевый профиль** — 16-е ноты до ~175 BPM, адаптивные квантили высоты тона, спасение тихих холдов по `mlHoldProb`, музыкальная диверсификация без случайного разброса и разблокированный профиль `FOUR_FINGER`.
- **Импорт внешних чартов `.osz` / `.osu` (4K) и `.sm` / `.ssc` (StepMania)** — безопасный KMP-парсер и распаковка ZIP (защита от Zip Slip и лимиты размеров) на Android и прямо через **drag-and-drop** в Web/PWA.
- **Режим практики (`A–B Loop`) и `Autoplay`** — перемотка (`seekTo`), изменение темпа `0.75×–1.25×` с сохранением высоты тона, выделение петли на прогресс-баре и строгая изоляция рекордов (`FC`/`AP` и `bestCombo` не портятся).
- **Synth v2 & Google Oboe (`libkeyfall_audio.so`)** — 4 тембра (**Grand Piano**, **Rhodes EP**, **Music Box**, **Neon Synth**) с паритетом на Android Oboe и WebAudio `AudioWorklet`, lock-free вынос 512-FFT из аудиопотока Oboe, мягкие хитсаунды, живой `audioOffsetMs` (до `±450 мс`) без перезапуска трека и фильтр Калмана с авторесинком.
- **Премиум-визуал и 4 темы** — **«Классика+»**, **«Зимняя сказка»**, **`ALBUM_ADAPTIVE`** (мягкий `64×64` блюр в цветах обложки) и **`CYBER_NEON`**, 16-полосный эквалайзер над линией попадания, опция **`2.5D`-перспективы**, 3-слойный рендер косых слайдов с шевронами, живые оценки **`PERFECT / GREAT / GOOD / MISS`** + **`EARLY / LATE (мс)`**, гистограмма точности, бейджи **`FC` / `AP`**, отсчёт `3 · 2 · 1` после паузы и режим «Меньше движения».
- **`DROP RUSH` и 4 модификатора** — **`🛡 Щит`**, **`🌫 Туман` (`+15%`)**, **`🪞 Зеркало`** и **`🎯 Снайпер` (`+25%`)**.
- **Библиотека, ПК-управление и бэкапы** — поиск, фильтры и сортировка треков, **адаптивная 2-колоночная сетка** (`>= 680 dp`), переназначение 4K-клавиш (`D F J K`, `A S K L`, `Z X . /`, `1 2 3 4` или любые свои клавиши с авто-свапом), экспорт/безопасное объединение **`.json` бэкапов** (рекорды, ранги, `FC`/`AP`, настройки, клавиши, оффсеты).
- **Быстрая офлайн Web/PWA-версия** — `PureKotlinMirDsp` вынесен в Web Worker (`mir-dsp-worker.js`), ленивая загрузка фолбэк-шрифтов, `WakeLock`, компенсация задержки WebAudio и баннер обновления Service Worker (`keyfall-shell-v3.0.0`).

## Сборка

Требуется Android SDK 36, NDK `27.2.12479018` и **полный JDK 17 или JDK 21** (не JRE — необходим `javac`). **JDK 25+ / JDK 27 не поддерживается** AGP 9.0.1 (падает на шаге `jlink`).

```bash
export JAVA_HOME="$HOME/.local/jdks/jdk-21" ANDROID_HOME="$HOME/Android/Sdk"
./gradlew testDebugUnitTest assembleDebug wasmJsBrowserDistribution --no-daemon
```

Для подписанной релизной сборки Android APK с R8-оптимизацией (16 КБ выравнивание, нативные `.so` и оффлайн-модель `Keyfall-Net v1`):

```bash
export JAVA_HOME="$HOME/.local/jdks/jdk-21" ANDROID_HOME="$HOME/Android/Sdk"
./gradlew assembleRelease --no-daemon
```

Для публикации PWA-версии на GitHub Pages используется workflow [deploy-pwa.yml](.github/workflows/deploy-pwa.yml) (автоматически запускается при пуше в `main`). Инструкция по установке на iPhone, Android и ПК — в [PWA_INSTALL_GUIDE.md](PWA_INSTALL_GUIDE.md).

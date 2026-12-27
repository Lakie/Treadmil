# С2: overscan на R804 (Android 6.0.1), 27.12.2026

Перевірку виконала сесія Claude Code на Mac власника через adb. Знімки лишилися на Mac власника (`c2a_resolver.png`, `c2a_youtube_chrome_firstrun.png`, `c2a_youtube.png`, `c2a_home.png`, `c2a_after_reset.png`) і в репозиторій не додані.

Перевірено лише YouTube. Netflix і Kinomap не перевірялися.

**Висновок:** overscan технічно працює, але припущення «сторонні застосунки акуратно лягають у центр» для YouTube і Launcher3 не підтвердилося. Смугу перемотування перевірити не вдалося: плеєр не відкрився.

## 1. Вивід команд

- `wm size`: 1920x1080. `wm density`: 160.
- `dumpsys window displays` до зміни: `init=1920x1080 160dpi cur=1920x1080 app=1920x1032 rng=1080x1008-1920x1848`. Рядка overscan немає.
- `display_settings.xml` до зміни: файлу немає.
- `wm overscan 120,0,280,140`: rc=0.
- `dumpsys window displays` після зміни: той самий рядок, `app=1920x1032`. Відфільтрований grep не показує, чи overscan активний.
- `display_settings.xml` при overscan: `<display name="local:0" overscanLeft="120" overscanRight="280" overscanBottom="140" />`. Налаштування записується у файл; чи зберігається після перезавантаження — не перевірялося.
- `pm list features`: лише `touchscreen.multitouch`, `.distinct`, `.jazzhand`. Freeform і picture-in-picture немає.
- `getprop | grep multi|freeform`: порожньо.
- `wm overscan reset`: rc=0, після нього `dumpsys | grep overscan` порожній.

## 2. Геометрія

Очікувана область: x 120..1640, y 0..940.

- **StatusBar:** `[120,0][1640,24]` — у межах області.
- **NavigationBar:** вікно `[0,892][1920,940]` на всю ширину; кнопки x≈703..1216, центровані за фізичним екраном, а не за областю.
- **Діалог вибору застосунку:** `[120,24][1640,892]` — ліг правильно.
- **YouTube 17.34.36:** вікно `[0,0][1920,1080]`, insets `overscan=[120,0][280,140]`. Відступи накопичуються по вкладених view:
  - `action_bar_root` — `[120,0][1640,940]`;
  - `android:id/content` — `[240,0][1360,800]`;
  - вміст — `[360,24][1080,612]`.

  Тобто відступи враховано тричі. Корисна область — 720×588 замість 1520×868, зміщена вліво вгору. Масштабування немає, вміст перекомпоновано.
- **Поля YouTube** не суцільно чорні: частина світла (фон вікна), частина чорна.
- **Launcher3:** іконки стиснуті, обрізані й зсунуті вліво; шпалери на весь екран.
- **Chrome:** діалог першого запуску центрований в області.

## 3. Reset

Повернення підтверджено:
- `display_settings.xml` — `<display-settings />`;
- StatusBar — `[0,0][1920,24]`;
- NavigationBar — `[0,1032][1920,1080]`;
- знімок нормальний.

## Відхилення і побічні знахідки

- YouTube 17.34.36 показує «This version of YouTube is out of date and no updates are available for your device». Відео в нативному застосунку не відкривається — окрема проблема.
- Chrome на першому запуску просить прийняти умови Google; їх не приймали.
- У `/dev/ttyS3` нічого не писали.

## Не перевірено

- відео і смуга перемотування;
- Netflix і Kinomap;
- YouTube у браузері;
- збереження overscan після перезавантаження;
- повний `dumpsys window displays` під час overscan.

---

# Перше встановлення dev-релізу, 27.12.2026

- APK `0.1.0-dev.15+21029ce` (versionCode 1015), sha256 `0807af67…98fc` — збігся з `manifest.json`.
- `adb install -r`: Success. targetSdk 23.
- Запуск: падінь немає, `Displayed .app.MainActivity: +369ms`. Попередження: `ClassLoader referenced unknown path: /data/app/io.github.lakie.treadmill-1/lib/arm` (нативних бібліотек ще немає).
- Екран: «Treadmil · Версія 0.1.0-dev.15+21029ce (код 1015) · Збірка 15 · 21029ce · канал dev · OTA: Lakie/Treadmil · ключ маніфесту задано».
- Після HOME — діалог «Select a Home app»: Treadmil і Launcher3. Обрано Launcher3 «Just once», лаунчер за замовчуванням не закріплено.

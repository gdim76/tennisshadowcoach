# Диагностические скрипты

Записи и экспорты в `data/` в git не попадают, скрипты в этой папке — попадают. Все команды запускаются из корня репозитория.

## Подготовка

```bash
python3 -m venv .venv-diag && .venv-diag/bin/pip install -r data/scripts/requirements.txt
```

Для работы с телефоном нужен `adb` (Android platform-tools), для кадров из видео — `ffmpeg`.

## Скрипты

| Скрипт | Что делает |
|---|---|
| `pull_recordings.sh` | Забирает с телефона новые видео, CSV точек, metadata и CSV замахов в `data/`. Повторно не скачивает (файл, переименованный с меткой вроде `-4-5-front`, тоже считается скачанным). CSV точек без metadata пропускает: анализ ещё идёт. `--list` — только показать файлы на телефоне. |
| `check_segmentation.py` | Эталонная сегментация (`swing_segmentation_reference.py` в корне). Без аргументов — все размеченные ролики из `app/src/test/resources`: счёт по умолчанию и матрица параметров. С путями к CSV — окна замахов этих файлов. |
| `plot_coordinate.py` | График координаты замаха с порогами и окнами (засчитанные — оранжевые, остальные — серые) и размера торса в кадре. |
| `swing_features.py` | Признаки каждого окна замаха: подъём руки, отведение назад, разворот плеч, разворот плеч относительно таза. Так найдено правило «неполный замах». |
| `contact_sheet.sh` | Кадры видео одной картинкой — проверить ручной счёт или момент. |
| `adb_ui.sh` | Управление приложением на телефоне для проверок: `dump`, `tap "<текст>"`, `screenshot`, `start`. Пока открыто «Зеркало», `dump` не работает (превью камеры). |
| `extract_reference_pose.py` | Офлайн извлекает 33 image/world-точки из локального учебного видео тем же `.task`-файлом MediaPipe, что использует приложение. Ничего не скачивает. |
| `analyze_reference_video.py` | Размечает M5-ролик на планы, измеряет ракурс и кадрирование как приложение (`estimateView`, `FramingCheck`), сегментирует замахи, находит фазы и считает признаки. Границы планов привязаны к этому ролику. |
| `build_reference_template.py` | Собирает шаблон `app/src/main/assets/templates/` только из утверждённых владельцем замахов и сверяет 3D-признаки между ракурсами. Чисел вручную в шаблоне нет. |
| `render_reference_sheets.py` | Листы кадров шести фаз каждого замаха для ручной проверки. |
| `compare_with_reference.py` | Сравнивает замахи владельца (экспорт приложения или журнал `live_*.csv`) с шаблоном теми же правилами, что `TechniqueCheck` в приложении: признаки по каждому замаху, какое замечание прозвучит, доля срабатываний. Допуски держать в синхроне с `TechniqueConfig`. |
| `check_hand_lag.py` | Проверка «хлыста» (отведения кисти): модель кисти MediaPipe (`data/models/hand_landmarker.task`, скачана один раз, в Git не входит) на вырезе вокруг запястья, угол «предплечье — кисть» по кадрам. Только для оценки, в приложение не встроено. |
| `check_reference_timeline.py` | Проверяет порядок фаз и что завершение раньше конца окна (возврата руки). |

## M5: воспроизведение разбора локального эталона

Результаты разбора и принятые владельцем планы записаны в
`docs/M5_REFERENCE_TEMPLATE_REPORT.md`. В Git попадают только скрипты,
отчёт и шаблон `app/src/main/assets/templates/`; исходное видео, CSV поз,
JSON разбора и листы кадров остаются игнорируемыми локальными данными.
Извлечение позы на компьютере занимает несколько минут.

Нужен Python 3.9+ и зависимости из этого файла (MediaPipe зафиксирован на
1.2.3). Команды запускаются из корня репозитория:

```bash
.venv-diag/bin/python -I data/scripts/extract_reference_pose.py \
  data/reference/Forehand_all_view.mp4 \
  data/reference/m5_reference_analysis/landmarks_forehand_all_view.csv \
  --model app/src/main/assets/pose_landmarker_lite.task

.venv-diag/bin/python -I data/scripts/analyze_reference_video.py \
  data/reference/m5_reference_analysis/landmarks_forehand_all_view.csv \
  data/reference/m5_reference_analysis/analysis.json

.venv-diag/bin/python -I data/scripts/check_reference_timeline.py \
  data/reference/m5_reference_analysis/analysis.json

.venv-diag/bin/python -I data/scripts/build_reference_template.py \
  data/reference/m5_reference_analysis/analysis.json \
  app/src/main/assets/templates/forehand_intuitive_tennis_slow_motion.json \
  --video data/reference/Forehand_all_view.mp4

.venv-diag/bin/python -I data/scripts/render_reference_sheets.py \
  --video data/reference/Forehand_all_view.mp4 \
  --analysis data/reference/m5_reference_analysis/analysis.json \
  --output-dir data/reference/m5_reference_analysis
```

Это только офлайн-разбор уже предоставленного владельцем файла: не добавляй
YouTube-ссылки, не скачивай ролик и не коммить его либо извлечённые точки.
Версия Python MediaPipe и декодер могут отличаться от Android, поэтому
полученный JSON нельзя превращать в пороги замечаний без отдельной проверки
на данных приложения и телефоне.

## Как добавить ролик в автотесты

1. Снять на телефоне, проанализировать в приложении (в блоке «Для диагностики» можно сразу ввести ручной счёт).
2. `data/scripts/pull_recordings.sh`.
3. Проверить: `.venv-diag/bin/python -I data/scripts/check_segmentation.py data/landmarks_<id>.csv`.
4. Скопировать `landmarks_<id>.csv` и `.metadata.json` (с `expected_swings` и `manual_counts`) в `app/src/test/resources/m3/` — ролик автоматически войдёт во все тесты счёта и устойчивости.

#!/usr/bin/env bash
#
# Отправка собранного APK в Telegram ботом.
#
#   send-apk.sh <путь к .apk или каталог с ним> [подпись]
#
# Нужны переменные окружения:
#   TG_TOKEN — токен бота от @BotFather
#   TG_CHAT  — идентификатор чата
#
set -euo pipefail

TARGET="${1:-app/build/outputs/apk/debug}"
CAPTION_EXTRA="${2:-}"

# Лимит Telegram на файл от бота. Больше — API откажет, и лучше сказать об этом
# заранее понятными словами, чем показать ошибку протокола.
MAX_BYTES=$((50 * 1024 * 1024))

if [ -z "${TG_TOKEN:-}" ] || [ -z "${TG_CHAT:-}" ]; then
    echo "Не заданы TG_TOKEN и/или TG_CHAT — отправлять нечем." >&2
    exit 2
fi

if [ -d "$TARGET" ]; then
    # Из каталога берём самый свежий APK: при нескольких вариантах сборки
    # интересует тот, что только что собрался.
    APK=$(find "$TARGET" -name '*.apk' -type f -print0 \
        | xargs -0 ls -t 2>/dev/null \
        | head -1 || true)
else
    APK="$TARGET"
fi

if [ -z "${APK:-}" ] || [ ! -f "$APK" ]; then
    echo "APK не найден: $TARGET" >&2
    exit 1
fi

BYTES=$(wc -c < "$APK" | tr -d ' ')
SIZE=$(du -h "$APK" | cut -f1)

if [ "$BYTES" -gt "$MAX_BYTES" ]; then
    echo "APK весит $SIZE — бот Telegram не отправит файл больше 50 МБ." >&2
    echo "Варианты: собрать только нужные ABI, включить minify, либо забрать APK из артефактов сборки." >&2
    exit 1
fi

CAPTION="Сборка $(basename "$APK") · $SIZE"
if [ -n "${GITHUB_REF_NAME:-}" ]; then
    CAPTION="$CAPTION · ветка ${GITHUB_REF_NAME}"
fi
if [ -n "${GITHUB_SHA:-}" ]; then
    CAPTION="$CAPTION · ${GITHUB_SHA:0:7}"
fi
if [ -n "$CAPTION_EXTRA" ]; then
    CAPTION="$CAPTION · $CAPTION_EXTRA"
fi

echo "Отправляю $APK ($SIZE) в Telegram"

# chat_id и подпись идут через --form-string: в них попадают имена веток и
# сообщения коммитов, а в них бывает что угодно, вплоть до символа @, который
# curl в обычном -F понял бы как «прочитать файл».
# Сбой соединения не должен обрывать скрипт на set -e: иначе наружу уйдёт голый
# код curl, а подсказки ниже не успеют напечататься.
set +e
HTTP_CODE=$(curl -sS -X POST "https://api.telegram.org/bot${TG_TOKEN}/sendDocument" \
    --form-string chat_id="${TG_CHAT}" \
    --form-string caption="${CAPTION}" \
    -F document=@"${APK}" \
    -o /tmp/telegram-apk-response.json \
    -w '%{http_code}')
CURL_STATUS=$?
set -e

if [ "$CURL_STATUS" -ne 0 ]; then
    echo "Не удалось достучаться до Telegram (curl завершился с кодом $CURL_STATUS)." >&2
    echo "Подсказка: проверьте сеть. Если сборка идёт за прокси или в закрытом контуре," >&2
    echo "api.telegram.org может быть недоступен — тогда забирайте APK из артефактов сборки." >&2
    exit 1
fi

if [ "$HTTP_CODE" = "200" ]; then
    echo "Отправлено."
    exit 0
fi

echo "Telegram вернул HTTP $HTTP_CODE" >&2
# В ответе лежит описание ошибки, но там же может быть и токен в эхо-запросе —
# показываем только описание.
if command -v python3 >/dev/null 2>&1; then
    python3 -I -c 'import json,sys
try:
    d=json.load(open("/tmp/telegram-apk-response.json"))
    print("Причина:", d.get("description","(не указана)"), file=sys.stderr)
except Exception:
    pass'
fi

case "$HTTP_CODE" in
    401) echo "Подсказка: токен неверен или отозван." >&2 ;;
    403) echo "Подсказка: откройте чат со своим ботом и нажмите «Запустить» — писать первым бот не может." >&2 ;;
    400) echo "Подсказка: проверьте chat_id. У групп он отрицательный, вида -1001234567890." >&2 ;;
    413) echo "Подсказка: файл слишком большой для бота." >&2 ;;
esac

exit 1

#!/usr/bin/env bash
# Генерує ключі підпису релізів і (за наявності gh) кладе їх у секрети environment `release`.
#
#   tools/release/gen-keys.sh [--dir ~/treadmill-keys] [--repo owner/repo] [--alias treadmil] [--no-gh]
#
# Створює в теці (поза репозиторієм, права 700/600):
#   release.jks            — keystore підпису APK (PKCS12, RSA 4096, ~35 років)
#   ota-manifest.pem       — приватний ключ маніфесту OTA (EC P-256, PKCS#8)
#   ota-manifest.pub.b64   — публічний ключ маніфесту (base64 DER) — не секрет
#   passwords.txt          — паролі keystore і alias
# Паролі генеруються випадково і ніде не друкуються. Секрети передаються в gh через stdin.
# Існуючі ключі ніколи не перезаписуються.
# Сумісний з bash 3.2 (macOS). Потрібні: keytool (JDK), openssl, base64; необов'язково gh.
set -euo pipefail

DIR="${HOME}/treadmill-keys"
REPO=""
ALIAS="treadmil"
USE_GH=1
ENV_NAME="release"
VALIDITY_DAYS=12784   # 35 років

die() { echo "ПОМИЛКА: $*" >&2; exit 1; }
info() { echo "• $*"; }

while [ $# -gt 0 ]; do
  case "$1" in
    --dir) DIR="${2:?}"; shift 2 ;;
    --repo) REPO="${2:?}"; shift 2 ;;
    --alias) ALIAS="${2:?}"; shift 2 ;;
    --no-gh) USE_GH=0; shift ;;
    -h|--help) sed -n '2,15p' "$0"; exit 0 ;;
    *) die "невідомий аргумент: $1 (див. --help)" ;;
  esac
done

for tool in keytool openssl base64; do
  command -v "$tool" >/dev/null 2>&1 || die "немає $tool (keytool — з JDK: brew install --cask temurin@17)"
done
# На macOS /usr/bin/keytool — заглушка, яка без встановленого JDK не працює.
keytool -help >/dev/null 2>&1 || die "keytool є, але не запускається — схоже, не встановлено JDK.
  Встановіть: brew install --cask temurin@17   (перевірка: java -version)"

# Тека не повинна бути всередині git-репозиторію: ключі не мають потрапити в коміт.
parent="$DIR"
while [ ! -d "$parent" ]; do parent=$(dirname "$parent"); done
if git -C "$parent" rev-parse --is-inside-work-tree >/dev/null 2>&1; then
  die "$DIR всередині git-репозиторію ($(git -C "$parent" rev-parse --show-toplevel)). Оберіть теку поза ним, наприклад ~/treadmill-keys"
fi

umask 077
mkdir -p "$DIR"
chmod 700 "$DIR"
KS="$DIR/release.jks"
PEM="$DIR/ota-manifest.pem"
PUB="$DIR/ota-manifest.pub.b64"
PW="$DIR/passwords.txt"
for f in "$KS" "$PEM" "$PW"; do
  [ ! -e "$f" ] || die "$f уже існує — ключі не перезаписуються. Використайте наявні або іншу теку (--dir)."
done

random_password() { openssl rand -base64 48 | tr -dc 'A-Za-z0-9' | cut -c1-32; }
STORE_PASS=$(random_password)
[ ${#STORE_PASS} -eq 32 ] || die "не вдалося згенерувати пароль"
export TREADMILL_GEN_STOREPASS="$STORE_PASS"

info "Генерую keystore (RSA 4096) — це може зайняти до хвилини…"
# Пароль передається через змінну середовища (:env), а не в аргументах (його не видно в ps).
# Для PKCS12 пароль ключа збігається з паролем сховища.
# Пароль іде через змінну середовища, тож у виводі keytool його немає — помилку показуємо.
if ! KT_ERR=$(keytool -genkeypair -keystore "$KS" -storetype PKCS12 -alias "$ALIAS" \
  -keyalg RSA -keysize 4096 -validity "$VALIDITY_DAYS" -dname "CN=Treadmil console" \
  -storepass:env TREADMILL_GEN_STOREPASS -keypass:env TREADMILL_GEN_STOREPASS 2>&1); then
  rm -f "$KS"
  echo "$KT_ERR" | grep -v -i 'pass' >&2
  die "keytool не зміг створити keystore (вивід вище; java -version: $(java -version 2>&1 | head -1))"
fi
chmod 600 "$KS"
{
  echo "SIGNING_KEYSTORE_PASSWORD=$STORE_PASS"
  echo "SIGNING_KEY_ALIAS=$ALIAS"
  echo "SIGNING_KEY_PASSWORD=$STORE_PASS"
} > "$PW"
chmod 600 "$PW"

info "Генерую ключ маніфесту OTA (EC P-256)…"
openssl ecparam -name prime256v1 -genkey -noout 2>/dev/null | openssl pkcs8 -topk8 -nocrypt -out "$PEM" 2>/dev/null \
  || die "openssl не зміг створити EC-ключ"
chmod 600 "$PEM"
openssl pkey -in "$PEM" -noout -text 2>/dev/null | grep -Eq 'prime256v1|P-256' || die "ключ маніфесту не P-256"
openssl pkey -in "$PEM" -pubout -outform DER 2>/dev/null | base64 | tr -d '\n' > "$PUB"
chmod 644 "$PUB"

FINGERPRINT=$(keytool -list -v -keystore "$KS" -alias "$ALIAS" -storepass:env TREADMILL_GEN_STOREPASS 2>/dev/null \
  | sed -n 's/^[[:space:]]*SHA256: *//p' | head -1)
info "Ключі збережено в $DIR"
info "Відбиток сертифіката APK (SHA-256, не секрет): ${FINGERPRINT:-невідомо}"
info "Публічний ключ маніфесту (не секрет): $(cat "$PUB")"

upload_secrets() {
  if [ -z "$REPO" ]; then
    REPO=$(gh repo view --json nameWithOwner -q .nameWithOwner 2>/dev/null || true)
    [ -n "$REPO" ] || REPO="Lakie/Treadmil"
  fi
  info "Репозиторій: $REPO, environment: $ENV_NAME"
  gh auth status >/dev/null 2>&1 || { echo "gh не авторизовано (gh auth login) — секрети не завантажено."; return 1; }

  if ! gh api "repos/$REPO/environments/$ENV_NAME" >/dev/null 2>&1; then
    echo "Environment '$ENV_NAME' не існує."
    echo "  Створіть його в UI: https://github.com/$REPO/settings/environments → New environment → $ENV_NAME"
    echo "  або командою: gh api -X PUT repos/$REPO/environments/$ENV_NAME"
    if [ -t 0 ]; then
      printf "Створити зараз через gh api? [y/N] "
      read -r answer
      case "$answer" in
        y|Y|yes|так) gh api -X PUT "repos/$REPO/environments/$ENV_NAME" >/dev/null || { echo "Не вдалося створити environment."; return 1; } ;;
        *) echo "Секрети не завантажено."; return 1 ;;
      esac
    else
      echo "Секрети не завантажено."; return 1
    fi
  fi

  # Значення йдуть через stdin — не потрапляють в аргументи процесу.
  base64 < "$KS" | tr -d '\n' | gh secret set SIGNING_KEYSTORE_BASE64 --env "$ENV_NAME" --repo "$REPO" >/dev/null
  printf '%s' "$STORE_PASS" | gh secret set SIGNING_KEYSTORE_PASSWORD --env "$ENV_NAME" --repo "$REPO" >/dev/null
  printf '%s' "$ALIAS" | gh secret set SIGNING_KEY_ALIAS --env "$ENV_NAME" --repo "$REPO" >/dev/null
  printf '%s' "$STORE_PASS" | gh secret set SIGNING_KEY_PASSWORD --env "$ENV_NAME" --repo "$REPO" >/dev/null
  gh secret set OTA_MANIFEST_PRIVATE_KEY --env "$ENV_NAME" --repo "$REPO" < "$PEM" >/dev/null
  info "5 секретів завантажено в environment '$ENV_NAME'."

  # Секрети рівня репозиторію workflow відхиляє (docs/dev/signing.md).
  repo_level=$(gh secret list --repo "$REPO" 2>/dev/null | awk '{print $1}' \
    | grep -E '^(SIGNING_KEYSTORE_BASE64|SIGNING_KEYSTORE_PASSWORD|SIGNING_KEY_ALIAS|SIGNING_KEY_PASSWORD|OTA_MANIFEST_PRIVATE_KEY)$' || true)
  if [ -n "$repo_level" ]; then
    echo "УВАГА: ці ключі є й серед секретів РЕПОЗИТОРІЮ — видаліть їх, інакше реліз впаде:"
    echo "$repo_level" | sed 's/^/    gh secret delete /; s/$/ --repo '"${REPO//\//\\/}"'/'
  fi
  return 0
}

uploaded=0
if [ "$USE_GH" -eq 1 ] && command -v gh >/dev/null 2>&1; then
  if upload_secrets; then uploaded=1; fi
fi
unset TREADMILL_GEN_STOREPASS

echo
if [ "$uploaded" -eq 0 ]; then
  echo "Секрети не завантажено автоматично. Додайте їх вручну в environment '$ENV_NAME' (docs/dev/signing.md, крок 5):"
  echo "  SIGNING_KEYSTORE_BASE64   ← base64 < $KS | tr -d '\\n' | pbcopy"
  echo "  SIGNING_KEYSTORE_PASSWORD, SIGNING_KEY_ALIAS, SIGNING_KEY_PASSWORD ← $PW"
  echo "  OTA_MANIFEST_PRIVATE_KEY  ← pbcopy < $PEM"
fi
echo "Далі: налаштуйте Deployment branches and tags і rulesets (docs/dev/signing.md, кроки 5.1–5.3)."
echo "ВАЖЛИВО: зробіть щонайменше дві офлайн-копії теки $DIR (зашифрований образ на USB + менеджер паролів)."
echo "Без release.jks оновити встановлений застосунок неможливо. Не кладіть теку в git і хмару відкритим текстом."

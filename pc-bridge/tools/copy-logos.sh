#!/usr/bin/env bash
# Копирует логотипы отправителей из ресурсов Android-приложения в public/logos/{logos,orglogos}.
# Запускать при каждом развёртывании (файлы в git не хранятся, см. .gitignore).
# Источник: первый аргумент, переменная LOGOS_SRC или ../app/src/main/assets (приложение «Сообщения» рядом с pc-bridge).
set -euo pipefail

here="$(cd "$(dirname "${BASH_SOURCE[0]}")/.." && pwd)"
src="${1:-${LOGOS_SRC:-$here/../app/src/main/assets}}"
dst="$here/public/logos"

if [[ ! -d "$src/logos" && ! -d "$src/orglogos" ]]; then
  echo "copy-logos: нет папок logos/ и orglogos/ в $src" >&2
  exit 1
fi

mkdir -p "$dst"
tmp=""
trap '[[ -n "$tmp" ]] && rm -rf "$tmp"' EXIT

total=0
for dir in logos orglogos; do
  [[ -d "$src/$dir" ]] || continue
  tmp="$(mktemp -d "$dst/.$dir.XXXXXX")"
  n=0
  for f in "$src/$dir"/*.png; do
    [[ -f "$f" ]] || continue
    name="$(basename "$f")"
    # Только имена, которые примет сервер: ^[a-z0-9_.-]+\.png$
    [[ "$name" =~ ^[a-z0-9_.-]+\.png$ ]] || { echo "copy-logos: пропущен $dir/$name (имя не по образцу)" >&2; continue; }
    install -m 0644 "$f" "$tmp/$name"
    n=$((n + 1))
  done
  rm -rf "$dst/$dir"
  mv "$tmp" "$dst/$dir"
  tmp=""
  chmod 0755 "$dst/$dir"
  echo "copy-logos: $dir — $n файлов"
  total=$((total + n))
done
echo "copy-logos: всего $total → $dst"

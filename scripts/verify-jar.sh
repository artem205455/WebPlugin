#!/usr/bin/env bash
set -euo pipefail

JAR="build/libs/CobblemonPaper-1.0.0.jar"
if [ ! -f "$JAR" ]; then
  echo "ERROR: expected JAR not found: $JAR" >&2
  exit 1
fi

ENTRIES="$(mktemp)"
trap 'rm -f "$ENTRIES"' EXIT
jar tf "$JAR" | sort -u > "$ENTRIES"

require_entry() {
  if ! grep -qx "$1" "$ENTRIES"; then
    echo "ERROR: missing JAR entry: $1" >&2
    exit 1
  fi
}

require_prefix() {
  if ! grep -q "^$1" "$ENTRIES"; then
    echo "ERROR: missing expected classes under: $1" >&2
    exit 1
  fi
}

forbid_prefix() {
  if grep -q "^$1" "$ENTRIES"; then
    echo "ERROR: forbidden or unrelocated dependency found in JAR: $1" >&2
    exit 1
  fi
}

require_entry "com/cobblemonpaper/CobblemonPaperPlugin.class"
require_entry "plugin.yml"
require_entry "defaults/config.yml"
require_entry "defaults/web.yml"
require_entry "web/index.html"
require_entry "web/404.html"
require_entry "web/500.html"
require_entry "web/assets/css/bootstrap.min.css"
require_entry "web/assets/js/bootstrap.bundle.min.js"
require_entry "web/assets/images/logo.svg"
require_prefix "com/cobblemonpaper/shaded/ktor/"
require_prefix "com/cobblemonpaper/shaded/netty/"
require_prefix "com/cobblemonpaper/shaded/bouncycastle/"

for forbidden in \
  "org/bukkit/" \
  "io/papermc/" \
  "com/mojang/" \
  "net/minecraft/" \
  "net/fabricmc/" \
  "net/neoforged/" \
  "net/minecraftforge/" \
  "com/cobblemon/" \
  "io/ktor/" \
  "io/netty/" \
  "org/bouncycastle/" \
  "org/slf4j/"; do
  forbid_prefix "$forbidden"
done

if unzip -p "$JAR" plugin.yml | grep -qE '^(commands|permissions):'; then
  echo "ERROR: plugin.yml must not declare Minecraft commands or permissions" >&2
  exit 1
fi

if ! unzip -p "$JAR" plugin.yml | grep -q "version: '1.0.0'"; then
  echo "ERROR: plugin.yml version was not expanded" >&2
  exit 1
fi

echo "JAR verification passed: $JAR ($(stat -c%s "$JAR") bytes)"

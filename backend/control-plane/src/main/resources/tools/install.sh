#!/bin/sh
# Installs one of Epi's tools in an image. The backend writes "files", "programs" and the others beside it, from tools.json.
set -eu
umask 022
here=$(pwd)
target=/opt/epi-tools/$NAME
fail() { echo "$TITLE can't be installed: $1" >&2; exit 1; }

case $(uname -m) in
  x86_64) processor=amd64 ;;
  aarch64 | arm64) processor=arm64 ;;
  *) fail "there is none for the processor $(uname -m)" ;;
esac
for loader in /lib64/ld-linux-x86-64.so.2 /lib/ld-linux-aarch64.so.1; do [ ! -e $loader ] || glibc=yes; done
[ -n "${glibc:-}" ] || fail "the image is not based on Debian, Ubuntu or another Linux with glibc. Alpine is not"

updated=
packages() { # install the first of "a|b" that the distribution has, for each
  command -v apt-get >/dev/null || return 1
  [ -n "$updated" ] || apt-get update || return 1
  updated=yes
  chosen=
  for each; do
    for name in $(echo "$each" | tr '|' ' '); do
      if [ -n "$(apt-cache show "$name" 2>/dev/null)" ]; then chosen="$chosen $name"; break; fi
    done
  done
  DEBIAN_FRONTEND=noninteractive apt-get install -y --no-install-recommends $chosen </dev/null
}

if [ -s packages ]; then
  packages $(cat packages) || fail "the packages that it needs could not be installed"
fi
if ! command -v curl >/dev/null && ! command -v wget >/dev/null; then
  packages curl ca-certificates || fail "the image has no curl and no wget. Add one to it, with ca-certificates"
fi

rm -rf "$target"
mkdir -p "$target"
while read -r for_processor sha256 folder url; do
  [ "$for_processor" = $processor ] || continue
  work=$(mktemp -d)
  file=$work/${url##*/}
  echo "Downloading $url"
  if command -v curl >/dev/null; then
    curl -fsSL --retry 3 -o "$file" "$url" || fail "$url could not be downloaded"
  else
    wget -qO "$file" "$url" || fail "$url could not be downloaded"
  fi
  echo "$sha256  $file" | sha256sum -c - >/dev/null || fail "$url is not the file that Epi expects"
  mkdir "$work/content"
  case $file in
    *.zip)
      command -v unzip >/dev/null || packages unzip || fail "the image has no unzip. Add it to the image"
      unzip -q "$file" -d "$work/content" ;;
    *.tar.gz | *.tgz) tar -xzf "$file" -C "$work/content" --no-same-owner ;;
    *) install -m 755 "$file" "$work/content/" ;;
  esac
  rm "$file"
  # Without the folders around it, whose names differ from version to version.
  content=$work/content
  while [ "$(ls -A "$content" | wc -l)" = 1 ] && [ -d "$content/$(ls -A "$content")" ]; do
    content=$content/$(ls -A "$content")
  done
  mkdir -p "$target/$folder"
  cp -R "$content/." "$target/$folder/"
  rm -rf "$work"
done <files
[ -n "$(ls -A "$target")" ] || fail "there is none for this processor"

cd "$target"
for each in $(cat "$here/executable"); do chmod 755 "$each"; done # some archives don't say what is a program
mkdir -p /usr/local/bin
for each in $(cat "$here/programs"); do
  [ -x "$each" ] || fail "it has no $each"
  ln -sf "$target/$each" /usr/local/bin/
done
if [ -n "$BROWSER" ]; then
  # The container is what keeps it in, and its own way to do that needs rights that containers don't have.
  rm -f /usr/local/bin/chromium
  printf '#!/bin/sh\nexec %s --no-sandbox --disable-dev-shm-usage "$@"\n' "$target/$BROWSER" >/usr/local/bin/chromium
  chmod 755 /usr/local/bin/chromium
  mkdir -p /opt/google/chrome # where Playwright looks for Chrome
  ln -sf /usr/local/bin/chromium /opt/google/chrome/chrome
fi
rm -rf /var/lib/apt/lists/*

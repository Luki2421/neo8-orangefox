# Klon tagu z kontrola commitu (wczytywany przez "source" w skryptach budowy). Tag mozna przestawic na inny commit,
# a hash commitu wyznacza tresc zrodel - inny commit pod tym samym tagiem przerywa budowe.
# Uzycie: clone_pinned <url> <tag> <commit> <katalog>
clone_pinned() {
  local url="$1" tag="$2" want="$3" dir="$4" got tmp attempt
  [[ ! -e "$dir" && ! -L "$dir" ]] || return 1
  for attempt in 1 2 3; do
    tmp=$(mktemp -d "./.clone.XXXXXXXX") || return 1
    if timeout 60s git -c advice.detachedHead=false clone -q --depth 1 -b "$tag" "$url" "$tmp/src"; then
      got=$(git -C "$tmp/src" rev-parse HEAD) || got=""
      if [[ "$got" != "$want" || -z "$got" ]]; then
        echo "BLAD: $url tag $tag = $got, oczekiwano $want - zrodla zmienione, nie buduje z nich" >&2
        rm -rf -- "$tmp"
        return 1
      fi
      mv -T -- "$tmp/src" "$dir" || return 1
      rmdir -- "$tmp"
      echo "zrodla: $dir $tag @ $got"
      return 0
    fi
    rm -rf -- "$tmp"
    echo "Nie udalo sie pobrac $dir ($attempt/3)" >&2
    if [[ "$attempt" != 3 ]]; then sleep 3; fi
  done
  return 1
}

# Klon tagu z kontrola commitu (wczytywany przez "source" w skryptach budowy). Tag mozna przestawic na inny commit,
# a hash commitu wyznacza tresc zrodel - inny commit pod tym samym tagiem przerywa budowe.
# Uzycie: clone_pinned <url> <tag> <commit> <katalog>
clone_pinned() {
  local url="$1" tag="$2" want="$3" dir="$4" got
  git -c advice.detachedHead=false clone -q --depth 1 -b "$tag" "$url" "$dir" || return 1
  got=$(git -C "$dir" rev-parse HEAD)
  if [ "$got" != "$want" ]; then
    echo "BLAD: $url tag $tag = $got, oczekiwano $want - zrodla zmienione, nie buduje z nich" >&2
    rm -rf "$dir"
    return 1
  fi
  echo "zrodla: $dir $tag @ $got"
}

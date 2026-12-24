#!/usr/bin/env bash
# 모든 TLA+ 모델을 돌려 .cfg 첫머리의 "EXPECT:"와 비교한다.
#
#   spec/tlc.sh                    모든 모델
#   spec/tlc.sh R07                요구사항 하나
#   spec/tlc.sh R07_bad_noreserve  모델 하나
#   spec/tlc.sh -v R07_safe        TLC 출력(반례 포함)도 보여 준다
#   JOBS=2 spec/tlc.sh             동시에 돌릴 모델 수 (기본: 코어의 절반, 최대 6)
#
# 모델의 종류
#   RNN_safe*.cfg   안전한 설계. 통과해야 한다
#   RNN_bad_*.cfg   잘못된 설계. 적어 둔 규칙에서 반례가 나와야 한다
#   RNN_reach*.cfg  안전한 설계에서 중요한 상황이 실제로 생기는지 본다.
#                   "생기지 않는다"는 식이 깨져야 한다. 안 깨지면 safe의 통과는 의미가 없다
#
# 규칙 R07-08은 이름이 R07_08_로 시작하는 불변식이나 속성이다.
set -u
cd "$(dirname "$0")" || exit 2

VERSION=v1.8.0
SHA256=b6cd3c359d6b9f5ee8af6699fb8e0e87606cbbff644954fbe79fd8f4b68da6f7
JAR=.tools/tla2tools.jar

# 모델 하나를 돌려 결과를 $WORK/<모델>.result에 쓴다.
run_one() {
  local model=$1 cfg=$1.cfg module expect out broken actual states mark
  module=$(ls "${model%%_*}"_*.tla)
  expect=$(sed -n 's/^\\\* EXPECT: //p' "$cfg")
  out="$WORK/$model.txt"
  java -Xmx2g -XX:+UseSerialGC -cp "$JAR" tlc2.TLC -workers 1 -deadlock -noGenerateSpecTE \
    -metadir "$WORK/$model.states" -config "$cfg" "$module" >"$out" 2>&1

  broken=$(sed -nE 's/^Error: (Invariant|Action property|Temporal property|Property) ([A-Za-z0-9_]+) (is|was) violated.*/\2/p' "$out" | head -1)
  if [ -z "$broken" ] && grep -q '^Error: Temporal properties were violated' "$out"; then
    broken=$(sed -n 's/^PROPERTIES //p' "$cfg")   # TLC가 이름을 주지 않는다. 잘못된 설계의 속성은 하나다
  fi
  if grep -q 'Model checking completed. No error has been found' "$out"; then actual=pass
  elif [ -n "$broken" ]; then actual="violate $broken"
  else actual="error"; fi

  states=$(sed -nE 's/^[0-9,]+ states generated.*, ([0-9,]+) distinct states found.*/\1/p' "$out" | tail -1)
  if [ "$actual" = "$expect" ]; then mark="OK  "; else mark="FAIL"; fi
  {
    printf '%s %-24s %-46s 상태 %s\n' "$mark" "$model" "$actual" "${states:-?}"
    [ "$actual" = "$expect" ] || printf '     기대: %s\n' "$expect"
    if [ "$VERBOSE" = 1 ] || [ "$actual" = error ]; then sed 's/^/     | /' "$out"; fi
  } >"$WORK/$model.result"
}
if [ "${1:-}" = "--one" ]; then run_one "$2"; exit 0; fi

VERBOSE=0
if [ "${1:-}" = "-v" ]; then VERBOSE=1; shift; fi
filter=${1:-}

command -v java >/dev/null || { echo "java가 필요합니다" >&2; exit 2; }
if [ ! -f "$JAR" ]; then
  mkdir -p .tools
  curl -fsSL -o "$JAR.part" "https://github.com/tlaplus/tlaplus/releases/download/$VERSION/tla2tools.jar" \
    && mv "$JAR.part" "$JAR" || { echo "TLC를 내려받지 못했습니다" >&2; exit 2; }
fi
echo "$SHA256  $JAR" | shasum -a 256 -c - >/dev/null 2>&1 \
  || { echo "$JAR의 SHA-256이 $VERSION과 다릅니다" >&2; exit 2; }

WORK=$(mktemp -d) || exit 2
trap 'rm -rf "${WORK:?}"' EXIT
export WORK VERBOSE

models=""
for cfg in R[0-9][0-9]_*.cfg; do
  model=${cfg%.cfg}
  case "$filter" in
    "") ;;
    R[0-9][0-9]) [ "${model%%_*}" = "$filter" ] || continue ;;
    *) [ "$model" = "${filter%.cfg}" ] || continue ;;
  esac
  models="$models $model"
done
[ -n "$models" ] || { echo "맞는 모델이 없습니다: $filter" >&2; exit 2; }

cores=$(getconf _NPROCESSORS_ONLN 2>/dev/null || echo 2)
jobs=$((cores / 2)); [ $jobs -gt 6 ] && jobs=6; [ $jobs -lt 1 ] && jobs=1
printf '%s\n' $models | xargs -n 1 -P "${JOBS:-$jobs}" ./tlc.sh --one

total=0; failed=0
for model in $models; do
  total=$((total + 1))
  if [ -f "$WORK/$model.result" ]; then cat "$WORK/$model.result"; else echo "FAIL $model 결과 없음"; fi
  grep -q '^OK' "$WORK/$model.result" 2>/dev/null || failed=$((failed + 1))
done

# 전체를 돌릴 때는 "명세"로 확인하기로 한 규칙이 빠짐없이 검사되는지도 본다.
if [ -z "$filter" ]; then
  rules=0
  for id in $(sed -nE 's/^\| (R[0-9][0-9]-[0-9][0-9]) \|.*\| 명세 \|$/\1/p' ../docs/requirements.md); do
    rules=$((rules + 1)); key=$(echo "$id" | tr - _)_; r=${id%-*}
    grep -hE '^(INVARIANTS|PROPERTIES) ' "$r"_safe*.cfg 2>/dev/null | grep -q " $key" \
      || { echo "FAIL $id: 안전한 설계에서 검사하지 않는다"; failed=$((failed + 1)); }
    grep -qE "EXPECT: violate $key" "$r"_bad_*.cfg 2>/dev/null \
      || { echo "FAIL $id: 이 규칙을 깨뜨리는 잘못된 설계가 없다"; failed=$((failed + 1)); }
  done
  echo "명세로 확인하는 규칙 ${rules}개"
fi

echo "모델 ${total}개, 문제 ${failed}개"
[ $failed -eq 0 ]

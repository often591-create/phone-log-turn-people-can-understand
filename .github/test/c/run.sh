#!/bin/bash
# C 分析程式的自動測試：用記憶體檢查工具編譯，餵各種正常和奇怪的檔案，只要當掉或有記憶體錯誤就失敗
set -e
cd "$(dirname "$0")"
ROOT=../../..
gcc -D__ANDROID__ -funsigned-char -I. -w -fsanitize=address,undefined -fno-sanitize-recover=undefined -g \
    $ROOT/phonecheck.c main.c -o pc_test
gcc -w -c $ROOT/phonecheck.c -o /dev/null          # 電腦版也要能編譯
mkdir -p cases
cp ../sample.txt cases/sample.txt
: > cases/empty.txt
head -c 2000000 /dev/urandom > cases/random.txt
sed 's/$/\r/' ../sample.txt > cases/crlf.txt
head -c 1500 ../sample.txt > cases/cut.txt
python3 - <<'P'
open('cases/longline.txt','w').write('[ro.product.model]: ['+'A'*200000+']\n'+'x'*3000000+'\n------ '+'B'*5000+' ------\nDUMP OF SERVICE '+'C'*5000+':\n')
P
fail=0
for f in cases/*.txt; do
    rm -rf out data && mkdir out && cp -r $ROOT/data data
    if ! (ulimit -s 65536; ./pc_test "$f" out > log.txt 2>&1); then
        if grep -q -E "ERROR: AddressSanitizer|runtime error" log.txt; then echo "失敗：$f"; head -30 log.txt; fail=1; fi
    fi
    if grep -q -E "ERROR: AddressSanitizer|runtime error" log.txt; then echo "失敗：$f"; head -30 log.txt; fail=1; else echo "通過：$f"; fi
done
exit $fail

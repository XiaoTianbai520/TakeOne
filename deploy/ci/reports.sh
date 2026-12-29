#!/usr/bin/env bash
set -euo pipefail

# Jenkins 复用工作区。前置检查中断时，不得把上次测试结果归到本次构建。
[[ $1 =~ ^[0-9]{13}$ ]]
since="@${1:0:10}.${1:10}"
reports() {
    local dir=$1 names=$2
    if [[ -d $dir && ! -L $dir ]]; then
        find "$dir" -maxdepth 1 -regextype posix-extended -type f -newermt "$since" -regex "$dir/($names)"
    fi
}
{
    reports output/playwright 'playwright\.log|progress\.jsonl|summary\.json|failures\.json|trace-[0-9]+\.json'
    reports apps/server/target/surefire-reports '[A-Za-z0-9_.$-]+\.(txt|xml|dump|dumpstream)'
} | paste -sd, -

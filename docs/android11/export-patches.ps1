# 从当前分支（android11 / android11-next）重新导出相对上游的 Android 11 补丁。
# 用法：在仓库根目录执行  pwsh docs/android11/export-patches.ps1
# 前提：改动已全部提交；存在 upstream remote（https://github.com/fw867/hypercar.git）。
param(
    [string]$Upstream = 'upstream/main'
)
$ErrorActionPreference = 'Stop'
Set-Location (git rev-parse --show-toplevel)

if (git status --porcelain --untracked-files=no -- . ':(exclude)docs/android11') {
    throw '还有未提交的代码改动；先提交再导出，否则补丁不完整。'
}
git fetch upstream
$base = git merge-base HEAD $Upstream
if (-not $base) { throw "找不到与 $Upstream 的共同祖先" }

$out = 'docs/android11/patches'
Get-ChildItem $out -Filter '00*' -ErrorAction SilentlyContinue | Remove-Item
# 排除本目录自身；只改文档的提交会生成空补丁，随后删除。
git -c core.quotepath=false format-patch "$base..HEAD" -o $out -- . ':(exclude)docs/android11'
Get-ChildItem $out -Filter '*.patch' | Where-Object { -not (Select-String -Path $_.FullName -Pattern '^diff --git' -Quiet) } | Remove-Item
# 补丁会提交进仓库：把作者姓名/邮箱匿名化（只改每个补丁头部第一处 From: 行）。
foreach ($patch in Get-ChildItem $out -Filter '*.patch') {
    $text = [IO.File]::ReadAllText($patch.FullName)
    $text = [regex]::new('(?m)^From: .*$').Replace($text, 'From: android11-port <android11-port@users.noreply.github.com>', 1)
    [IO.File]::WriteAllText($patch.FullName, $text, [Text.UTF8Encoding]::new($false))
}

Write-Host "基线：$base（$(git log -1 --format='%h %s' $base)）"
Get-ChildItem $out | Select-Object Name, Length | Format-Table -AutoSize
Write-Host '请把 README.md 顶部的「基于上游提交」更新为上面的基线。'

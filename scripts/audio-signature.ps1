#Requires -Version 7.0
param([switch]$Sign, [string]$Root = (Join-Path $PSScriptRoot '..'))
& (Join-Path $PSScriptRoot 'preset-signature.ps1') -Audio -Root $Root -Sign:$Sign

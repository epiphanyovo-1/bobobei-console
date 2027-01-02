#Requires -Version 7.0
param([switch]$Sign,[string]$Root=(Join-Path $PSScriptRoot '..'))
$ErrorActionPreference='Stop'
$base=(Resolve-Path $Root).Path
$assets='android/app/src/main/assets'
$pin='350E152C2A4A506DEE25A2374769A049C5AF1A74B6AC88BADDAE514DDB0B4A30'
$certPath=Join-Path $base "$assets/traditional/epiphanyovo-1.cer"
if ((Get-FileHash $certPath).Hash -cne $pin) { throw 'Certificate fingerprint mismatch' }
$cert=[System.Security.Cryptography.X509Certificates.X509Certificate2]::new($certPath)
$sha=[System.Security.Cryptography.HashAlgorithmName]::SHA256
$pad=[System.Security.Cryptography.RSASignaturePadding]::Pkcs1
$modules=[ordered]@{
    battle=@('TugArena','TugDialog','TugRound','PhoneLink','InviteQr','MainActivity')
    script=@('ScriptEditor','MainActivity')
}
$scope=@{
    battle='安卓联机拔河的对局、角色动画、邀请、通信及界面集成。'
    script='安卓剧本模式的阶段编辑、波形预览、播放和控制台集成。'
}
foreach($module in $modules.Keys) {
    $folder=Join-Path $base "$assets/$module"
    $manifest=Join-Path $folder 'provenance.json'
    $signature=Join-Path $folder 'provenance.sig'
    $hashes=[ordered]@{}
    foreach($name in $modules[$module]) {
        $path="android/app/src/main/java/com/bobobei/capture/$name.kt"
        $file=Join-Path $base $path
        $hashes[$path]=(Get-FileHash $file -Algorithm SHA256).Hash
    }
    if($Sign) {
        $personal=Get-Item "Cert:\CurrentUser\My\$($cert.Thumbprint)"
        if($personal.GetCertHashString('SHA256') -cne $pin) { throw 'Local certificate mismatch' }
        $data=[ordered]@{
            schema=1; project='https://github.com/epiphanyovo-1/bobobei-console'
            version='1.4.1'; author='epiphanyovo-1'; module="android-$module"
            scope=$scope[$module]+'使用 AI 辅助开发。共享文件仅用于核验集成版本，不对无关功能、第三方库或用户内容主张署名。'
            certificateSha256=$pin; signature='RSA-3072 PKCS#1 v1.5 SHA-256'
            notice='个人自签名，本机时间，无第三方时间戳。'
            localClockUtc=[DateTime]::UtcNow.ToString('o'); sha256=$hashes
        }
        $bytes=[Text.Encoding]::UTF8.GetBytes(($data | ConvertTo-Json -Depth 8).Replace([string][char]13,'')+[char]10)
        $key=[System.Security.Cryptography.X509Certificates.RSACertificateExtensions]::GetRSAPrivateKey($personal)
        try { $sig=$key.SignData($bytes,$sha,$pad) } finally { $key.Dispose() }
        [void][IO.Directory]::CreateDirectory($folder)
        [IO.File]::WriteAllBytes($manifest,$bytes)
        [IO.File]::WriteAllBytes($signature,$sig)
    }
    $pub=[System.Security.Cryptography.X509Certificates.RSACertificateExtensions]::GetRSAPublicKey($cert)
    try {
        $bytes=[IO.File]::ReadAllBytes($manifest)
        if(!$pub.VerifyData($bytes,[IO.File]::ReadAllBytes($signature),$sha,$pad)){ throw "Invalid signature: $module" }
    } finally { $pub.Dispose() }
    $signed=[Text.Encoding]::UTF8.GetString($bytes) | ConvertFrom-Json -AsHashtable
    if($signed.author -cne 'epiphanyovo-1' -or $signed.module -cne "android-$module" -or $signed.version -cne '1.4.1' -or $signed.certificateSha256 -cne $pin -or $signed.sha256.Count -ne $hashes.Count){throw 'Invalid manifest'}
    foreach($path in $hashes.Keys) {
        if($signed.sha256[$path] -cne $hashes[$path]) { throw "File mismatch: $path" }
    }
    "Verified epiphanyovo-1 / $module / $($hashes.Count) files"
}

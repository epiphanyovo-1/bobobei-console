#Requires -Version 7.0
# Run without arguments to verify. -Sign is for the local author only.
param([switch]$Sign, [switch]$Audio, [string]$Root = (Join-Path $PSScriptRoot '..'))
$ErrorActionPreference = 'Stop'
$rootPath = (Resolve-Path $Root).Path
$assets = Join-Path $rootPath 'android/app/src/main/assets/traditional'
$certFile = Join-Path $assets 'epiphanyovo-1.cer'
if ($Audio) { $assets = Join-Path $rootPath 'android/app/src/main/assets/audio' }
$manifest = Join-Path $assets 'provenance.json'
$signature = Join-Path $assets 'provenance.sig'
$pin = '350E152C2A4A506DEE25A2374769A049C5AF1A74B6AC88BADDAE514DDB0B4A30'
if ((Get-FileHash $certFile -Algorithm SHA256).Hash -ne $pin) { throw 'Certificate fingerprint mismatch' }
$cert = [System.Security.Cryptography.X509Certificates.X509Certificate2]::new($certFile)
$sha = [System.Security.Cryptography.HashAlgorithmName]::SHA256
$pad = [System.Security.Cryptography.RSASignaturePadding]::Pkcs1
$files = @('android/app/src/main/assets/traditional/modes.json')
$names = 'TraditionalModeEngine','TraditionalConfig','WaveEditor','WavePreset','PresetWaveView'
if ($Audio) {
    $files = @()
    $names = 'AudioProcessor','AudioCaptureService','CaptureConfig','CapturePermissionActivity','OverlayController'
}
foreach ($name in $names) {
    $files += "android/app/src/main/java/com/bobobei/capture/$name.kt"
}
$hashes = [ordered]@{}
foreach ($file in $files) {
    $hashes[$file] = (Get-FileHash (Join-Path $rootPath $file) -Algorithm SHA256).Hash
}
if ($Sign) {
    $personal = Get-Item "Cert:\CurrentUser\My\$($cert.Thumbprint)"
    if ($personal.GetCertHashString('SHA256') -ne $pin) { throw 'Local certificate mismatch' }
    $data = Get-Content $manifest -Raw -Encoding UTF8 | ConvertFrom-Json -AsHashtable
    $data['sha256'] = $hashes
    $data['localClockUtc'] = [DateTime]::UtcNow.ToString('o')
    $bytes = [Text.Encoding]::UTF8.GetBytes(($data | ConvertTo-Json -Depth 12).Replace([string][char]13,'') + [char]10)
    $key = [System.Security.Cryptography.X509Certificates.RSACertificateExtensions]::GetRSAPrivateKey($personal)
    try { $sig = $key.SignData($bytes, $sha, $pad) } finally { $key.Dispose() }
    [IO.File]::WriteAllBytes($manifest, $bytes)
    [IO.File]::WriteAllBytes($signature, $sig)
}
$pub = [System.Security.Cryptography.X509Certificates.RSACertificateExtensions]::GetRSAPublicKey($cert)
try {
    if (!$pub.VerifyData([IO.File]::ReadAllBytes($manifest),[IO.File]::ReadAllBytes($signature),$sha,$pad)) {
        throw 'Manifest signature mismatch'
    }
} finally { $pub.Dispose() }
$signed = Get-Content $manifest -Raw -Encoding UTF8 | ConvertFrom-Json -AsHashtable
if ($signed.certificateSha256 -ne $pin -or $signed.sha256.Count -ne $files.Count) { throw 'Invalid manifest' }
foreach ($file in $files) {
    if ($signed.sha256[$file] -ne $hashes[$file]) { throw "File mismatch: $file" }
}
"Verified epiphanyovo-1 signature and $($files.Count) files. SHA256: $pin"

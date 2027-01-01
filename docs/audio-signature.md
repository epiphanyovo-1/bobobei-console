# 安卓声控署名

epiphanyovo-1 的声控实现署名覆盖五个 Kotlin 文件。范围和文件摘要见 [签名清单](../android/app/src/main/assets/audio/provenance.json)。许可保持 MIT。

在解压目录或项目根目录用 PowerShell 7 运行 `pwsh -File scripts/audio-signature.ps1` 验证。源码变动后仅由作者核对范围和版本，再在持有私钥的电脑运行 `pwsh -File scripts/audio-signature.ps1 -Sign`。

与预设模块共用公开证书。SHA-256 指纹为 `350E152C2A4A506DEE25A2374769A049C5AF1A74B6AC88BADDAE514DDB0B4A30`，请与独立可信渠道公布的指纹核对。自签名不能单独证明身份或首创，时间来自本机。

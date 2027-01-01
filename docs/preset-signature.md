# Android 预设署名

署名为 epiphanyovo-1。内置波形的参考来源、适配范围和文件摘要见 [来源清单](../android/app/src/main/assets/traditional/provenance.json)。项目的 MIT 许可不变。

在项目根目录使用 PowerShell 7 验证签名与六个文件的 SHA-256。

```powershell
pwsh -File scripts/preset-signature.ps1
```

公开证书的 SHA-256 指纹为 `350E152C2A4A506DEE25A2374769A049C5AF1A74B6AC88BADDAE514DDB0B4A30`。核验身份时需和独立可信渠道公布的指纹比对。自签名不代表 GitHub 账户认证，也不能单独证明首创。时间取自签署电脑。

修改签名覆盖的文件后，先核对清单中的来源、版本和署名范围，再由作者在持有对应私钥的 Windows 用户下执行 `pwsh -File scripts/preset-signature.ps1 -Sign`。脚本默认只验证。私钥不随代码、APK 或证书分发。请在重装系统前安排签名密钥轮换，保留旧公钥与签名记录。

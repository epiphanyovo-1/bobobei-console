# 联机对战与剧本模式的个人签名

Android v1.4.1 使用 epiphanyovo-1 的个人证书分别签署两份源码清单。应用安装签名仍为原 Android debug 签名。清单及签名也随 APK 放在 assets/battle 与 assets/script 目录。

| 模块 | 核验范围 |
| --- | --- |
| 联机对战 | TugArena、TugDialog、TugRound、PhoneLink、InviteQr、MainActivity |
| 剧本模式 | ScriptEditor、MainActivity |

MainActivity 用于核对两个功能的集成版本。签名范围不含第三方库、无关功能和用户内容。项目许可证保持不变。

## 离线验证

解压 v1.4.1 验签包或检出对应标签，在根目录用 PowerShell 7 运行以下命令。

```powershell
pwsh -File scripts/feature-signature.ps1
```

脚本校验公开证书指纹、两份 RSA 签名及清单内每个文件的 SHA-256。两行 Verified 表示通过。请保留源码的 LF 换行。公开证书位于 android/app/src/main/assets/traditional/epiphanyovo-1.cer。

证书 SHA-256 为 `350E152C2A4A506DEE25A2374769A049C5AF1A74B6AC88BADDAE514DDB0B4A30`。本证书为个人自签名，使用本机时间，无可信时间戳。验签证明签署密钥与内容的一致性，不能独立证明 GitHub 身份、原创归属或创作时间。声控与预设的历史签名仅对应 v1.3.1 清单，请在该标签下核验。

# v6.19.0-firsthint APK 分卷（跨会话交付用）

整包 `LumetroLauncher3-v6.19.0-firsthint-20261217.apk`（约 181MB，超 GitHub 单文件 100MB 限制）拆成 11 片，每片约 18MB。

## 合并（在能推分享卡的会话里执行）
```
cat apk-v6.19/v619.part.* > LumetroLauncher3-v6.19.0-firsthint-20261217.apk
md5sum LumetroLauncher3-v6.19.0-firsthint-20261217.apk
```
**期望 MD5：`469d25ae1c49c81952d9175af1d6e20c`**（逐字节一致才算完整）

合并后校验 MD5 一致即为完整 APK，再用 `mcp__workbuddy_device__mobile_share_files` 推送：
- paths: 合并出的 APK 绝对路径
- title: LumetroLauncher3 v6.19.0-firsthint
- text: v6.19：从二轮开始——本机真实包名(appHint)前移到主编排首轮，打开蓝心小V直接 com.vivo.ai.copilot，不再猜错。5块缓存红线不变、token净降。签名与旧版一致，可直接覆盖安装。

注意：本分支只用于 APK 跨会话桥接，不要合并进 main。

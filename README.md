# BountyBoard 通緝懸賞

EVIL RAID 抄家伺服器自製插件。玩家懸賞其他玩家，擊殺被通緝者領取賞金，並推送 Discord 通緝令。

## 功能
- `/bounty set <玩家> <金額>`（別名 `/wanted`）懸賞，扣 Vault 經濟
- `/bounty list`、`/bounty top` 查看通緝名單
- 被通緝者被玩家擊殺，賞金發給擊殺者（可設稅率）
- Discord Webhook Embed 公告：紅色通緝令／金色賞金領取，含玩家頭像
- 防護：金額上下限、冷卻、經濟異常不扣款、領賞失敗保留賞金

## 設定
`config.yml`：`discord-webhook-url`、`min-amount`、`max-amount`、`tax-rate`、`set-cooldown-seconds`

## 需求
Paper/Purpur、Vault、經濟插件。作者 tsukieru。

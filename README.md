# PLGChatImage

Purpur / Paper 26.3 零 Mod 聊天图片 & GIF 动图真彩悬浮预览插件（`Display.Billboard.CENTER` 多层无缝 `TextDisplay`，始终面向查看玩家）。

## 安装
下载 Release 中的 `PLGChatImage-1.1.3.jar` 放入服务端 `plugins/`，重启即可（需 Java 25）。

## 指令
- `/plgimg broadcast <发送者> <图片URL> [文字]` — 广播带预览按钮的图片/动图消息（控制台 / OP）
- `/plgimg view <编号> [1]` — 查看高清悬浮预览（加 `1` 为紧凑尺寸），始终面向玩家视角，支持 GIF 动图播放，下蹲 / 走开 / 自动超时关闭
- `/plgimg show <图片URL> [1]` — 直接预览指定静态图或 GIF 动图（OP）
- `/plgimg close` — 关闭当前预览

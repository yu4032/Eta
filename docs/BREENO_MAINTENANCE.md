# 小布接管维护分支

`maintenance/breeno` 基于官方 `33be0314`，不恢复超级小爱对话接管。`archive/breeno-base` 保存旧实现和设备上的电源键 AIChat 修改。

在 LSPosed 为 Eta 勾选小布助手（`com.heytap.speechassist`），重启小布进程；在 Eta 配置可用模型。在小布 AIChat 输入 `/agent 你好` 测试。默认只有 `/agent ` 前缀触发接管；普通请求留给小布。电源键打开 AIChat 和对话接管是独立路径。

小布通过单独的 `BreenoRuntimeBridgeService` 发起模型对话；服务按 Binder 发送 UID、系统包身份及已核验的 HeyTap 证书授权。模型和凭据由 Eta 进程解析；终端、设备、浏览器等工具和主 Runtime 的运行/结果均不开放。当前不恢复退出进程后的结果，也不支持远程图片 URL；本地图片以文件描述符传递。其他机型的小布签名和 hook 目标需要分别验证。

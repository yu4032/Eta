# 小布接管维护分支

`maintenance/breeno` 以官方 `33be0314` 为基线，保留上游其它更新；不恢复超级小爱对话接管。`archive/breeno-base` 基于 `25c6319`，含旧版接管和设备上的电源键 AIChat 修改，供对照及回退。

当前是移植中的检查点。电源键 AIChat 启动与对话接管是两条路径。旧小布 hook 已移植到新源码树，但 `BREENO_RUNTIME_BRIDGE_READY` 保持关闭，避免拦截后无法交给 Eta。主 `AgentRuntimeService` 仍不导出。后续应单独实现验证小布调用身份、隔离运行和结果的传输端点，再接通并测试；不要直接放开现有 Runtime 服务。

验证顺序：编译与单测 → 电源键启动及失败回退 → 小布对话、取消和结果回传 → 验证外部应用无法访问 Eta 的运行和结果。

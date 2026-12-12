# Tasks

## 1. 字段可见性

- [x] 1.1 将 `mPool`、`mIdleSeconds` 声明为 `volatile`，并确认每个读取点在方法开头只取一次本地引用；验证：`WebSocketChannelPoolManagerTest`、`ConnectionPoolIntegrationTest` 通过

## 2. 集成校验

- [x] 2.1 运行 `./gradlew build`，确认全量测试通过；验证：构建成功
- [x] 2.2 确认 `openspec validate fix-pool-field-visibility` 通过；验证：校验命令无错误

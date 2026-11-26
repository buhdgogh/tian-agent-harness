# 项目编码约束

按用户指定的 `xfg-ddd-skills` 编码约束维护代码，优先阅读该技能的领域设计、设计模式、端口适配器和命名参考。

- 保持现有六个 Maven 模块。责任链、策略、决策树归属具体业务域，不为设计模式新增模块。
- Domain 定义业务服务接口及 `adapter/port`、`adapter/repository`；Infrastructure 在对应适配器包实现接口。
- 领域服务按能力分包；责任链采用独立 `filter` 节点和 `factory` 组装，决策树采用独立 `node` 和 `factory`，复用 Wrench 框架。
- 命令实体放 `model/entity` 并以 `CommandEntity` 结尾，值对象放 `model/valobj` 并以 `VO` 结尾；调用接口使用领域模型，不把模型请求或数据库操作堆入业务节点。
- Domain 不直接依赖 DAO、Redis、HTTP/RPC 客户端或 Infrastructure 实现。远程调用沿 `adapter/port → gateway`；持久化沿 `adapter/repository → dao/redis`。禁止新增 `persistent` 包。
- 简单逻辑保持简单，优先复用现有服务；历史代码按实际修改范围逐步整理，保留对外协议和行为。
- 控制代码与文件数量：同一外部能力的适配器和网关可共用实现；单一调用方的短辅助逻辑优先用私有方法，相同结构的结果直接复用，避免纯转发类和重复模型。兼容重载集中处理默认参数，不重复实现业务流程。
- 用户明确排除技能的环境规范：沿用当前 Java、Maven、数据库、Docker、端口和部署配置，不套用技能的环境模板。

校验采用项目要求的 Java 21、现有 Maven 测试及打包流程。

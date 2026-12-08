# AI-Maid-MCP

一个 Minecraft Forge 1.20.1 的本地 MCP 桥接模组：让 AI 客户端读取游戏状态、下达指令，由女仆或其他实体在游戏内执行建造、采集、运输等任务。

A local MCP bridge pattern for game AI, with a Minecraft Forge 1.20.1 reference implementation.

它不截屏、不模拟键鼠，而是通过游戏内 Mod API 执行操作。

> 当前状态：Minecraft 参考实现 / reference implementation。主要面向单机测试，不是生产级服务端插件。

## 项目定位

**这不是“装上去就能控制所有游戏”的通用成品。** 当前代码只完成了 Minecraft Forge 1.20.1 的适配；它的价值在于验证了一条可复用的路径：

`游戏内 Mod / 脚本 / 调试接口 → 本地 MCP Server → AI 客户端`

- **已实现并验证：** Minecraft 1.20.1 + Forge + Touhou Little Maid。
- **可直接复用：** MCP Server、JSON-RPC、`tools/list` / `tools/call`、任务队列、状态查询、取消 / 恢复、本地端口与安全边界。
- **需要按游戏替换：** 游戏状态读取、动作执行、实体 / 场景模型、工具的具体实现。
- **暂不适配：** 纯实时竞技、反作弊严格的联机游戏，以及只能读屏、没有任何脚本或调试接口的游戏。

## 接入其他游戏

只要游戏提供可调用的 Mod API、脚本 API、控制台或远程调试接口，就可以套用同一套结构：

```text
游戏适配层 (GameAdapter)
        ↓
本地 MCP Server（复用）
        ↓
AI 客户端（任意支持 MCP 的客户端）
```

### 三层职责

| 层 | 职责 | 复用方式 |
|---|---|---|
| 协议层 | MCP Server、JSON-RPC、工具注册与调用 | 直接复用 |
| 适配层 | 读取游戏状态、执行游戏动作 | 每个游戏单独实现 |
| 客户端层 | 对话、记忆、人设、任务规划 | 任意 MCP 客户端 |

### 最小适配清单

1. **能读状态**：玩家 / 单位、地图或场景、背包、任务、实体列表，至少能序列化成 JSON。
2. **能执行动作**：移动、采集、建造、交互、合成等，必须通过游戏 API 完成，而不是模拟键鼠。
3. **能暂停或回滚**：单机游戏最好能暂停；不能暂停时，至少要有失败中止和存档备份。
4. **能限制权限**：只监听 `127.0.0.1`，只开放必要工具，危险动作需要显式确认。
5. **能验收结果**：执行后能重新读取状态，确认动作真的完成，而不是只返回“成功”。

### 建议的适配接口

当前项目还没有抽出独立的 `GameAdapter` 接口，下面是建议的抽象方向：

```java
public interface GameAdapter {
    JsonObject getGameState();
    List<McpTool> getTools();
    JsonObject execute(String toolName, JsonObject args);
}
```

Minecraft 版的 `MaidBridge`、`ClearAreaTask` 属于这个适配层的参考实现，不是通用核心。

### 工具命名建议

- **跨游戏通用工具**：`get_game_state`、`get_task_status`、`queue_task`、`cancel_task`、`resume_task`。
- **游戏专用工具**：`scan_blocks`、`mine_tunnel`、`build_house` 等，保留在对应游戏的适配层。
- 不要把 Minecraft 的方块语义硬塞进通用层；其他游戏更适合 `get_scene`、`list_entities`、`execute_action` 这类抽象。

### 可以参考的游戏类型

- Minecraft：Forge / Fabric + Mod API（本仓库已实现）
- 星露谷：SMAPI
- 环世界：Mod + 游戏内 API
- Factorio：Lua / 控制台 / 远程接口

这些游戏理论上都能套用同一模式，但**当前仓库没有实现它们**，需要各自单独做适配。实时动作游戏、反作弊联机游戏不适合。

### 路线图

- [x] Minecraft Forge 1.20.1 参考实现
- [ ] 抽出 `mcp-core`：MCP Server + 工具注册 + 任务队列
- [ ] 提供 `game-adapter-template`
- [ ] 收集其他游戏的社区适配

## 它能做什么

- 读取玩家、世界、方块、女仆和任务状态
- 让 AI 客户端通过 MCP 调用工具，执行挖矿、砍树、平整、填方、建造
- 支持木屋、石砖屋、蓝图复刻、两点搭桥、自动备料建房
- 支持任务队列、退出续建、缺料重试
- 提供只读的 `scan_blocks` 字符地图，方便验收建筑

## 环境要求

- Minecraft 1.20.1
- Forge 47.4.10+
- Java 17
- Touhou Little Maid（车万女仆）1.5.3+
- 仅建议单机使用；联机 / 反作弊服务器不要使用

## 构建

本仓库**不包含** Touhou Little Maid 的 jar，避免分发第三方模组。

1. 自行下载 `touhoulittlemaid-1.5.3-forge+mc1.20.1.jar`
2. 放到 `libs/` 目录
3. 运行：

```bat
gradlew.bat build
```

产物：

```text
build\libs\maidmcp-0.1.0.jar
```

把 jar 复制到：

```text
.minecraft\versions\<你的整合包>\mods\
```

同时确认 `mods` 里已有：

- `touhoulittlemaid-1.5.3-forge+mc1.20.1.jar`
- `geckolib`（按女仆模组要求）
- 其他女仆模组的前置

## 使用

启动世界后，模组会在本机启动：

```text
http://127.0.0.1:18081/mcp
```

MCP 客户端配置示例（不同客户端字段名可能不同）：

```json
{
  "mcpServers": {
    "maidmcp": {
      "type": "http",
      "url": "http://127.0.0.1:18081/mcp"
    }
  }
}
```

也可以直接用附带脚本测试：

```powershell
.\examples\client\mc.ps1 -Tool get_game_state -Args '{}'
```

## 工具列表

| 分类 | 工具 |
|---|---|
| 状态 / 扫描 | `get_game_state` `scan_blocks` `scan_ores` `analyze_ground` `analyze_trees` `suggest_site` |
| 建造 | `build_house` `build_shelter` `build_plan` `build_bridge` `auto_build` |
| 地形 / 采集 | `clear_area` `fill_area` `level_area` `chop_trees` `mine_tunnel` |
| 物流 / 合成 | `store_items` `craft_item` `give_items` |
| 任务 / 女仆 | `queue_task` `get_task_status` `cancel_task` `resume_task` `maid_command` |

`give_items` 是测试供料工具，正式生存请自行移除或禁用。

## 安全与限制

- MCP 服务只监听 `127.0.0.1`，没有鉴权；**不要暴露到局域网或公网**。
- 工具会直接修改世界方块，使用前备份存档。
- 测试用无敌 / 传送 / 供料逻辑只适合单机；联机或公开服可能被判作弊。
- 实时动作游戏不适合这种“模型往返”控制；本项目面向沙盒 / 模拟 / 可暂停场景。
- 蓝图对楼梯、门朝向、床、告示牌 NBT 等复杂方块状态的旋转支持仍需更多实测。

## 项目结构

```text
src/main/java/com/aerin/maidmcp/
├─ McpServer.java        # 可复用：MCP HTTP / JSON-RPC
├─ McpTools.java         # 可复用/参考：工具 schema 与分发
├─ SchematicLoader.java  # MC 适配：.litematic / .schem 解析
├─ ClearAreaTask.java    # MC 参考实现：任务与建造（较大）
├─ Crafting.java         # MC 适配：合成
├─ ChestLogistics.java   # MC 适配：容器物流
├─ MaidBridge.java       # MC 适配：女仆 API
├─ MaidCommands.java     # MC 适配：女仆指令
└─ MaidMcpMod.java       # Forge 入口
```

`McpServer`、`McpTools` 和任务队列是通用部分；`MaidBridge`、`ClearAreaTask` 是 Minecraft 适配和参考实现。`ClearAreaTask.java` 目前是单文件大实现，尚未拆成稳定 API，欢迎重构。

## 文档

- [架构说明](docs/architecture.md)
- [快速开始](docs/quickstart.md)
- [工具说明](docs/tools.md)
- [上传到 GitHub](docs/github-upload.md)

## 许可证

本项目原创代码使用 MIT License，见 [LICENSE](LICENSE)。

Forge MDK 相关文件遵循其 LGPL-2.1 许可，见 [third_party/FORGE-LICENSE.txt](third_party/FORGE-LICENSE.txt)。

Touhou Little Maid 是独立第三方模组，本仓库不分发其 jar，版权归原作者所有。

Minecraft 是 Mojang / Microsoft 的商标；本项目与 Mojang、Forge、Touhou Little Maid 官方无隶属关系。

## 致谢

- Minecraft Forge MDK
- Touhou Little Maid
- 所有提交 issue / PR / 实测反馈的玩家

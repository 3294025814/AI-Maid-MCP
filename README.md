# AI-Maid-MCP

一个 Minecraft Forge 1.20.1 的本地 MCP 桥接模组：让 AI 客户端读取游戏状态、下达指令，由女仆或其他实体在游戏内执行建造、采集、运输等任务。

它不截屏、不模拟键鼠，而是通过游戏内 Mod API 执行操作。

> 当前状态：参考实现 / reference implementation。主要面向单机测试，不是生产级服务端插件。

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
├─ McpServer.java        # MCP HTTP / JSON-RPC
├─ McpTools.java         # 工具 schema 与分发
├─ SchematicLoader.java  # .litematic / .schem 解析
├─ ClearAreaTask.java    # 任务与建造实现（较大，参考实现）
├─ Crafting.java         # 合成
├─ ChestLogistics.java   # 容器物流
├─ MaidBridge.java       # 女仆 API 适配
├─ MaidCommands.java     # 女仆指令
└─ MaidMcpMod.java       # Forge 入口
```

`ClearAreaTask.java` 目前是单文件大实现，尚未拆分为稳定 API；欢迎后续重构。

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

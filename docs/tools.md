# 工具说明

所有工具通过 `POST /mcp` 的 `tools/call` 调用。返回内容以文本为主，适合直接交给模型阅读。

## 状态与扫描

| 工具 | 作用 |
|---|---|
| `get_game_state` | 玩家位置、维度、时间、生命、饥饿、附近实体概览 |
| `scan_blocks` | 盒选范围内的方块统计 + 逐层字符地图（只读） |
| `scan_ores` | 扫描附近矿脉/矿点（只读） |
| `analyze_ground` | 分析地面平整度、可建造性 |
| `analyze_trees` | 统计附近树木和可砍原木 |
| `suggest_site` | 根据地形给出建议建造点 |

`scan_blocks` 参数：`x1/y1/z1` 到 `x2/y2/z2`，可选 `detail`。体积上限约 20000；宽深超过 48 会自动关闭逐层细节。

## 建造

| 工具 | 作用 |
|---|---|
| `build_house` | 快速生成基础房屋 |
| `build_shelter` | 木屋/石砖屋，支持 `mode=maid/fast`、材料统计、缺料暂停 |
| `build_plan` | 读取 `.litematic` / `.schem`，逐块复刻；支持旋转、清表、缺料策略 |
| `build_bridge` | 两点之间铺走道，可带护栏和桥墩 |
| `auto_build` | 看库存 → 缺料砍树 → 合成 → 女仆建房 → 余料入箱 |

`build_plan` 的 `file` 可以是世界目录下的相对路径，也可以是绝对路径。示例：

```text
blueprints/test_hut.schem
```

`build_bridge` 会先生成临时 `.schem`，再复用蓝图建造流程。

## 地形与采集

| 工具 | 作用 |
|---|---|
| `clear_area` | 清除盒选范围内的方块 |
| `fill_area` | 填充区域 |
| `level_area` | 平整地面 |
| `chop_trees` | 砍树并收集原木 |
| `mine_tunnel` | 挖隧道/矿道 |

## 物流与合成

| 工具 | 作用 |
|---|---|
| `store_items` | 把物品存入附近容器 |
| `craft_item` | 按配方合成；支持从女仆背包取料、产物塞回女仆 |
| `give_items` | 测试供料；正式生存请禁用或移除 |

`craft_item` 与女仆背包相关的参数：`fromMaids`（默认 `false`，从附近女仆背包取料）、`toMaid`（默认 `false`，产物优先塞回女仆背包）、`maidRadius`（默认 `24`，最大 `32`）。`source` 继续控制玩家背包/箱子来源，这三个参数可以同时启用。

## 任务与女仆

| 工具 | 作用 |
|---|---|
| `queue_task` | 把多个任务排成队列 |
| `get_task_status` | 查询当前任务/队列进度 |
| `cancel_task` | 取消任务 |
| `resume_task` | 继续上次未完成任务 |
| `maid_command` | 直接给女仆下指令 |

## 任务持久化

任务状态保存在世界目录：

```text
maidmcp_task.json
maidmcp_queue.json
```

退出重进后，部分任务会尝试恢复；蓝图任务支持续建。正式使用前建议先小范围测试。

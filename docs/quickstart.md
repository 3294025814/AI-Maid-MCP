# 快速开始

## 1. 准备环境

- Minecraft 1.20.1 + Forge 47.4.10+
- Java 17
- Git（可选，用于克隆仓库）
- 一个支持 MCP 的 AI 客户端

## 2. 下载依赖

从 Touhou Little Maid 的官方发布页下载：

```text
touhoulittlemaid-1.5.3-forge+mc1.20.1.jar
```

放到项目根目录的 `libs/` 下。

本仓库不分发这个 jar；没有它，Gradle 会找不到 `touhoulittlemaid` 依赖。

## 3. 构建

Windows：

```bat
gradlew.bat build
```

如果 `JAVA_HOME` 没指向 Java 17，先设置：

```bat
set JAVA_HOME=C:\Path\To\Java17
```

产物：

```text
build\libs\maidmcp-0.1.0.jar
```

## 4. 安装

把 `maidmcp-0.1.0.jar` 复制到整合包的 `mods/`，并确认同一目录已有：

- `touhoulittlemaid-1.5.3-forge+mc1.20.1.jar`
- 女仆模组要求的前置（如 GeckoLib）

启动游戏，进入一个单人世界。

日志里出现类似：

```text
[maidmcp] MCP server started on 127.0.0.1:18081
```

## 5. 连接 MCP

服务地址：

```text
http://127.0.0.1:18081/mcp
```

客户端配置示例：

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

不同客户端对 HTTP / Streamable HTTP 的字段名可能不同，按你的客户端文档调整。

## 6. 先用只读工具验证

```powershell
.\examples\client\mc.ps1 -Tool get_game_state -Args '{}'
.\examples\client\mc.ps1 -Tool scan_blocks -Args '{"x1":0,"y1":60,"z1":0,"x2":16,"y2":80,"z2":16,"detail":true}'
```

能返回文本，说明链路通了。

## 7. 再试建造

```powershell
.\examples\client\mc.ps1 -Tool build_shelter -Args '{"centerX":0,"centerZ":0,"size":5,"tier":"wood","mode":"maid"}'
```

首次测试建议：

- 备份存档
- 在超平坦或空地测试
- 先 `size=3` 或 `size=5`
- 确认附近有女仆，且女仆不在建房范围内

## 常见问题

**Gradle 找不到 touhoulittlemaid**

检查 `libs/` 里是否有正确版本的 jar，文件名是否一致。

**游戏里没有 18081 端口**

看 `logs/latest.log` 是否有 `[maidmcp]` 报错；确认 Forge 版本和 Java 17。

**AI 客户端连不上**

先确认游戏已进入世界（服务在世界启动时才启动），再用 `curl` 或 `mc.ps1` 测试。

**建筑缺料**

先用 `give_items` 供料测试；正式生存用 `auto_build` 或 `build_plan` 的材料统计。

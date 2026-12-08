# 示例

## MCP 调用脚本

`client/mc.ps1` 是一个最小的 PowerShell 客户端：

```powershell
.\client\mc.ps1 -Tool get_game_state -Args '{}'
```

参数：

- `-Tool`：工具名
- `-Args`：JSON 字符串，默认 `{}`
- `-Port`：MCP 端口，默认 `18081`

脚本只依赖 PowerShell 自带的 `Invoke-WebRequest`，不需要安装额外库。

## 测试蓝图

`blueprints/test_hut.schem` 是一个 5×5×4 的小木屋测试蓝图，用来验证 `build_plan`：

```powershell
.\client\mc.ps1 -Tool build_plan -Args '{"file":"blueprints/test_hut.schem","centerX":72,"centerZ":-72,"mode":"fast","allowMissing":true}'
```

坐标改成你世界里的空地。

## 生成测试蓝图

`make_test_schem.py` 用 Python 生成一个最小 `.schem` 文件；需要 Python 3。

```bat
python make_test_schem.py
```

输出默认写到当前目录的 `test_hut.schem`，可以复制到世界目录的 `blueprints/`。

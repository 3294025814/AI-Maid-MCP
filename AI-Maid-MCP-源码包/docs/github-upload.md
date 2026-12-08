# 上传到 GitHub

推荐用 **GitHub Desktop**，不用记命令。想用命令行就看后面的 CLI 版。

## 先检查

解压后的目录里不应该有：

- `libs/*.jar`（第三方女仆模组）
- `build/`
- `.gradle/`
- 个人绝对路径、API key、语音服务配置

本源码包已经排除了这些；如果你自己又放进去，提交前删掉。

## 方式 A：GitHub Desktop（推荐）

1. 安装 GitHub Desktop，登录你的 GitHub 账号。
2. 菜单 `File` → `Add local repository...`。
3. 选择解压后的 `AI-Maid-MCP-开源包` 文件夹。
4. 如果提示“not a Git repository”，点 `create a repository`。
5. 填写：
   - Name：`AI-Maid-MCP`
   - Description：`Local MCP bridge for Minecraft Forge 1.20.1`
   - 勾选 `Initialize this repository with a README` **不要勾**（我们已经有 README）
   - License：选 `MIT License`
6. 点 `Create repository`。
7. 左下角 Summary 填 `Initial open-source release`，点 `Commit to main`。
8. 右上角点 `Publish repository`。
9. 如果要公开，**取消勾选** `Keep this code private`，选择你的账号，点 `Publish repository`。
10. 发布成功后点 `View on GitHub`，检查 README、LICENSE、docs 是否正常显示。

## 方式 B：Git 命令行

1. 安装 Git for Windows（自带 Git Credential Manager）。
2. 设置身份：

```bat
git config --global user.name "你的名字"
git config --global user.email "你的邮箱"
```

3. 进入解压目录：

```bat
cd /d D:\path\to\AI-Maid-MCP-开源包
```

4. 初始化并提交：

```bat
git init -b main
git add .
git commit -m "Initial open-source release"
```

5. 在 GitHub 网页上新建仓库：
   - 名字：`AI-Maid-MCP`
   - 可见性：Public
   - **不要**勾选 “Add a README file”
   - **不要**勾选 “Add .gitignore” / “Choose a license”（本地已有）
6. 关联远程仓库并推送：

```bat
git remote add origin https://github.com/<你的用户名>/AI-Maid-MCP.git
git push -u origin main
```

第一次推送会弹浏览器登录，按提示授权即可。

如果推送被拒绝，通常是因为远程仓库初始化了 README：

```bat
git pull --rebase origin main
git push -u origin main
```

## 上传之后

1. 在仓库页点 `Settings` → `Topics`，加：
   `minecraft` `forge` `mcp` `ai` `touhou-little-maid`
2. 点 `Releases` → `Draft a new release`：
   - Tag：`v0.1.0`
   - Title：`v0.1.0`
   - 附件：`maidmcp-0.1.0.jar`
3. 如果要发 Modrinth / CurseForge：
   - 选择 Forge、1.20.1
   - 源码链接填 GitHub 仓库
   - 依赖填 Touhou Little Maid
   - **不要**上传女仆模组的 jar

## 常见问题

**GitHub Desktop 找不到“Publish repository”**

先确认已经 commit；没有 commit 时不会出现发布按钮。

**推上去发现少了 `.gitignore`**

GitHub Desktop 默认会显示隐藏文件；如果文件管理器看不到，用 `dir /a` 或 `Get-ChildItem -Force` 检查。

**不想现在公开**

第 9 步保持 `Keep this code private` 勾选，先推私有仓库；确认没问题后再到 GitHub 网页 `Settings` → `Change visibility` 改成 Public。

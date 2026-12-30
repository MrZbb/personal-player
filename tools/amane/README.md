# 在已有的 Mac mini 建库流程中补充资料

此目录配合本机已有的 Amane、Emby、OpenList 和只读媒体挂载使用。保留 Emby 的管理权限在 Mac 本机，仅通过原有 Emby 账号向客户端提供资料。没有新增网盘写入、影片下载或定时任务。

## 资料格式

- 既有社区评分及 `评分 · JavDB`、`评分 · DMM` 等标签标识主评分。其他站点的独立原分写入本地 NFO 的标签，例如 `评分 · DMM · 4.50/5`。订阅规则不读取该标签。
- 额外剧照存入本机电影目录的 `backdrop1.jpg` 等文件，由 Emby 扫描。只接受编号相符的 DMM 剧照地址，检查图片类型和大小并清理附带信息。缓存保存在 Amane 本机私有目录。重复同步跳过已有文件和内容相同的图片。
- 使用人物 ID 和名称核对 AVBASE 资料。生日、出生地和简介分别用 Emby 的 `PremiereDate`、`ProductionLocations` 和 `Overview`。别名和身高作为独立行保存在简介里。仅填空白字段，跳过锁定的记录，更新前在本机私有目录保存一份人物备份。

## 维护

本机已应用 [评分补丁](ratings.patch)，并将 [details.py](details.py) 部署到 `~/.local/share/yingliu-amane/`。脚本依赖该目录现有的 `sync.py`、`verify.py`、`amane_api.py` 和相邻 `yingliu-emby` 的本机建库工具，使用本机 Homebrew Python 及 ImageMagick。补丁只需在恢复旧版适配器时从 `~/.local/share/` 用 `patch -p1` 应用一次。运行 `/opt/homebrew/bin/python3 -IB tools/amane/test_details.py` 可在项目根目录离线检查适配器。

新片先通过原有流程入库，待 Amane 关联到相同的已有媒体文件后，在 Mac 上执行下列命令预览。只处理核验一致且未锁定的现有影片。

```sh
cd ~/.local/share/yingliu-amane
/opt/homebrew/bin/python3 -IB sync.py
/opt/homebrew/bin/python3 -IB details.py
```

使用 `sync.py --apply` 合并已核验的本地补充信息。等待 Emby 扫描完成后，用 `details.py --apply` 补充人物及剧照。仅想准备本机剧照缓存可用 `details.py --cache`。两条同步命令共用原有的建库锁。执行后在映流中刷新影片库即可。

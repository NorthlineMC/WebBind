# WebBind

NorthLine 北境线的 Minecraft 服务端插件，连接游戏角色与网站账号，支持背包同步、在线时长上报、即时抽奖和领奖。运行时需要兼容的 NorthLine 网站 API。

## 构建与安装

1. 使用 JDK 21 或更高版本和 Maven 3.9，在项目根目录执行 `mvn clean verify`。
2. 将 `target/WebBind.jar` 放入支持 Bukkit API 的服务端 `plugins` 目录。升级时先停服并替换旧版 JAR。
3. 首次启动后编辑 `plugins/WebBind/config.yml`。已有配置请对照 [默认配置](src/main/resources/config.yml) 补齐字段。
4. 在网站后台的服务器列表中复制本服的标识和密钥，分别填写 `server-id` 和 `api-key`。每台服使用独立密钥。不要提交实际配置。
5. 设置 `api-url`、`sync-url` 和 `session-url`。跨机器部署请使用可信的 HTTPS 域名并保留示例路径。重启游戏服后检查日志中的存档目录。

## 游戏命令

| 命令 | 用途 |
| --- | --- |
| `/wb help` | 显示命令帮助，支持 Tab 补全 |
| `/wb bind <验证码>` | 绑定网站角色 |
| `/wb sync` | 手动同步当前服务器背包 |
| `/wb prize roll` | 使用网站累计时长参与即时抽奖 |
| `/wb prize get <兑换码>` | 在目标服务器领取网站奖品 |
| `/wb reload` | 重载配置，需要 `webbind.reload` 权限，默认仅 OP |

## 运维注意事项

- 插件支持传统的 `playerdata` 和新版的 `players/data`。时长在退出后结算，未发送的会话保存在插件数据目录。
- 网站自定义奖励可通过服务端控制台执行指令，`{player}` 会被替换成领奖角色名。只连接可信网站，严格限制后台管理权限。本地 `rewards` 映射仅用于预设奖励。
- 修改服务器标识或同步周期后请重启服务端。

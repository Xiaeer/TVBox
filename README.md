# TVBox

面向 Android TV 的开源点播客户端，支持 Android 7.0 及以上版本。用遥控器浏览片库、跨源搜索、切换播放线路，或从上次停下的位置继续观看。

**公开版不内置片源。** 使用前请准备有权访问的 HTTPS JSON API 和对应的 [v2 规则](docs/source-rule-v2.md)。应用不解析 HTML 网页，也不加载外部 JAR 插件。

| 分类浏览 | 选集与切换线路 |
| :---: | :---: |
| [![用遥控器在分类标签和影片卡片之间移动焦点](docs/screenshots/library.png)](docs/screenshots/library.png) | [![详情页显示播放预览、线路标签、剧集和连播开关](docs/screenshots/detail.png)](docs/screenshots/detail.png) |

截图来自 Android TV 模拟器，使用虚构片单和演示封面。点击图片可查看原图。

## 快速开始

1. 用 Android Studio 打开仓库根目录，安装 Android SDK Platform 37，等待 Gradle 同步完成。
2. 选择 `app` 模块和 `debug` 变体，在 Android TV 模拟器或已授权的电视上点击 **Run**。如果电视已安装应用，可直接从下一步开始。
3. 打开 **设置 → 源管理 → 添加源**，粘贴完整的 v2 JSON 规则，确认添加并启用。
4. 返回首页选择分类，按确认键打开详情页。选择剧集或按「全屏播放」开始观看。

[示例 JSON](app/src/test/resources/parser/example_rule.json) 展示字段结构，`example.com` 不提供视频服务。接入自己的接口时，请同时核对请求路径、参数和响应字段映射。

## 遥控器操作

| 位置 | 操作 |
| --- | --- |
| 首页分类 | 左右切换分类，按下键进入片单。长按确认键或按菜单键打开分类菜单 |
| 搜索结果 | 长按影片卡片查看可切换的来源 |
| 详情页 | 选择线路或剧集，按确认键播放。切换线路时优先匹配同一集并保留进度 |
| 全屏播放 | 左键快退，右键快进，上下切换剧集，确认键暂停或继续，菜单键切换连播，返回键退出全屏 |
| 我的 | 查看最近观看和收藏。超过 10 部时可进入「查看全部」继续浏览 |

- 多源搜索会先显示已返回的结果，再按片名、年份和类型合并。单批搜索含排队最多等待 15 秒，详情补全另有 8 秒时限。
- 从详情页切到后台时，应用会停止播放并释放播放器。回到同一页面时会重新解析播放地址，保留播放位置和手动暂停状态。
- 在「设置」中可以切换主题，自定义背景、图标和名称，或配置网络代理。自定义壁纸上限为 16 MiB，读取或复制失败时会保留原设置。

## 数据源与播放

TVBox 使用 Kotlin 开发，界面采用 Android Views 和 Leanback Grid，播放使用 Media3，网络请求使用 OkHttp，封面使用 Coil。应用通过 Room 将规则、收藏和进度保存在设备上。

| 接口需求 | v2 规则支持 |
| --- | --- |
| POST 接口需要数字、布尔值、数组或嵌套对象 | [强类型请求体与空值处理](docs/source-rule-v2.md#post-json-请求体) |
| 接口返回的数据需要先转换再读取字段 | [响应预处理](docs/source-rule-v2.md#响应预处理) |
| 详情只有剧集 ID，播放地址短期有效 | [播放时换取地址并设置播放请求头](docs/source-rule-v2.md#播放解析) |
| 同一剧集有多个播放来源 | [多线路分组、同集匹配与续播](docs/source-rule-v2.md#多播放线路) |

## 构建

在仓库根目录使用 Gradle Wrapper。首次构建需要联网下载依赖。

```powershell
# Windows
.\gradlew.bat :app:testDebugUnitTest :app:assembleDebug
```

```sh
# macOS / Linux
./gradlew :app:testDebugUnitTest :app:assembleDebug
```

调试包位于 `app/build/outputs/apk/debug/app-debug.apk`。如需分发 APK，请构建并签名 Release 版。具体步骤见[构建、签名与升级](docs/build.md)。

## 安全与隐私

- 规则可以包含 QuickJS 脚本。只导入可信规则，并核对接口地址、请求头和脚本。脚本的[运行限制](docs/source-rule-v2.md#规则和脚本限制)无法替你判断数据源是否可信。
- 应用会访问规则指定的接口、封面和播放地址。系统权限仅包括网络访问和网络状态查询。
- 应用关闭了 Android 自动备份。卸载或清除数据前请另行保存规则，收藏和播放进度不会通过系统备份恢复。

## 常见问题

**如何接入只有 HTML 页面的服务？**

需要先由服务端提供 JSON 接口，再按 [v2 规则说明](docs/source-rule-v2.md) 映射字段。网页地址无法直接作为规则导入。

**为什么安装公开版后仍能看到以前的源？**

同包名、同签名的覆盖安装会保留设备上的数据。要验证首次启动体验，可使用全新的模拟器。

**局域网服务只有 HTTP 怎么办？**

公开发行版只允许 HTTPS。自用构建可以[单独配置允许的内网地址](docs/build.md#局域网-http)。

## 许可证

项目代码采用 [MIT 许可证](LICENSE)。第三方依赖各自遵循其原有许可证。

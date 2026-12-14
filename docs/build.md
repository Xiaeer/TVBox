# 构建、签名与升级

[返回项目首页](../README.md) · [v2 规则说明](source-rule-v2.md)

## 开发环境

- 用 Android Studio 打开仓库根目录，选择兼容的 Gradle JDK。项目使用 Android Gradle Plugin 9.5.3，最低要求 JDK 17。SDK 版本要求见 [Android 官方兼容性表](https://developer.android.com/build/releases/agp-9-5-0-release-notes)。
- 安装 Android SDK Platform 37 和 Build Tools 36.0.0。用 Android Studio 配置 SDK 路径。也可以手动编辑不提交的 `local.properties`。在 Windows 上请转义盘符后的冒号，例如 `sdk.dir=C\:/Android/Sdk`，并替换成实际安装路径。
- 使用仓库中的 Gradle Wrapper。Windows 使用 `.\gradlew.bat`，macOS 和 Linux 使用 `./gradlew`。在仓库根目录执行以下任务。

| 任务 | 产物或用途 | 说明 |
| --- | --- | --- |
| `:app:assembleDebug` | `app/build/outputs/apk/debug/app-debug.apk`，可调试 | 不含默认规则 |
| `:app:assembleRelease` | `app/build/outputs/apk/release/app-release-unsigned.apk`，需另行签名 | 不含默认规则 |
| `:app:assemblePersonal` | `app/build/outputs/apk/personal/app-personal.apk`，仅供自用 | 内置本地规则 |
| `:app:testDebugUnitTest` | 运行 JVM 单元测试 | 不需要设备 |
| `:app:lintRelease` | 生成 `app/build/reports/lint-results-release.html` | 不需要设备 |

以下命令可在 Windows 上完成发行版检查和打包。

```powershell
.\gradlew.bat :app:testDebugUnitTest :app:lintRelease :app:assembleRelease
```

如需运行设备测试，请使用单独的测试模拟器，避免测试数据影响日常使用的设备。

## 签名与分发

公开分发使用 `release`。通过 Android Studio 的 **Generate Signed Bundle / APK** 或自己的签名流程生成安装包，私钥与密码应留在仓库之外。请妥善保存发布签名，以便以后覆盖更新。详见 [Android 应用签名指南](https://developer.android.com/studio/publish/app-signing)。

Release 和 Personal 启用 R8 和资源压缩，保留 ARM、x86 的 32 位和 64 位支持。请保存对应版本的 `app/build/outputs/mapping/<构建类型>/mapping.txt`，以便还原崩溃堆栈。

## 可选的自用构建

首次克隆时只有 Debug 和 Release。需要内置自己的规则时，按以下步骤启用 Personal。

1. 在仓库根目录创建 `local/sources/`，把完整的 v2 JSON 规则保存为 `local/sources/default_source.json`。
2. 重新同步 Gradle，选择 `personal` 变体，或执行 `./gradlew :app:assemblePersonal`。
3. 修改规则后需重新构建并安装。应用进入首页时会自动导入，名称和地址都匹配时更新现有记录，并保留手动停用的状态。删除内置源后，下次启动自用版会再次导入。

**不要分发 Personal APK。** 它使用本机调试签名并关闭调试，规则以明文存放在 APK 中，R8 不会加密规则。Git 忽略整个 `local/` 目录。请勿强制提交该目录，或直接打包整个工作目录。

配置 Personal 变体时，Gradle 会加载可选的 `local/tv-install.gradle.kts`。公开仓库不附带该脚本。它可以在构建电脑上执行代码，只应使用你信任的本地脚本。

## 局域网 HTTP

优先为服务配置 HTTPS。Release 只接受 HTTPS。Debug 仅允许 `127.0.0.1` 使用明文 HTTP。Personal 默认只接受 HTTPS，可以在构建前创建 `local/http-hosts.txt`，每行填写一个内网 IPv4 地址。

```text
# 示例地址，请替换为你的服务器地址
192.168.1.20
```

允许的范围为 `10.0.0.0/8`、`172.16.0.0/12` 和 `192.168.0.0/16`。文件中只能填写单个 IP，不能填写协议、端口、路径、网段或通配符。空行和 `#` 后面的内容会被忽略。

保存后重新构建并安装 Personal。接口、封面、播放和重定向涉及的明文地址都需要符合配置。HTTP 流量可能被读取或篡改，切勿通过 HTTP 传递凭据。

## 更新与数据保留

各变体共用包名 `com.xiaeer.tvbox`。签名一致且版本允许更新时，覆盖安装会保留已有的源、收藏和播放历史。正式签名和本机调试签名通常不同。遇到签名冲突时，先核对签名并保存必要数据，避免直接卸载。

当前 Room 数据库版本为 v6，支持从 v2 至 v5 升级。旧版无法直接降级打开 v6 数据库。缺少迁移路径时，应用会保留原数据库并停止打开，待补齐迁移后再覆盖安装。系统备份和设备迁移规则均排除了数据库、偏好和应用文件。

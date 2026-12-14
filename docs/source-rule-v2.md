# TVBox API 规则 v2

应用运行时只接受 `schemaVersion: 2` 的 JSON API 规则。源管理页可直接粘贴规则并校验；旧 API 规则会在升级时转换并写回，旧 HTML 规则不会在运行时兼容。

## 示例规则

[完整示例](../app/src/test/resources/parser/example_rule.json) 使用保留域名 `example.com`，用于说明格式和运行离线测试。请根据自己的接口修改域名、路径和字段映射。示例包含静态分类、浏览、详情、筛选和动态时间参数。

## 请求规则

- 普通接口的响应正文上限为 4 MiB，启用响应预处理时为 512 KiB。按解压后的字节计量，脚本上下文仍受下文的字符数限制。建议大列表使用分页。单次接口 HTTP 调用限时 30 秒。视频和 HLS 分片不使用这些接口限额。
- 停用或删除来源会取消该源的接口、封面和播放请求。已收藏的影片和播放进度会保留。重新启用后可继续请求。不同来源共用同一图片地址时，封面缓存和请求头按来源隔离。
- `method` 支持 `GET`、`POST`。查询、表单和 JSON 请求体分别使用 `query`、`form`、`jsonBody`，不能同时配置表单和 JSON 请求体。
- 相对路径的查询参数写入 `query`。完整 HTTP(S) 地址可带查询字符串。引擎分别编码路径段和查询参数中的变量。
- 公共变量：`categoryId`、`page`、`pageSize`、`keyword`、`vodId`；筛选变量写成 `{filter.<key>}`。
- 在 `computed` 中用 `expression` 调用内置函数，或用 `script` 运行 QuickJS 脚本。请求通过 `{computed.名称}` 引用计算结果。导入前请检查脚本、请求域名和请求头，只使用可信规则。

### 规则和脚本限制

以下长度按 UTF-16 代码单元计算。上下文和结果均按序列化后的 JSON 计量，包含引号和转义字符。

- 规则原文最多 524,288，规则、接口 JSON 和脚本返回的 JSON 嵌套最多 96 层。源级和接口级的 `computed` 合并后最多 32 项，每条 `expression` 最长 8,192。单次请求中，模板变量按出现次数累计的替换长度最多 524,288。
- 单次 QuickJS 求值限时 1.5 秒，脚本、上下文和结果长度上限分别为 65,536、131,072 和 65,536。引擎内存上限为 8 MiB，栈上限为 512 KiB。整个应用最多同时运行两个引擎。`tvbox.*` 计算函数仅接受字符串、数字、布尔值和空值。对象和数组可先通过 `JSON.stringify` 转成字符串。
- 同一次接口请求中的动态参数、校时重试、响应预处理和播放解析合计最多求值 8 次，执行时间合计最多 3 秒，上下文累计最多 524,288，结果累计最多 131,072。等待网络和排队等待引擎的时间不计入脚本执行时间。
- 动态参数脚本失败或超限时会终止请求。需要多个相关值时，可用一个脚本返回对象，通过 `{computed.名称.字段}` 分别引用。

## POST JSON 请求体

`jsonBody` 支持嵌套对象和数组，也可以用数组作为根节点。字符串里的普通占位符仍返回字符串。完整值可写成 `{int:page}`（64 位整数）、`{number:filter.score}`（十进制数）或 `{bool:filter.vip}`（`true` 或 `false`）。变量必须在当前接口可用，转换失败会终止请求。原生 JSON 数字、布尔值和嵌套的 `null` 保持原类型。

```json
{
  "method": "POST",
  "path": "/list",
  "omitIfBlank": true,
  "jsonBody": {
    "pagination": {"page": "{int:page}", "size": "{int:pageSize}"},
    "filters": {"area": "{filter.area}", "includeArchived": false},
    "tags": ["{filter.genre}"]
  }
}
```

`omitIfBlank` 默认关闭。开启后，空白的查询值、JSON 对象字段和数组元素在类型转换前省略，保留空容器、数字 0、布尔值 false 和 null。上例需要声明 area 和 genre 筛选项。计算脚本通过 `ctx.jsonBody` 读取按相同规则展开的请求体，尚未计算的字段不进入脚本上下文。

## 请求头与来源

API 接口仅在与 `baseUrl` 同源时继承 `headers` 和 `defaultQuery`。协议、主机和有效端口必须全部一致。接口仍可用 `inheritDefaultHeaders: false` 和 `inheritDefaultQuery: false` 分别关闭继承。

跨源接口应在 `request.path` 中填写固定的完整地址，并在该接口上单独配置所需参数。主机和端口不能使用占位符。API 不跟随跨源重定向。封面和视频允许跳转到 CDN，所有请求都拒绝从 HTTPS 重定向到 HTTP。地址不能包含用户名或密码。

公开版只允许 HTTPS。自用版如需连接仅支持 HTTP 的内网服务，请在构建时[单独允许家庭服务器的 IP](build.md#局域网-http)。HTTP 明文请求禁止携带 `Authorization`、`Proxy-Authorization`、`Cookie`、`X-API-Key` 或名称包含 `token` 的请求头。请勿将凭据写入明文 URL、请求体或其他请求头。

可在规则顶层添加 `play`，独立指定播放器发给视频和分片服务器的静态请求头。

```json
{
  "play": {
    "headers": {
      "Referer": "https://player.example.com/",
      "Origin": "https://player.example.com"
    }
  }
}
```

- 播放只允许静态 `User-Agent`、`Referer` 和 `Origin`。`Referer` 和 `Origin` 必须是无用户名、密码、查询和片段的 HTTP(S) 地址。`Origin` 仅允许根路径。请勿在媒体头中放置密钥或令牌。
- 省略 `play` 时，播放器仅从源级 `headers` 选取上述静态请求头。设置 `"play": {}` 可完全关闭继承，播放器仍有默认 User-Agent。
- 封面只从源级 `headers` 选取上述静态请求头，匹配 `baseUrl`、`imagePrefix` 或封面字段前缀的来源。封面不使用 `play.headers`。

## 多播放线路

`detail.episodes` 省略 `groupsPath` 时仍按单线路解析。以下配置从详情数据中提取线路数组，每条线路内再读取剧集。

```json
{
  "groupsPath": "$.playGroups",
  "groupId": {"path": "$.id"},
  "groupName": {"path": "$.name"},
  "itemsPath": "$.episodes",
  "id": {"path": "$.episodeId"},
  "title": {"path": "$.title"},
  "url": {"path": "$.url"}
}
```

空线路自动跳过。建议提供稳定且唯一的线路 ID 和剧集 ID，不要用临时播放地址作为 ID。线路缺少 ID 时依次用名称、原始序号。播放请求和脚本还可读取 `groupId`。

多线路时用遥控器选择标签并确认。切线优先匹配同一个剧集 ID，缺少 ID 时按唯一标题匹配。匹配成功保留播放位置，其余情况从目标线路首集开始。自动连播限定在当前线路内。播放记录保存最后一次播放的线路、剧集和进度。

## 播放解析

预览、手动选集和自动连播都在开始播放时解析一次，不持久化最终链接。未设置 `play` 时直接使用剧集 URL。可在 `detail.episodes.id` 配置剧集 ID 字段，例如 `{"path":"$.playId"}`。当配置播放请求或脚本时，允许只有 ID 的剧集。

```json
{
  "play": {
    "request": {
      "method": "POST",
      "path": "/play",
      "jsonBody": {"id": "{episodeId}", "video": "{vodId}"}
    },
    "urlPath": "$.data.stream",
    "headersPath": "$.data.headers",
    "headers": {"Referer": "https://player.example.com/"}
  }
}
```

- 播放请求可用 `{episodeId}`、`{episodeUrl}` 和 `{vodId}`，前两者缺省为空字符串。`play.request.headers` 属于 API 请求，播放器不会继承它。
- 请求成功后先做响应预处理，再读取 `urlPath`（默认 `$.data.url`）和可选的 `headersPath`。
- 可选 `play.script` 可以单独运行，也可以在请求之后运行。可读 `ctx.vars`、`ctx.url`（剧集原值或接口提取结果）和请求成功后的 `ctx.response`。返回 HTTP(S) 地址或 `{url, headers}` 对象。例如 `return tvbox.base64Decode(ctx.vars.episodeUrl);`。
- 播放头按静态配置、响应、脚本的顺序合并，后者按名称忽略大小写覆盖前者。动态值同样受媒体请求头名称和取值限制。播放地址也须符合上述协议和来源限制。失败后可选择重新解析或切换来源。

## 响应预处理

`preprocessScript` 在 HTTP 成功后执行，先于 JSONPath 和业务状态校验。源顶层提供默认脚本，分类、详情、播放分别在 `categories`、`detail`、`play` 上配置，列表接口在各自的 `response` 上配置。省略或设为 null 继承默认脚本，空字符串关闭预处理。

脚本可读取 `ctx.body` 原文、`ctx.statusCode` 和 `ctx.headers`（小写键，排除 Cookie、Set-Cookie、Authorization、Authentication-Info 及其代理或版本变体，也排除名称含 `token`、`api-key`、`api_key` 或 `apikey` 的头），返回 JSON 字符串、对象或数组。例如下例去掉响应前的固定文本。

```json
{
  "preprocessScript": "return JSON.parse(ctx.body.replace(/^DATA=/, ''));"
}
```

脚本仍受上述长度和执行资源限制。处理失败时终止当前解析，不回退到原始内容。没有脚本的接口直接解析 JSON。

## 响应与字段

- 路径支持对象字段和数字数组索引，如 `$.data.data[0].list`；`null` 列表视为空列表。
- `FieldSpec` 支持 `path`、`fallbackPaths`、`prefix`、`valueMap` 和内置函数 `transforms`。每个字段最多配置 16 步转换。
- `exclude` 是安全的数据过滤器，支持 `equals`、`notEquals`、`blank`、`truthy`，不执行 JavaScript。
- 媒体类型必须映射为 `movie`、`series`、`variety`、`anime` 或 `short_drama`，供多来源搜索安全聚合。

分类相关筛选使用 `categoryOptions`，其键为分类 ID；筛选状态按来源和分类独立保存。

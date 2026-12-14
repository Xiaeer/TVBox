package com.xiaeer.tvbox.parser.functions

/**
 * 函数注册中心 — 仅注册与任何特定站点无关的通用内置函数
 *
 * 站点自定义签名逻辑统一由规则 JSON 的 `sign.expression` 或 QuickJS 沙箱 `sign.script` 表达，
 * 应用代码不再内置任何特定站点的签名实现。
 */
object FunctionRegistry {

    val providers: List<FunctionProvider> = listOf(
        CommonFunctions
    )
}
